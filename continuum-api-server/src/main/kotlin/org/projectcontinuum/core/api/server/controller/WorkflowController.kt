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
import org.projectcontinuum.core.api.server.model.StartWorkflowResponse
import org.projectcontinuum.core.api.server.model.WorkflowValidationResponse
import org.projectcontinuum.core.api.server.service.WorkflowService
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MIN
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

@RestController
@RequestMapping("/api/v1/workflow", produces = ["application/json"])
@Tag(name = ApiTags.WORKFLOWS)
@SecurityRequirement(name = OpenApiConfig.USER_ID_SECURITY_SCHEME)
class WorkflowController(
  val workflowService: WorkflowService,
) {

  companion object {
    private const val WORKFLOW_ID_DESCRIPTION = "Workflow id returned by `POST /api/v1/workflow`."
  }

  @PostMapping(consumes = ["application/json"])
  @Operation(
    operationId = "startWorkflow",
    summary = "Start a workflow run",
    description = """
Starts one run of a complete workflow (the content of a `.cwf` file), owned by the caller. The workbench calls this
when the user runs the open workflow.

The workflow is first checked exactly like `POST /api/v1/workflow/validate`: unique node ids, every node id 1 to 64
letters, digits or underscores (`^[A-Za-z0-9_]{1,64}${'$'}`; the workbench's numeric ids qualify), every `data.nodeModel`
registered, edge endpoints and ports, no self or duplicate edges, one edge per input port, no cycles, and every node's
`properties` against the **registered** properties schema (the `propertiesSchema`, `inputs` and `outputs` in the body
are ignored), the workflow `name` must be a valid URI path (it becomes the run's `workflowUri`), and the workflow `version` must be a supported
workflow format version, any integer from $WORKFLOW_SUPPORTED_VERSION_MIN to $WORKFLOW_SUPPORTED_VERSION_MAX inclusive (a version outside that range is a 400 that names the range; a body without
`version` is a 400 "Failed to read request"; a `version` that is not a JSON integer, such as `1.0`, `"1"`, `true` or `null`, is a 400 whose detail says the version must be an integer). An invalid workflow is rejected with every problem listed, and nothing is stored or started. A node type
whose worker has not registered yet is an error: retry once the worker is up.

A body with a NUL character (`\u0000`) in any string value or object key (node properties, ids, names, nested
values) is rejected with 400 before it is read, because PostgreSQL cannot store it. This applies to every JSON body of
this API.

On success the run is recorded (`PENDING`) and a Temporal workflow is started; the response returns its workflow id.
Status then streams over MQTT (`continuum/workflow/execution/{workflowId}/update`) and is mirrored into
`GET /api/v1/workflow-runs/{workflowId}`. Not idempotent: every call starts a new run.""",
  )
  @OpenApiRequestBody(
    description = "The workflow to run.",
    required = true,
    content = [Content(mediaType = "application/json", examples = [ExampleObject(name = "twoNodes", summary = "Create Table → Text Normalizer", value = ApiExamples.TWO_NODE_WORKFLOW)])],
  )
  @ApiResponse(
    responseCode = "200",
    description = "Run started. `warnings` lists findings that did not block it.",
    content = [Content(mediaType = "application/json", schema = Schema(implementation = StartWorkflowResponse::class), examples = [ExampleObject(value = ApiExamples.START_RESPONSE)])],
  )
  @ApiResponse(
    responseCode = "400",
    description = "The workflow is invalid (`errors` lists every problem, for example a node id outside `^[A-Za-z0-9_]{1,64}\$`, which names the id, or a workflow `version` outside the supported range $WORKFLOW_SUPPORTED_VERSION_MIN to $WORKFLOW_SUPPORTED_VERSION_MAX), the body contains a NUL character anywhere (title `Invalid request body`, `pointer` names the place, `errors` has one entry), the body cannot be decoded with the charset its `Content-Type` declares, or its `Content-Type` names an unknown charset (title `Invalid request body`, no `pointer`), or the body is malformed (title `Bad Request`, detail `Failed to read request`, `errors` has one entry with that text; a workflow `version` that is not a JSON integer is such a body too, and its detail says the `version` must be a JSON integer).",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.WORKFLOW_VALIDATION_PROBLEM_SCHEMA), examples = [ExampleObject(name = "invalidProperties", summary = "A required property is missing", value = ApiExamples.INVALID_WORKFLOW_PROBLEM), ExampleObject(name = "invalidNodeId", summary = "A node key is not a valid node id", value = ApiExamples.INVALID_NODE_ID_PROBLEM), ExampleObject(name = "unsupportedVersion", summary = "The workflow format version is not supported", value = ApiExamples.UNSUPPORTED_VERSION_PROBLEM), ExampleObject(name = "versionNotInteger", summary = "The workflow version is not a JSON integer (for example 1.0 or \"1\")", value = ApiExamples.VERSION_NOT_INTEGER_PROBLEM), ExampleObject(name = "nulCharacter", summary = "A string or key in the body contains NUL", value = ApiExamples.NUL_IN_BODY_PROBLEM), ExampleObject(name = "undecodableBody", summary = "The body is not valid text in its declared charset", value = ApiExamples.UNDECODABLE_BODY_PROBLEM)])],
  )
  fun startWorkflow(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @RequestBody
    continuumWorkflowModel: ContinuumWorkflowModel,
  ): StartWorkflowResponse = workflowService.startWorkflow(continuumWorkflowModel, ownedBy)

  /**
   * Validates a workflow with the same checks as [startWorkflow] and nothing else: no run row and no Temporal call.
   * Always 200 for a well-formed body; `valid` and `errors` carry the verdict.
   */
  @PostMapping("/validate", consumes = ["application/json"])
  @Operation(
    operationId = "validateWorkflow",
    summary = "Check a workflow without running it",
    description = """
Runs exactly the checks of `POST /api/v1/workflow` against the live node registry and returns the verdict, without
storing or starting anything. Meant for editors and AI agents that want every error and warning while the workflow is
still being written.

An invalid workflow is a normal **200** with `valid: false`, so it can be told apart from a malformed body (400).
Read-only and idempotent (the result follows the registry, which changes when workers register).""",
  )
  @OpenApiRequestBody(
    description = "The workflow to check.",
    required = true,
    content = [Content(mediaType = "application/json", examples = [ExampleObject(name = "twoNodes", summary = "Create Table → Text Normalizer", value = ApiExamples.TWO_NODE_WORKFLOW)])],
  )
  @ApiResponse(
    responseCode = "200",
    description = "The verdict.",
    content = [Content(mediaType = "application/json", schema = Schema(implementation = WorkflowValidationResponse::class), examples = [ExampleObject(name = "invalid", value = ApiExamples.VALIDATION_RESPONSE_INVALID)])],
  )
  @ApiResponse(
    responseCode = "400",
    description = "The body is malformed (title `Bad Request`, detail `Failed to read request`, `errors` has one entry with that text; a workflow `version` that is not a JSON integer is such a body too, and its detail says the `version` must be a JSON integer), contains a NUL character anywhere (title `Invalid request body`, `pointer` names the place, `errors` has one entry), or cannot be decoded with the charset its `Content-Type` declares, or its `Content-Type` names an unknown charset (title `Invalid request body`, no `pointer`), exactly as on start. An invalid workflow is not a 400 here: it is a 200 with `valid: false`.",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.WORKFLOW_VALIDATION_PROBLEM_SCHEMA), examples = [ExampleObject(name = "versionNotInteger", summary = "The workflow version is not a JSON integer (for example 1.0 or \"1\")", value = ApiExamples.VERSION_NOT_INTEGER_VALIDATE_PROBLEM), ExampleObject(name = "nulCharacter", summary = "A string or key in the body contains NUL", value = ApiExamples.NUL_IN_BODY_PROBLEM), ExampleObject(name = "undecodableBody", summary = "The body is not valid text in its declared charset", value = ApiExamples.UNDECODABLE_BODY_PROBLEM)])],
  )
  fun validateWorkflow(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @RequestBody
    continuumWorkflowModel: ContinuumWorkflowModel,
  ): WorkflowValidationResponse = workflowService.validateWorkflow(workflow = continuumWorkflowModel, ownedBy = ownedBy)

  @PostMapping("/{workflowId}/cancel")
  @Operation(
    operationId = "cancelWorkflow",
    summary = "Cancel a running workflow",
    description = """
Asks one of the caller's runs to stop gracefully. The run is signalled at once (running nodes are told to stop and the
run reports `CANCELLED`), and 5 seconds later Temporal cancellation is requested. Returns as soon as the signal was
sent. Repeating it on a running workflow signals again; on a finished one it is a 404.""",
  )
  @ApiResponse(responseCode = "204", description = "Cancellation requested.")
  @ApiResponse(
    responseCode = "404",
    description = "No running workflow with this id is owned by the caller (unknown, another tenant's, or already finished).",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA), examples = [ExampleObject(value = ApiExamples.WORKFLOW_NOT_FOUND_PROBLEM)])],
  )
  fun cancelWorkflow(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(description = WORKFLOW_ID_DESCRIPTION, example = ApiExamples.WORKFLOW_ID)
    @PathVariable workflowId: String,
    @Parameter(description = "Why the run is cancelled; passed to the run's cancellation signal.", example = "Wrong input file")
    @RequestParam(required = false) reason: String?,
  ): ResponseEntity<Void> {
    workflowService.cancelWorkflow(ownedBy, workflowId, reason)
    return ResponseEntity.noContent().build()
  }

  @PostMapping("/{workflowId}/terminate")
  @Operation(
    operationId = "terminateWorkflow",
    summary = "Terminate a running workflow immediately",
    description = """
Stops one of the caller's runs without waiting for its nodes. The run is signalled at once; when it handles the signal
(normally within a fraction of a second) it reports `TERMINATED`, and everything it publishes afterwards says
`TERMINATED` too, even if its nodes would have finished within the 5 seconds. 5 seconds after the signal Temporal
terminates the run with `reason` (default "Terminated via API"); no code of the run executes after that. Once Temporal
has terminated it, the run record says `TERMINATED`, with `updatedAt` as the end time, also for a stuck run that could
not handle the signal. The first final status wins: a run that had already ended when the signal arrived keeps its
status, and a run that was cancelled before stays `CANCELLED` in its record although Temporal terminates it. Prefer
`cancel` unless the run is stuck. On a finished run it is a 404.""",
  )
  @ApiResponse(responseCode = "204", description = "Termination requested.")
  @ApiResponse(
    responseCode = "404",
    description = "No running workflow with this id is owned by the caller (unknown, another tenant's, or already finished).",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA), examples = [ExampleObject(value = ApiExamples.WORKFLOW_NOT_FOUND_PROBLEM)])],
  )
  fun terminateWorkflow(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(description = WORKFLOW_ID_DESCRIPTION, example = ApiExamples.WORKFLOW_ID)
    @PathVariable workflowId: String,
    @Parameter(description = "Why the run is terminated; recorded by Temporal.", example = "Stuck in an external call")
    @RequestParam(required = false) reason: String?,
  ): ResponseEntity<Void> {
    workflowService.terminateWorkflow(ownedBy, workflowId, reason)
    return ResponseEntity.noContent().build()
  }
}
