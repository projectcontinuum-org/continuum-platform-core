package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.api.server.exception.WorkflowValidationException
import org.projectcontinuum.core.api.server.model.FlowVariableConflictInfo
import org.projectcontinuum.core.api.server.model.FlowVariableInfo
import org.projectcontinuum.core.api.server.model.FlowVariablesRequest
import org.projectcontinuum.core.api.server.model.FlowVariablesResponse
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.validation.WorkflowIssue
import org.projectcontinuum.core.commons.workflow.flowvariable.FlowVariableAvailability
import org.springframework.stereotype.Service

/**
 * Backs `POST /api/v1/workflow/flow-variables`: tells the workbench which flow variables a node has, for both the
 * CEL condition/property picker (before a node has run) and the Node Outputs dialog's Flow Variables tab (after it
 * has). A small, focused collaborator (not folded into [WorkflowService]) because its job is narrow and unrelated to
 * starting or managing runs: it only asks [FlowVariableAvailability] (the shared merge rule, also used by the
 * orchestration service) to compute an answer from the request's own graph and cached outputs, then maps the result
 * onto the endpoint's wire vocabulary.
 *
 * Unlike [WorkflowService.startWorkflow]/[WorkflowService.startPartialWorkflow] this never touches object storage or
 * a tenant's stored runs: the caller sends everything needed (the whole workflow and each node's own cached
 * variables), so there is nothing to look up and nothing to own.
 */
@Service
class FlowVariablesService {

  /**
   * Returns the variables [FlowVariablesRequest.targetNodeId] has.
   *
   * @throws WorkflowValidationException (HTTP 400) when the target names no node of the workflow, with the exact
   * wording the partial-run endpoint already uses for the same mistake, so the two endpoints read the same to a caller.
   */
  fun availableVariables(request: FlowVariablesRequest): FlowVariablesResponse {
    requireTargetNode(workflow = request.workflow, targetNodeId = request.targetNodeId)
    val result = FlowVariableAvailability.of(
      workflow = request.workflow,
      targetNodeId = request.targetNodeId,
      nodeToOutputsMap = request.nodeToOutputsMap,
    )
    return FlowVariablesResponse(
      variables = result.variables.map { variable -> variable.toFlowVariableInfo() },
      conflicts = result.conflicts.map { conflict ->
        FlowVariableConflictInfo(name = conflict.name, keptFromNodeId = conflict.keptFromNodeId, ignoredFromNodeId = conflict.ignoredFromNodeId)
      },
      onlyBuiltIn = result.onlyBuiltIn,
      someAncestorNotRun = result.someAncestorNotRun,
    )
  }

  private fun requireTargetNode(workflow: ContinuumWorkflowModel, targetNodeId: String) {
    val isKnownNode = workflow.nodes.any { node -> node.id == targetNodeId }
    if (!isKnownNode) {
      throw WorkflowValidationException(
        errors = listOf(WorkflowIssue(message = "Target '$targetNodeId' is not a node of the workflow")),
        warnings = emptyList(),
      )
    }
  }

  /** Maps the commons-level scope/origin enums to the endpoint's wire vocabulary and derives the JSON `type` name. */
  private fun FlowVariableAvailability.AvailableVariable.toFlowVariableInfo(): FlowVariableInfo = FlowVariableInfo(
    name = name,
    value = value,
    type = jsonTypeNameOf(value),
    sourceNodeId = sourceNodeId,
    scope = when (scope) {
      FlowVariableAvailability.VariableScope.UPSTREAM -> "upstream"
      FlowVariableAvailability.VariableScope.LOOP_CARRIED -> "loop-carried"
      FlowVariableAvailability.VariableScope.BUILTIN -> "builtin"
      FlowVariableAvailability.VariableScope.OWN -> "own"
    },
    origin = when (origin) {
      FlowVariableAvailability.VariableOrigin.SET -> "set"
      FlowVariableAvailability.VariableOrigin.INHERITED -> "inherited"
      FlowVariableAvailability.VariableOrigin.OVERRIDDEN -> "overridden"
    },
    inheritedValue = inheritedValue,
  )

  /** The JSON Schema type name of a decoded JSON value, for the response's `type` field. */
  private fun jsonTypeNameOf(value: Any?): String = when (value) {
    null -> "null"
    is String -> "string"
    is Boolean -> "boolean"
    is Number -> "number"
    is Map<*, *> -> "object"
    is List<*> -> "array"
    else -> "string"
  }
}
