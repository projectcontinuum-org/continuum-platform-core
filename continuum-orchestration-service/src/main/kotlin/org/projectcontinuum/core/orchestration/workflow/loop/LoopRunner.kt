package org.projectcontinuum.core.orchestration.workflow.loop

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.NodeStatus
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.validation.loop.CompiledLoopCondition
import org.projectcontinuum.core.commons.validation.loop.LoopConditionEvaluator
import org.projectcontinuum.core.commons.workflow.flowvariable.FlowVariableMerger
import org.projectcontinuum.core.commons.workflow.flowvariable.LoopCarriedVariables

/**
 * Runs the loops of one workflow run. The DAG executor asks it on every pass ([advance]) and passes its [gate] to the
 * readiness decisions, so the members of a loop run only while their loop is in an iteration and a node after the loop
 * waits until the loop has finished.
 *
 * Per loop, outermost first:
 * - It starts when every edge entering it has delivered; when one is broken the loop and everything inside are
 *   SKIPPED. At start the settings and the condition are checked again ([LoopStartCheck]); a problem fails the loop.
 * - `check: before` evaluates the condition first (false: zero iterations, members SKIPPED, loop SUCCESS);
 *   `check: after` starts iteration 1 at once.
 * - An iteration ends when nothing inside the loop is running or ready. A failed member fails the loop. When no node
 *   inside ran in the iteration (all skipped), the loop is SKIPPED: repeating it would change nothing. Otherwise the
 *   carried variables are updated and the condition is checked ([LoopConditionCheck], [ConditionOutcomePolicy]): true
 *   starts the next iteration after a reset ([LoopReset]) and the history guard ([LoopHistoryGuard]), or applies
 *   `onLimit` at `maxIterations`; false ends the loop with SUCCESS.
 * - A loop with no node inside it to run (empty, or holding only empty loops) runs no iteration and ends with a
 *   WARNING, without checking the condition.
 *
 * Statuses and messages go through [LoopStatusPublisher]. Deterministic: every decision depends only on the model,
 * the outputs and the recorded condition outcomes.
 */
