package org.projectcontinuum.core.commons.workflow

import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData

/**
 * A run of one workflow that executes only what a chosen target node needs, reusing outputs that earlier runs already
 * produced. It is its own Temporal workflow type (`PartialWorkflow`) next to [IContinuumWorkflow], and shares its query
 * and signals through [IWorkflowRunControl].
 *
 * A request is rejected, before anything is dispatched, with a non-retryable failure of type
 * `INVALID_PARTIAL_REQUEST` when it names an unknown target or an unknown cached node, or when the target or anything
 * downstream of it already has an output.
 */
@WorkflowInterface
interface IPartialWorkflow : IWorkflowRunControl {

  /**
   * Runs the target node and the ancestors that have no cached output.
   *
   * @param continuumWorkflow the whole workflow model
   * @param nodeToOutputsMap outputs already produced by earlier runs, keyed by node id; they are reused, not re-run
   * @param targetNodeId the node whose result is wanted
   * @return the cached outputs plus the outputs of every node that ran, keyed by node id
   */
  @WorkflowMethod(name = "PartialWorkflow")
  fun runPartial(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    targetNodeId: String
  ): Map<String, Map<String, PortData>>
}
