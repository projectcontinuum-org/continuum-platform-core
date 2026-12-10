package org.projectcontinuum.core.orchestration.workflow.loop

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.NodeStatus

/**
 * The state-transition and descendant-skip operations for [LoopRunner], extracted so the runner stays focused on
 * the iteration loop (start, end, check condition) and delegates the mechanics of settling a loop's terminal state
 * and cleaning up its members to this collaborator.
 *
 * Every method here mutates [LoopRunState] and publishes through [LoopStatusPublisher]; none re-evaluate the
 * condition or decide whether a loop should continue. All are deterministic: they depend only on the model, the
 * outputs and the state.
 *
 * @param stateOf Looks up or creates the [LoopRunState] for a loop id. Passed from the runner, which owns the state map.
 */
internal class LoopStateTransitions(
  private val context: LoopRunContext,
  private val publisher: LoopStatusPublisher,
  private val states: MutableMap<String, LoopRunState>,
  private val stateOf: (String) -> LoopRunState,
) {

  /**
   * Begins a new iteration of a loop after the history guard has admitted it. Resets descendants from the previous
   * iteration (so each iteration starts clean), drops nested loop states, commits the iteration count, and publishes
   * the BUSY status with the iteration progress text. A rejected prospective iteration (the guard fails) calls
   * [fail] instead and returns without advancing.
   */
  fun beginIteration(
    state: LoopRunState,
    iteration: Int,
    carried: Map<String, Any>,
    historyGuard: LoopHistoryGuard,
    reset: LoopReset,
  ) {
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

  /**
   * Settles a loop as finished with the given terminal [status] and [message]. Retains the most recently entered
   * iteration count and the validated maximum so the terminal snapshot carries them.
   */
  fun finish(state: LoopRunState, status: NodeStatus, message: String) {
    state.phase = LoopPhase.FINISHED
    state.finalStatus = status
    publisher.finished(
      loopId = state.loopId,
      terminalState = LoopTerminalState(
        status = status,
        message = message,
        iterationCount = state.iteration,
        maxIterations = state.maxIterations,
        carriedIntoLastIteration = state.carriedIntoIteration,
      ),
    )
  }

  /**
   * Finishes a loop without running any iteration and then skips its descendants. Used when a loop has no nodes to
   * run or the condition was false before the first iteration. A validated maximum is still available because
   * settings were validated before this path was reached.
   */
  fun finishWithoutIterations(state: LoopRunState, status: NodeStatus, message: String) {
    finish(state = state, status = status, message = message)
    skipDescendants(loopId = state.loopId)
  }

  /**
   * Settles a loop as FAILED with the given [message]. A validated maximum stays available even if a later check
   * or a prospective iteration fails. The untouched descendants are skipped so the run can continue past the loop.
   */
  fun fail(state: LoopRunState, message: String) {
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

  /**
   * Settles a loop as SKIPPED before it ever started: its incoming path is permanently broken, so it never validated
   * settings or entered an iteration. Descendants are skipped too.
   */
  fun skip(state: LoopRunState) {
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
  fun skipBecauseNothingRan(state: LoopRunState) {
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

  /**
   * Marks the untouched nodes inside a loop that will not run again SKIPPED, nested loops included. Only untouched
   * members are marked, preserving any completed nested loop's latest run data.
   */
  private fun skipDescendants(loopId: String) {
    // Mark only untouched members as skipped, preserving any completed nested loop's latest run data.
    publisher.skipUntouchedDescendants(loopId = loopId)
    context.topology.descendants(loopId = loopId)
      .filter { nodeId -> context.topology.isLoop(nodeId = nodeId) }
      .map { nestedId -> stateOf(nestedId) }
      .filter { nested -> !nested.isFinished }
      .forEach { nested ->
        // An inner loop that did not start in this execution has no entered iteration or validated limit.
        nested.phase = LoopPhase.FINISHED
        nested.finalStatus = NodeStatus.SKIPPED
      }
  }

  /** Nested loops run again from the start in the next iteration of their enclosing loop. */
  fun dropNestedLoopStates(loopId: String) {
    context.topology.descendants(loopId = loopId)
      .filter { nodeId -> context.topology.isLoop(nodeId = nodeId) }
      .forEach { nestedId -> states.remove(nestedId) }
  }
}
