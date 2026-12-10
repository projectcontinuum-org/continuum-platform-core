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
      // A reused loop is settled wherever it sits (its nested loops are reused with it), so reachability is not asked
      val changed = context.topology.loopIds.any { loopId ->
        (isReachable(loopId = loopId) || isReused(loopId = loopId)) && step(loopId = loopId)
      }
      changedAtAll = changedAtAll || changed
    } while (changed)
    return changedAtAll
  }

  /** A loop can act only while every loop around it is in an iteration. */
  private fun isReachable(loopId: String): Boolean = context.topology.enclosingLoops(nodeId = loopId).all { enclosingId -> stateOf(loopId = enclosingId).phase == LoopPhase.ITERATING }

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

  private fun tryStart(state: LoopRunState): Boolean {
    // Wait until every incoming edge is ready, or skip the loop when an incoming path is permanently broken.
    when (probe.inputState(loopId = state.loopId, gate = gate())) {
      LoopInputState.PENDING -> return false

      LoopInputState.BROKEN -> {
        skip(state = state)
        return true
      }

      LoopInputState.READY -> Unit
    }

    // Validate settings and the condition once per loop, then reuse the recorded verdict on replay and nested restart.
    val properties = context.node(nodeId = state.loopId).data.properties
    val checked = startResultsByLoopId.getOrPut(state.loopId) {
      startCheck.check(loopId = state.loopId, properties = properties)
    }
    val settings = when (checked) {
      is LoopStartCheck.Result.Rejected -> {
        // A rejected setting has no validated maximum to publish.
        fail(state = state, message = checked.message)
        return true
      }

      is LoopStartCheck.Result.Accepted -> checked.settings
    }
    state.settings = settings
    // Preserve the effective limit only after every setting and the condition have passed validation.
    state.maxIterations = settings.maxIterations

    // Empty loops have no execution work, but their validated maximum is still useful terminal run data.
    if (!probe.hasNodeToRun(loopId = state.loopId)) {
      finishWithoutIterations(state = state, status = NodeStatus.WARNING, message = NO_NODE_TO_RUN_MESSAGE)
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
      LoopDecision.StopSuccess -> finishWithoutIterations(state = state, status = NodeStatus.SUCCESS, message = "Condition was false before the first iteration")
      is LoopDecision.StopWithWarning -> finishWithoutIterations(state = state, status = NodeStatus.WARNING, message = decision.message)
      is LoopDecision.Fail -> fail(state = state, message = decision.message)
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
      fail(state = state, message = "Loop '${state.loopId}' stopped in iteration ${state.iteration}: node '$failedMember' failed.")
      return true
    }
    if (!probe.anyNodeRanInIteration(loopId = state.loopId)) {
      skipBecauseNothingRan(state = state)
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
      LoopDecision.Continue -> continueOrStopAtLimit(state = state, carriedAfter = carriedAfter)

      LoopDecision.StopSuccess -> {
        val iterationWord = if (state.iteration == 1) "iteration" else "iterations"
        finish(
          state = state,
          status = NodeStatus.SUCCESS,
          message = "Finished after ${state.iteration} $iterationWord",
        )
      }

      is LoopDecision.StopWithWarning -> finish(state = state, status = NodeStatus.WARNING, message = decision.message)

      is LoopDecision.Fail -> fail(state = state, message = decision.message)
    }
    return true
  }

  private fun continueOrStopAtLimit(state: LoopRunState, carriedAfter: Map<String, Any>) {
    val settings = state.settings!!
    if (state.iteration < settings.maxIterations) {
      // beginIteration admits the next pass before clearing descendants or their latest nested results.
      beginIteration(state = state, iteration = state.iteration + 1, carried = carriedAfter)
      return
    }
    when (settings.onLimit) {
      LimitBehaviour.FAIL -> fail(
        state = state,
        message = "Loop '${state.loopId}' reached its limit of ${settings.maxIterations} iterations and the condition still holds.",
      )

      LimitBehaviour.STOP_WITH_WARNING -> finish(state = state, status = NodeStatus.WARNING, message = "Stopped at the limit of ${settings.maxIterations} iterations")
    }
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
    val settings = state.settings!!
    val guardMessage = historyGuard.stopMessage(loopId = state.loopId, iteration = iteration)
    if (guardMessage != null) {
      // The guard runs before the state advances, so a rejected prospective iteration is not counted.
      fail(state = state, message = guardMessage)
      return
    }

    // Reset previous descendants only after admission, so a rejected prospective pass leaves latest nested data intact.
    if (iteration > 1) {
      reset.beforeNextIteration(loopId = state.loopId)
      dropNestedLoopStates(loopId = state.loopId)
    }

    // Commit the count only after the history guard permits this iteration to begin.
    state.phase = LoopPhase.ITERATING
    state.iteration = iteration
    state.carriedIntoIteration = carried
    publisher.iterationStarted(loopId = state.loopId, iteration = iteration, maxIterations = settings.maxIterations)
  }

  private fun finish(state: LoopRunState, status: NodeStatus, message: String) {
    // Retain the most recently entered count and the validated maximum for the terminal snapshot.
    state.phase = LoopPhase.FINISHED
    state.finalStatus = status
    publisher.finished(
      loopId = state.loopId,
      status = status,
      message = message,
      iterationCount = state.iteration,
      maxIterations = state.maxIterations,
      carriedIntoLastIteration = state.carriedIntoIteration,
    )
  }

  private fun finishWithoutIterations(state: LoopRunState, status: NodeStatus, message: String) {
    // This terminal path can still expose a maximum because settings were validated before it was reached.
    finish(state = state, status = status, message = message)
    skipDescendants(loopId = state.loopId)
  }

  private fun fail(state: LoopRunState, message: String) {
    // A validated maximum stays available even if a later check or a prospective iteration fails.
    state.phase = LoopPhase.FINISHED
    state.finalStatus = NodeStatus.FAILED
    publisher.failed(
      loopId = state.loopId,
      message = message,
      iterationCount = state.iteration,
      maxIterations = state.maxIterations,
    )
    skipDescendants(loopId = state.loopId)
  }

  private fun skip(state: LoopRunState) {
    // A loop whose incoming path is broken never validated settings or entered an iteration.
    state.phase = LoopPhase.FINISHED
    state.finalStatus = NodeStatus.SKIPPED
    publisher.skippedBeforeStart(loopId = state.loopId, iterationCount = state.iteration, maxIterations = state.maxIterations)
    skipDescendants(loopId = state.loopId)
  }

  /**
   * No node inside the loop could run in this iteration (every one was skipped, for example for an unconnected
   * input). The next iteration would see the same inputs and variables, so the loop would only repeat nothing until
   * its limit, inside one workflow task where the history guard cannot see it. Like a node that cannot run, the loop
   * is SKIPPED, without checking the condition, and the nodes after it are skipped.
   */
  private fun skipBecauseNothingRan(state: LoopRunState) {
    state.phase = LoopPhase.FINISHED
    state.finalStatus = NodeStatus.SKIPPED
    publisher.skipped(
      loopId = state.loopId,
      message = "No node inside the loop could run in iteration ${state.iteration}",
      iterationCount = state.iteration,
      maxIterations = state.maxIterations,
    )
    skipDescendants(loopId = state.loopId)
  }

  /** Marks the untouched nodes inside a loop that will not run again SKIPPED, nested loops included. */
  private fun skipDescendants(loopId: String) {
    // Mark only untouched members as skipped, preserving any completed nested loop's latest run data.
    publisher.skipUntouchedDescendants(loopId = loopId)
    context.topology.descendants(loopId = loopId)
      .filter { nodeId -> context.topology.isLoop(nodeId = nodeId) }
      .map { nestedId -> stateOf(loopId = nestedId) }
      .filter { nested -> !nested.isFinished }
      .forEach { nested ->
        // An inner loop that did not start in this execution has no entered iteration or validated limit.
        nested.phase = LoopPhase.FINISHED
        nested.finalStatus = NodeStatus.SKIPPED
      }
  }

  /** Nested loops run again from the start in the next iteration of their enclosing loop. */
  private fun dropNestedLoopStates(loopId: String) {
    context.topology.descendants(loopId = loopId)
      .filter { nodeId -> context.topology.isLoop(nodeId = nodeId) }
      .forEach { nestedId -> states.remove(nestedId) }
  }
}
