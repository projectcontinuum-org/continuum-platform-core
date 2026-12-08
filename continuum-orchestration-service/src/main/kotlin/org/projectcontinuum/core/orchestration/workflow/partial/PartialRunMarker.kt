package org.projectcontinuum.core.orchestration.workflow.partial

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.NodeStatus
import org.projectcontinuum.core.commons.workflow.partial.PartialRunPlan

/**
 * Writes the statuses a [PartialRunPlan] implies onto the nodes of the model, before the run publishes anything:
 * - nodes that are not requested get [NodeStatus.NOT_REQUESTED], so the scheduler leaves them alone (it only
 *   considers nodes without a status or an output) and the progress counts them as done;
 * - required nodes whose cached output is reused get [NodeStatus.SUCCESS], as if they had just run;
 * - nodes that execute start with no status, so a status left on the submitted model can never keep them from running.
 *
 * It changes the given model in place, like the rest of the run does with node statuses.
 */
internal class PartialRunMarker {

  /**
   * Marks every node of [workflow] according to [plan].
   *
   * @param workflow the model about to run; its node statuses are overwritten
   * @param plan the decision made for the request
   */
  fun mark(
    workflow: ContinuumWorkflowModel,
    plan: PartialRunPlan
  ) {
    val notRequested = plan.notRequestedNodeIds.toSet()
    val cachedRequired = plan.cachedRequiredNodeIds.toSet()

    // One status per node: every node is in exactly one of the plan's three groups
    workflow.nodes.forEach { node ->
      node.data.status = when (node.id) {
        in notRequested -> NodeStatus.NOT_REQUESTED
        in cachedRequired -> NodeStatus.SUCCESS
        else -> null
      }
    }
  }
}
