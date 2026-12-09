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
Starts one run of a workflow that executes the **target** node and the ancestors it needs. Every ancestor with a
reusable cached result (carrying the source ports a running node reads) is reused and not re-run; every ancestor
without one runs in the same run, in dependency order, so the target can always run. Ancestor loops run again as a
whole. Every other node ends
`NOT_REQUESTED` (never scheduled, counted as done). It is meant for the workbench editor, to run the part of the workflow
in front of the node the user is looking at.

The request is checked completely **before** a run row or a Temporal workflow exists; a rejected request stores and
starts nothing. In order, the first failing stage answers with every problem of that stage:
1. The whole `workflow` is checked exactly like `POST /api/v1/workflow` (same errors, same limits).
2. The partial rules: `targetNodeId` is a node of the workflow; every key of `nodeToOutputsMap` is a node of the
   workflow; every cached entry holds a reusable result; the target has no output (a target inside a loop makes the whole
   loop the target); nothing downstream of the target has an output; and every cached node has all of its own upstream
   providers cached too and not running again (a cached node is only reusable when the nodes it reads from are cached
   with the port it reads and do not run: a loop the target needs re-runs fully unless all its members are cached (the loop node's own entry is optional), and a node re-runs when a
   running node reads a port of it that is not cached; a loop counts as a whole through its external inputs). Ancestors with no cache entry are fine as long as
   nothing cached sits below them: they simply run, and an empty map is valid. Each message names the nodes concerned.
3. The cached outputs: every table output must be a location `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet`
   of the node and port it is sent for, under a run **owned by the caller**. A location under another tenant's run
   and one under a run that does not exist give the identical message, so run ids cannot be probed. Flow variables go
   on the `${'$'}variable` port as an object; a failed result (`${'$'}error`, or status `FAILED`) is not accepted.

An empty or omitted `nodeToOutputsMap` is valid: every ancestor then runs together with the target. A body with a NUL character is rejected like on `POST /api/v1/workflow`.

On success the run is recorded (`PENDING`, `workflowType` `IPartialWorkflow`, the cached outputs already on its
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
    description = "The workflow is invalid (as on start), or the partial rules are broken (unknown target or cached node, cached entry without a reusable result, the target or a node downstream of it has an output, a cached node whose own upstream node is not cached or runs again in the same request, loop rules), or a cached output is not acceptable (location of a run the caller does not own or that does not exist, malformed location, failed result); `errors` lists every problem of the first failing stage. Also: a NUL character in the body (title `Invalid request body`), an undecodable body, or a malformed body such as a missing `workflow` or `targetNodeId` (title `Bad Request`, detail `Failed to read request`).",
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
