package org.projectcontinuum.core.orchestration.workflow.loop

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.NodeStatus
import org.projectcontinuum.core.commons.validation.loop.CompiledLoopCondition

/** Where a loop is in its run; only an entered iteration can advance its reported count. */
enum class LoopPhase { NOT_STARTED, ITERATING, FINISHED }

/**
 * The run state of one loop, owned by [LoopRunner]. Workflow-scoped and updated at the same points in a live run and
 * in a replay, so it is deterministic.
 *
 * [iteration] is the iteration running (or the last one that ran), 0 before the first; [maxIterations] is null until
 * settings validate. [carriedIntoIteration] are the variables the members carried into the current iteration (empty
 * in iteration 1). [finalStatus] is set when the loop finished: SUCCESS, WARNING, FAILED or SKIPPED.
 */
class LoopRunState(
  /** The workflow node id whose phase, iteration and effective limit this state represents. */
  val loopId: String,
) {
  /** The execution phase controls readiness and whether an enclosing loop may restart this loop. */
  var phase: LoopPhase = LoopPhase.NOT_STARTED

  /** The current or most recently entered iteration; remains zero until the history guard admits iteration one. */
  var iteration: Int = 0

  /** Validated loop settings, absent when the loop's supplied settings were rejected. */
  var settings: LoopSettings? = null

  /** Effective validated limit, absent until [settings] has been accepted. */
  var maxIterations: Int? = null

  /** A compiled condition cached for this loop's lifetime within this workflow run. */
  var compiledCondition: CompiledLoopCondition? = null

  /** Flow variables the current iteration's entry members receive. */
  var carriedIntoIteration: Map<String, Any> = emptyMap()

  /** Terminal node status, set when the loop finishes. */
  var finalStatus: NodeStatus? = null

  /** Whether this loop has reached a terminal phase. */
  val isFinished: Boolean get() = phase == LoopPhase.FINISHED

  /**
   * Whether [carriedIntoIteration] still applies to the inputs of the nodes that run now. While the loop iterates, its
   * entry members get it. After the loop finished normally (SUCCESS or WARNING) after at least one iteration, it is the
   * set the last iteration's entry members received: a node after the loop inherits through those members, so it must
   * see the same set, or it would lose a variable set only in an earlier iteration and fall back to the outside value.
   * A loop that ran no iteration, failed or was skipped passes nothing on.
   */
  val passesCarriedVariablesOn: Boolean
    get() = when (phase) {
      LoopPhase.ITERATING -> true
      LoopPhase.FINISHED -> iteration > 0 && (finalStatus == NodeStatus.SUCCESS || finalStatus == NodeStatus.WARNING)
      LoopPhase.NOT_STARTED -> false
    }
}
