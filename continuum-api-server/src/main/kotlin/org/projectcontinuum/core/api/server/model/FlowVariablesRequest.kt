package org.projectcontinuum.core.api.server.model

import io.swagger.v3.oas.annotations.media.Schema
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData

/**
 * Body of `POST /api/v1/workflow/flow-variables`. Mirrors [StartPartialWorkflowRequest]'s shape (a whole workflow
 * plus cached outputs), because the editor already holds exactly that for the partial-run preview and can reuse it
 * here without a second round trip.
 */
@Schema(
  name = "FlowVariablesRequest",
  description = "A workflow, the node whose readable flow variables are wanted, and whichever node outputs the editor already has cached.",
)
data class FlowVariablesRequest(
  @field:Schema(description = "The whole workflow (the content of a `.cwf` file). Not validated against the live node registry: this endpoint only reads the graph shape (nodes, edges, each node's declared input ports) to compute the merge, so it works even while the workflow is still invalid or mid-edit.")
  val workflow: ContinuumWorkflowModel,
  @field:Schema(
    description = "Id of the node whose readable flow variables are wanted. May be a loop node itself (its own condition's point of view) or any other node of the workflow.",
    example = "normalize",
  )
  val targetNodeId: String,
  @field:Schema(
    description = "Each node's own (not yet merged) flow-variable output, keyed by node id, in the same shape as `GET /api/v1/workflow-runs/{workflowId}`'s `nodeToOutputMap` or `POST /api/v1/workflow/partial`'s request. Only the `\$variable` port of each entry is read; every other port (table outputs, etc.) is ignored. Nothing is fetched from storage for this endpoint: a node missing from this map, or with no `\$variable` port, simply contributes no variables of its own.",
    requiredMode = Schema.RequiredMode.NOT_REQUIRED,
  )
  val nodeToOutputsMap: Map<String, Map<String, PortData>> = emptyMap(),
)
