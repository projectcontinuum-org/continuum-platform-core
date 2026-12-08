package org.projectcontinuum.core.api.server.controller

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.projectcontinuum.core.api.server.config.ApiTags
import org.projectcontinuum.core.api.server.config.OpenApiConfig
import org.projectcontinuum.core.api.server.model.StartPartialWorkflowRequest
import org.projectcontinuum.core.api.server.model.StartWorkflowResponse
import org.projectcontinuum.core.api.server.service.WorkflowService
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

/**
 * `POST /api/v1/workflow/partial`: starts a run that executes only what one node needs. Kept apart from
 * [WorkflowController] (same base path) so neither file grows with the other's documentation.
 */
@RestController
@RequestMapping("/api/v1/workflow", produces = ["application/json"])
@Tag(name = ApiTags.WORKFLOWS)
@SecurityRequirement(name = OpenApiConfig.USER_ID_SECURITY_SCHEME)
class PartialWorkflowController(
  val workflowService: WorkflowService
) {

  @PostMapping("/partial", consumes = ["application/json"])
  @Operation(
    operationId = "startPartialWorkflow",
    summary = "Start a partial workflow run",
    description = """
Starts one run of a workflow that executes only the **target** node and any required ancestor loops. Every ancestor
unit must already have a reusable cached result, and every cached source port needed to feed the target must be present;
missing ancestors are rejected instead of run. Ancestor loops run again as a whole. Every other node ends
`NOT_REQUESTED` (never scheduled, counted as done). It is meant for the workbench editor, to run the part of the workflow
in front of the node the user is looking at.

The request is checked completely **before** a run row or a Temporal workflow exists; a rejected request stores and
starts nothing. In order, the first failing stage answers with every problem of that stage:
1. The whole `workflow` is checked exactly like `POST /api/v1/workflow` (same errors, same limits).
2. The partial rules: `targetNodeId` is a node of the workflow; every key of `nodeToOutputsMap` is a node of the
   workflow; every ancestor unit has a reusable cached result and each required source port is cached; the target has no
   output (a target inside a loop makes the whole loop the target); nothing downstream of the target has an output; and
   cached outputs are upstream-closed (a node with a cached output has every ancestor cached; a loop counts as cached
   when it or any member is). Each message names the nodes concerned.
3. The cached outputs: every table output must be a location `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet`
   of the node and port it is sent for, under a run **owned by the caller**. A location under another tenant's run
   and one under a run that does not exist give the identical message, so run ids cannot be probed. Flow variables go
   on the `${'$'}variable` port as an object; a failed result (`${'$'}error`, or status `FAILED`) is not accepted.

An empty or omitted `nodeToOutputsMap` is valid only when the target has no required ancestor units outside its
enclosing loop. A body with a NUL character is rejected like on `POST /api/v1/workflow`.

On success the run is recorded (`PENDING`, `workflowType` `PartialWorkflow`, the cached outputs already on its
`nodeToOutputMap`) and started; the response returns its workflow id. Status, cancel and terminate work as for any run.

The output preview (`GET /api/v1/data/{workflowId}/nodes/{nodeId}/outputs/{outputId}`) of a partial run follows a reused
output's stored producer reference after checking that the caller owns the producing run. The same applies to unrelated
nodes that keep cached outputs.

Not idempotent: every call starts a new run."""
  )
  @OpenApiRequestBody(
    description = "The workflow, the target node and the cached outputs.",
    required = true,
    content = [Content(mediaType = "application/json", schema = Schema(implementation = StartPartialWorkflowRequest::class), examples = [ExampleObject(name = "reuseCreate", summary = "Run Text Normalizer, reuse Create Table", value = ApiExamples.PARTIAL_START_REQUEST)])]
  )
  @ApiResponse(
    responseCode = "200",
    description = "Run started. `warnings` lists findings of the workflow check that did not block it.",
    content = [Content(mediaType = "application/json", schema = Schema(implementation = StartWorkflowResponse::class), examples = [ExampleObject(value = ApiExamples.START_RESPONSE)])]
  )
  @ApiResponse(
    responseCode = "400",
    description = "The workflow is invalid (as on start), or the partial rules are broken (unknown target or cached node, missing cached ancestor result or required source port, the target or a node downstream of it has an output, loop rules, cached outputs not upstream-closed), or a cached output is not acceptable (location of a run the caller does not own or that does not exist, malformed location, failed result); `errors` lists every problem of the first failing stage. Also: a NUL character in the body (title `Invalid request body`), an undecodable body, or a malformed body such as a missing `workflow` or `targetNodeId` (title `Bad Request`, detail `Failed to read request`).",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.WORKFLOW_VALIDATION_PROBLEM_SCHEMA), examples = [ExampleObject(name = "partialRule", summary = "The target already has an output", value = ApiExamples.PARTIAL_RULE_PROBLEM), ExampleObject(name = "cachedLocation", summary = "A cached location is not one of the caller's runs", value = ApiExamples.PARTIAL_LOCATION_PROBLEM), ExampleObject(name = "invalidProperties", summary = "The workflow itself is invalid", value = ApiExamples.INVALID_WORKFLOW_PROBLEM), ExampleObject(name = "nulCharacter", summary = "A string or key in the body contains NUL", value = ApiExamples.NUL_IN_BODY_PROBLEM), ExampleObject(name = "undecodableBody", summary = "The body is not valid text in its declared charset", value = ApiExamples.UNDECODABLE_BODY_PROBLEM)])]
  )
  fun startPartialWorkflow(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @RequestBody
    request: StartPartialWorkflowRequest
  ): StartWorkflowResponse {
    return workflowService.startPartialWorkflow(request = request, ownedBy = ownedBy)
  }
}
