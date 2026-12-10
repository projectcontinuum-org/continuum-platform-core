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
 * Progress (`nodeProgress`: percentage, message, stages) is what the node reported when it originally ran. A node whose
 * result is reused, or whose cached output is only carried through, keeps the progress the submitted model shows for it,
 * so the run shows the node as it looked when it produced that result. Every other node clears it: it either runs and
 * reports its own progress, or never ran and has nothing to show, and a client-supplied value must not pose as that.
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
    plan: PartialRunPlan,
  ) {
    val notRequested = plan.notRequestedNodeIds.toSet()
    val cachedRequired = plan.cachedRequiredNodeIds.toSet()
    // Nodes that have a cached result and do not run: reused ones, and unrelated ones whose output is carried through
    val keepsProgress = cachedRequired + plan.preservedOutputIds

    // One status per node: every node is in exactly one of the plan's three groups
    workflow.nodes.forEach { node ->
      node.data.status = when (node.id) {
        in notRequested -> NodeStatus.NOT_REQUESTED
        in cachedRequired -> NodeStatus.SUCCESS
        else -> null
      }
      // Only a node with a cached result that does not run keeps the progress it was submitted with
      if (node.id !in keepsProgress) node.data.nodeProgress = null
    }
  }
}
