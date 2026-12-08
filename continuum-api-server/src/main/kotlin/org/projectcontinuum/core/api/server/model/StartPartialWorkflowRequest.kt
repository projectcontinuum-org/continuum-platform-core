package org.projectcontinuum.core.api.server.model

import io.swagger.v3.oas.annotations.media.Schema
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData

@Schema(
  name = "StartPartialWorkflowRequest",
  description = "A workflow, the node whose result is wanted, and the outputs earlier runs already produced."
)
data class StartPartialWorkflowRequest(
  @field:Schema(description = "The whole workflow (the content of a `.cwf` file). Validated exactly like `POST /api/v1/workflow`.")
  val workflow: ContinuumWorkflowModel,
  @field:Schema(
    description = "Id of the node whose result is wanted. Every ancestor unit must already have a reusable cached result; " +
      "missing ancestors are rejected instead of run. An ancestor loop runs again as a whole. Every other node ends " +
      "`NOT_REQUESTED`. A node inside a loop makes the whole loop the target.",
    example = "normalize"
  )
  val targetNodeId: String,
  @field:Schema(
    description = "Outputs of earlier runs to reuse instead of re-running, keyed by node id and then by output port id " +
      "(the `nodeToOutputMap` of `GET /api/v1/workflow-runs/{workflowId}`). Empty or omitted is accepted only when the " +
      "target has no required ancestor units outside its enclosing loop. Every ancestor unit must have a reusable cached " +
      "result, and every source port required to feed the target must be present. Every table " +
      "output must carry its location `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet` with a " +
      "`<workflowId>` of one of the caller's own runs, a `<nodeId>` equal to the key it is sent under and a `<port>` " +
      "equal to its port id; flow variables go on the `\$variable` port as an object; failed results (`\$error` or status " +
      "`FAILED`) are not accepted. The target and everything downstream of it must have no output, and a node with a " +
      "cached output needs every ancestor cached too.",
    requiredMode = Schema.RequiredMode.NOT_REQUIRED
  )
  val nodeToOutputsMap: Map<String, Map<String, PortData>> = emptyMap()
)