// The class owns the loop iteration engine: start, end-iteration, condition check and state lookup. State
// transitions and descendant-skip logic are already extracted into [LoopStateTransitions]; the remaining methods
// are the tightly-coupled iteration sequence that cannot be split further without obscuring the control flow.
@Suppress("LargeClass")
class LoopRunner(
  private val context: LoopRunContext,
  private val evaluator: () -> LoopConditionEvaluator,
  private val startCheck: LoopStartCheck,
  private val conditionCheck: LoopConditionCheck,
  private val historyGuard: LoopHistoryGuard,
) {

  private val states = LinkedHashMap<String, LoopRunState>()
  private val startResultsByLoopId = mutableMapOf<String, LoopStartCheck.Result>()
  private val compiledConditionsByLoop = mutableMapOf<CompiledConditionKey, CompiledLoopCondition>()
  private val probe = LoopIterationProbe(context = context)
  private val reset = LoopReset(context = context)
  private val publisher = LoopStatusPublisher(context = context)
  private val transitions = LoopStateTransitions(
    context = context,
    publisher = publisher,
    states = states,
    stateOf = { loopId -> stateOf(loopId = loopId) },
  )

  private companion object {
    /** A loop with no node to run finishes at once with this warning, like the validator's "has no nodes inside it". */
    const val NO_NODE_TO_RUN_MESSAGE = "The loop has no nodes inside it to run; it ran no iteration"
  }

  private data class CompiledConditionKey(val loopId: String, val condition: String)

  private fun stateOf(loopId: String): LoopRunState = states.getOrPut(loopId) { LoopRunState(loopId = loopId) }

  /** The loop part of the readiness decisions for the current loop states. */
  fun gate(): LoopReadinessGate {
    val all = context.topology.loopIds.map { loopId -> stateOf(loopId = loopId) }
    return LoopReadinessGate(
      topology = context.topology,
      activeLoopIds = all.filter { state -> state.phase == LoopPhase.ITERATING }.map { state -> state.loopId }.toSet(),
      finishedLoopIds = all.filter { state -> state.isFinished }.map { state -> state.loopId }.toSet(),
      failedOrSkippedLoopIds = all
        .filter { state -> state.finalStatus == NodeStatus.FAILED || state.finalStatus == NodeStatus.SKIPPED }
        .map { state -> state.loopId }
        .toSet(),
    )
  }

  /**
   * The carried variables for the inputs of the nodes that run now: per iterating loop the set carried into its
   * current iteration, and per loop that finished normally the set carried into its last iteration (see
   * [LoopRunState.passesCarriedVariablesOn]), so a node after the loop receives what the last iteration passed on.
   * A nested loop's state is dropped when its enclosing loop starts the next iteration, so its set goes with it.
   */
  fun carriedByLoopId(): Map<String, Map<String, Any>> = states.values
    .filter { state -> state.passesCarriedVariablesOn }
    .associate { state -> state.loopId to state.carriedIntoIteration }

  /** The running iteration of the innermost loop around [nodeId], or null when that loop is not iterating. */
  fun iterationOf(nodeId: String): Int? {
    val loopId = context.topology.innermostLoopOf(nodeId = nodeId) ?: return null
    val state = stateOf(loopId = loopId)
    return if (state.phase == LoopPhase.ITERATING) state.iteration else null
  }

  /** Starts, ends and restarts loops until nothing changes; true when anything changed. */
  fun advance(): Boolean {
    var changedAtAll = false
    do {
      // A reused loop is settled wherever it sits (its nested loops are reused with it), so reachability is not asked.
      // A loop can act only while every loop around it is in an iteration.
      val changed = context.topology.loopIds.any { loopId ->
        val reachable = context.topology.enclosingLoops(nodeId = loopId).all { enclosingId -> stateOf(loopId = enclosingId).phase == LoopPhase.ITERATING }
        (reachable || isReused(loopId = loopId)) && step(loopId = loopId)
      }
      changedAtAll = changedAtAll || changed
    } while (changed)
    return changedAtAll
  }

  private fun step(loopId: String): Boolean {
    val state = stateOf(loopId = loopId)
    return when (state.phase) {
      // A loop the run does not want (a partial run leaves it out) never starts, whatever its inputs deliver
      LoopPhase.NOT_STARTED -> when {
        // A loop whose cached result is reused is finished from the start: it never runs and its outputs are seeded
        isReused(loopId = loopId) -> reuse(state = state)

        else -> !isNotRequested(loopId = loopId) && tryStart(state = state)
      }

      LoopPhase.ITERATING -> tryEndIteration(state = state)

      LoopPhase.FINISHED -> false
    }
  }

  /**
   * True for a loop that has not started but already carries SUCCESS: a partial run reuses a fully cached loop and
   * marks it, like its members, as done before the run starts. A running loop only gets SUCCESS when it finishes.
   */
  private fun isReused(loopId: String): Boolean = stateOf(loopId = loopId).phase == LoopPhase.NOT_STARTED && context.node(nodeId = loopId).data.status == NodeStatus.SUCCESS

  /** Settles a reused loop as finished with SUCCESS so edges that leave it are judged by their cached sources. */
  private fun reuse(state: LoopRunState): Boolean {
    state.phase = LoopPhase.FINISHED
    state.finalStatus = NodeStatus.SUCCESS
    return true
  }

  /** True for a loop the run was told not to execute; its members carry the same status, so nothing of it runs. */
  private fun isNotRequested(loopId: String): Boolean = context.node(nodeId = loopId).data.status == NodeStatus.NOT_REQUESTED

  /**
   * Result of checking the incoming edges before a loop can start: PENDING (not all inputs are ready yet), SKIP
   * (an incoming path is permanently broken, so the loop is skipped), or READY (all inputs delivered and the loop
   * can proceed to settings validation).
   */
  private sealed interface InputReadiness {
    data object Pending : InputReadiness
    data object Skipped : InputReadiness
    data object Ready : InputReadiness
  }

  /**
   * Checks the loop's incoming edges and returns the readiness. When an incoming path is broken, settles the loop
   * as skipped. Returns Pending when the loop should not act yet, Skipped when it was settled as skipped, Ready
   * when it can proceed to settings validation.
   */
  private fun checkInputReadiness(state: LoopRunState): InputReadiness = when (probe.inputState(loopId = state.loopId, gate = gate())) {
    LoopInputState.PENDING -> InputReadiness.Pending

    LoopInputState.BROKEN -> {
      transitions.skip(state = state)
      InputReadiness.Skipped
    }

    LoopInputState.READY -> InputReadiness.Ready
  }

  // Early returns at each decision point (pending, rejected, no node to run, after-check) keep the start logic linear;
  // collapsing them into a single result object would obscure the sequence of checks that must happen in order.
  @Suppress("ReturnCount")
  private fun tryStart(state: LoopRunState): Boolean {
    // Wait until every incoming edge is ready, or skip the loop when an incoming path is permanently broken.
    val inputReady = checkInputReadiness(state = state)
    if (inputReady != InputReadiness.Ready) return inputReady == InputReadiness.Skipped

    // Validate settings and the condition once per loop, then reuse the recorded verdict on replay and nested restart.
    val properties = context.node(nodeId = state.loopId).data.properties
    val checked = startResultsByLoopId.getOrPut(state.loopId) {
      startCheck.check(loopId = state.loopId, properties = properties)
    }
    val settings = when (checked) {
      is LoopStartCheck.Result.Rejected -> {
        // A rejected setting has no validated maximum to publish.
        transitions.fail(state = state, message = checked.message)
        return true
      }

      is LoopStartCheck.Result.Accepted -> checked.settings
    }
    state.settings = settings
    // Preserve the effective limit only after every setting and the condition have passed validation.
    state.maxIterations = settings.maxIterations

    // Empty loops have no execution work, but their validated maximum is still useful terminal run data.
    if (!probe.hasNodeToRun(loopId = state.loopId)) {
      transitions.finishWithoutIterations(state = state, status = NodeStatus.WARNING, message = NO_NODE_TO_RUN_MESSAGE)
      return true
    }
    val key = CompiledConditionKey(loopId = state.loopId, condition = settings.condition)
    state.compiledCondition = compiledConditionsByLoop.getOrPut(key) {
      evaluator().compile(text = settings.condition)
    }

    // An after-check loop enters immediately; a before-check loop may finish without entering iteration one.
    if (settings.check == ConditionCheckTiming.AFTER) {
      beginIteration(state = state, iteration = 1, carried = emptyMap())
      return true
    }
    val decision = checkCondition(state = state, carriedAfter = emptyMap(), checkPoint = ConditionCheckPoint.BeforeFirstIteration)
    when (decision) {
      LoopDecision.Continue -> beginIteration(state = state, iteration = 1, carried = emptyMap())
      LoopDecision.StopSuccess -> transitions.finishWithoutIterations(state = state, status = NodeStatus.SUCCESS, message = "Condition was false before the first iteration")
      is LoopDecision.StopWithWarning -> transitions.finishWithoutIterations(state = state, status = NodeStatus.WARNING, message = decision.message)
      is LoopDecision.Fail -> transitions.fail(state = state, message = decision.message)
    }
    return true
  }

  private fun tryEndIteration(state: LoopRunState): Boolean {
    // A loop waits until all its current members and nested loops have reached a stable end state.
    if (!probe.isIterationOver(loopId = state.loopId, gate = gate(), states = states)) return false
    val settings = state.settings!!

    // Member failure takes precedence over condition evaluation and retains the current entered count.
    val failedMember = probe.failedDescendant(loopId = state.loopId)
    if (failedMember != null) {
      // Keep the last iteration entered even though its node failure ends the loop.
      transitions.fail(state = state, message = "Loop '${state.loopId}' stopped in iteration ${state.iteration}: node '$failedMember' failed.")
      return true
    }
    if (!probe.anyNodeRanInIteration(loopId = state.loopId)) {
      transitions.skipBecauseNothingRan(state = state)
      return true
    }

    // Carry member variables forward before evaluating the condition for the iteration that just ended.
    val carriedAfter = LoopCarriedVariables.afterIteration(
      loopId = state.loopId,
      loopTopology = context.topology,
      previouslyCarried = state.carriedIntoIteration,
      nodeToOutputsMap = context.nodeToOutputsMap,
    )
    val checkPoint = ConditionCheckPoint.AfterIteration(iteration = state.iteration)
    when (val decision = checkCondition(state = state, carriedAfter = carriedAfter, checkPoint = checkPoint)) {
      LoopDecision.Continue -> {
        val settings = state.settings!!
        if (state.iteration < settings.maxIterations) {
          // beginIteration admits the next pass before clearing descendants or their latest nested results.
          beginIteration(state = state, iteration = state.iteration + 1, carried = carriedAfter)
        } else {
          when (settings.onLimit) {
            LimitBehaviour.FAIL -> transitions.fail(
              state = state,
              message = "Loop '${state.loopId}' reached its limit of ${settings.maxIterations} iterations and the condition still holds.",
            )

            LimitBehaviour.STOP_WITH_WARNING -> transitions.finish(state = state, status = NodeStatus.WARNING, message = "Stopped at the limit of ${settings.maxIterations} iterations")
          }
        }
      }

      LoopDecision.StopSuccess -> {
        val iterationWord = if (state.iteration == 1) "iteration" else "iterations"
        transitions.finish(
          state = state,
          status = NodeStatus.SUCCESS,
          message = "Finished after ${state.iteration} $iterationWord",
        )
      }

      is LoopDecision.StopWithWarning -> transitions.finish(state = state, status = NodeStatus.WARNING, message = decision.message)

      is LoopDecision.Fail -> transitions.fail(state = state, message = decision.message)
    }
    return true
  }

  private fun checkCondition(state: LoopRunState, carriedAfter: Map<String, Any>, checkPoint: ConditionCheckPoint): LoopDecision {
    val variables = FlowVariableMerger.endOfIterationVariables(
      continuumWorkflow = context.workflow,
      loopId = state.loopId,
      nodeToOutputsMap = context.nodeToOutputsMap,
      loopTopology = context.topology,
      carriedByLoopId = carriedByLoopId() + (state.loopId to carriedAfter),
    ).variables + (FlowVariables.ITERATION to state.iteration)
    val outcome = conditionCheck.evaluate(
      evaluator = evaluator(),
      compiled = state.compiledCondition!!,
      variables = variables,
      check = ConditionCheckLabel(loopId = state.loopId, checkPoint = checkPoint),
    )
    return ConditionOutcomePolicy.decide(
      loopId = state.loopId,
      outcome = outcome,
      onNonBooleanResult = state.settings!!.onNonBooleanResult,
      checkPoint = checkPoint,
    )
  }

  private fun beginIteration(state: LoopRunState, iteration: Int, carried: Map<String, Any>) {
    transitions.beginIteration(state = state, iteration = iteration, carried = carried, historyGuard = historyGuard, reset = reset)
  }
}
