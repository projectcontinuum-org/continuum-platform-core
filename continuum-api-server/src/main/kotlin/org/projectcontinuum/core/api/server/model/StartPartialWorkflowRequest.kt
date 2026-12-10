package org.projectcontinuum.core.api.server.model

import io.swagger.v3.oas.annotations.media.Schema
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData

@Schema(
  name = "StartPartialWorkflowRequest",
  description = "A workflow, the node whose result is wanted, and the outputs earlier runs already produced.",
)
data class StartPartialWorkflowRequest(
  @field:Schema(description = "The whole workflow (the content of a `.cwf` file). Validated exactly like `POST /api/v1/workflow`.")
  val workflow: ContinuumWorkflowModel,
  @field:Schema(
    description = "Id of the node whose result is wanted. Ancestors with a reusable cached result (and the source ports " +
      "needed) are reused; ancestors without one run in the same run, in dependency order. An ancestor loop is reused as a whole when " +
      "every node inside it is cached (an entry for the loop node itself is optional) (and what it reads stays cached), otherwise it runs again " +
      "as a whole. Every other node ends " +
      "`NOT_REQUESTED`. A node inside a loop makes the whole loop the target.",
    example = "normalize",
  )
  val targetNodeId: String,
  @field:Schema(
    description = "Outputs of earlier runs to reuse instead of re-running, keyed by node id and then by output port id " +
      "(the `nodeToOutputMap` of `GET /api/v1/workflow-runs/{workflowId}`). Empty or omitted is accepted: all ancestors " +
      "then run with the target. A cached node is only accepted when every node it reads from is cached too, with a " +
      "reusable result on the port it reads and none of them runs again in the same request, e.g. a loop the target " +
      "needs that cannot be reused whole or a node a running node needs another port of (otherwise the request is rejected with 400); ancestors with no entry at " +
      "all run. Every table " +
      "output must carry its location `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet` with a " +
      "`<workflowId>` of one of the caller's own runs, a `<nodeId>` equal to the key it is sent under and a `<port>` " +
      "equal to its port id; flow variables go on the `\$variable` port as an object; failed results (`\$error` or status " +
      "`FAILED`) are not accepted. The target and everything downstream of it must have no output.",
    requiredMode = Schema.RequiredMode.NOT_REQUIRED,
  )
  val nodeToOutputsMap: Map<String, Map<String, PortData>> = emptyMap(),
)
