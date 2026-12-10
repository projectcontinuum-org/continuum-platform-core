package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.validation.WorkflowIssue
import org.projectcontinuum.core.commons.workflow.partial.PartialRunRequestValidator

/**
 * Runs the shared partial-run rules ([PartialRunRequestValidator], the same code the orchestration worker applies as
 * its second defence) and turns the violations into [WorkflowIssue]s for the 400 response. It only judges the graph
 * and cached output ports; it does no I/O and knows nothing about Temporal, the database or tenants.
 *
 * @param validator the shared rules; replaceable in tests
 */
class PartialRunRequestChecker(
  private val validator: PartialRunRequestValidator = PartialRunRequestValidator()
) {

  /**
   * @param workflow the whole workflow of the request
   * @param nodeToOutputsMap cached outputs keyed by node id and output port id
   * @param targetNodeId the node whose result is wanted
   * @return one issue per violation, the validator's message unchanged; empty when the request is valid
   */
  fun check(
    workflow: ContinuumWorkflowModel,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    targetNodeId: String
  ): List<WorkflowIssue> =
    validator.validate(workflow = workflow, nodeToOutputsMap = nodeToOutputsMap, targetNodeId = targetNodeId)
      .map { message -> WorkflowIssue(message = message) }
}
