package org.projectcontinuum.core.api.server.controller

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.projectcontinuum.core.api.server.config.ApiTags
import org.projectcontinuum.core.api.server.config.OpenApiConfig
import org.projectcontinuum.core.api.server.exception.WorkflowScheduleNotFoundException
import org.projectcontinuum.core.api.server.model.CreateWorkflowScheduleRequest
import org.projectcontinuum.core.api.server.model.WorkflowScheduleResponse
import org.projectcontinuum.core.api.server.service.WorkflowScheduleService
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MIN
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

// LargeClass: OpenAPI annotation boilerplate; springdoc does not support extracting annotations from handler methods.
@Suppress("LargeClass")
@RestController
@RequestMapping("/api/v1/workflow/schedule", produces = ["application/json"])
@Tag(name = ApiTags.WORKFLOW_SCHEDULES)
@SecurityRequirement(name = OpenApiConfig.USER_ID_SECURITY_SCHEME)
class WorkflowScheduleController(
  private val workflowScheduleService: WorkflowScheduleService,
) {

  companion object {
    private const val SCHEDULE_ID_DESCRIPTION = "Schedule id (UUID) returned when the schedule was created."
  }

  @PostMapping(consumes = ["application/json"])
  @Operation(
    operationId = "createWorkflowSchedule",
    summary = "Create a cron schedule for a workflow",
    description = """
Creates a Temporal schedule that starts the given workflow on every match of `cronExpression` (in `timeZone`, default
UTC), owned by the caller. Used by the workbench's schedule dialog and the KNIME scheduler.

The workflow is validated exactly like `POST /api/v1/workflow` before anything is created, including its `version`, which
must be a supported workflow format version, any integer from $WORKFLOW_SUPPORTED_VERSION_MIN to $WORKFLOW_SUPPORTED_VERSION_MAX inclusive (a version outside that range is a 400 that names the range; a workflow without `version` is a 400 "Failed to read request"; a `version` that is not a JSON integer, such as `1.0`, `"1"`, `true` or `null`, is a 400 whose detail says the version must be an integer). It is stored as sent and is
**not** revalidated when the schedule fires; operators can check stored schedules with the administration endpoint.
Each fire starts a run (workflow id = schedule id) whose `scheduleId` is set in the run history. Not idempotent: every
call creates a new schedule.""",
  )
  @OpenApiRequestBody(
    description = "The schedule and the workflow it runs.",
    required = true,
    content = [Content(mediaType = "application/json", examples = [ExampleObject(name = "nightly", summary = "Every night at 02:00 Berlin time", value = ApiExamples.CREATE_SCHEDULE_REQUEST)])],
  )
  @ApiResponse(responseCode = "201", description = "Schedule created.")
  @ApiResponse(
    responseCode = "400",
    description = "The workflow is invalid (`errors` lists every problem, including a workflow `name` that is not a valid URI path, a node id outside `^[A-Za-z0-9_]{1,64}\$` and a workflow `version` outside the supported range $WORKFLOW_SUPPORTED_VERSION_MIN to $WORKFLOW_SUPPORTED_VERSION_MAX), Temporal rejected the cron expression or time zone, the body contains a NUL character anywhere (title `Invalid request body`, `pointer` names the place, `errors` has one entry), the body cannot be decoded with the charset its `Content-Type` declares, or its `Content-Type` names an unknown charset (title `Invalid request body`, no `pointer`), or the body is malformed (title `Bad Request`, detail `Failed to read request`, `errors` has one entry with that text; a workflow `version` that is not a JSON integer is such a body too, and its detail says the `version` must be a JSON integer).",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.WORKFLOW_VALIDATION_PROBLEM_SCHEMA), examples = [ExampleObject(name = "invalidProperties", summary = "A required property is missing", value = ApiExamples.INVALID_WORKFLOW_PROBLEM), ExampleObject(name = "invalidNodeId", summary = "A node key is not a valid node id", value = ApiExamples.INVALID_NODE_ID_PROBLEM), ExampleObject(name = "unsupportedVersion", summary = "The workflow format version is not supported", value = ApiExamples.UNSUPPORTED_VERSION_SCHEDULE_PROBLEM), ExampleObject(name = "versionNotInteger", summary = "The workflow version is not a JSON integer (for example 1.0 or \"1\")", value = ApiExamples.VERSION_NOT_INTEGER_SCHEDULE_PROBLEM), ExampleObject(name = "nulCharacter", summary = "A string or key in the body contains NUL", value = ApiExamples.NUL_IN_BODY_PROBLEM), ExampleObject(name = "undecodableBody", summary = "The body is not valid text in its declared charset", value = ApiExamples.UNDECODABLE_BODY_PROBLEM)])],
  )
  fun createSchedule(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @RequestBody request: CreateWorkflowScheduleRequest,
  ): ResponseEntity<WorkflowScheduleResponse> = ResponseEntity.status(HttpStatus.CREATED).body(workflowScheduleService.createSchedule(request, ownedBy))

  @GetMapping
  @Operation(
    operationId = "listWorkflowSchedules",
    summary = "List the caller's schedules",
    description = """
Lists the caller's schedules with their live Temporal state (`paused`, `nextRunTimes`), optionally only those with an
exact `name`. Read-only.""",
  )
  @ApiResponse(
    responseCode = "200",
    description = "The schedules.",
    content = [Content(mediaType = "application/json", array = ArraySchema(schema = Schema(implementation = WorkflowScheduleResponse::class)))],
  )
  @ApiResponse(
    responseCode = "500",
    description = "A stored schedule no longer exists in Temporal (the whole list fails), or Temporal failed.",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA))],
  )
  fun listSchedules(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(description = "Only schedules with exactly this name.", example = "nightly")
    @RequestParam(required = false) name: String?,
  ): List<WorkflowScheduleResponse> = workflowScheduleService.listSchedules(ownedBy, name)

  @GetMapping("/{scheduleId}")
  @Operation(
    operationId = "getWorkflowSchedule",
    summary = "Get one schedule",
    description = "Returns one of the caller's schedules with its live Temporal state. Read-only.",
  )
  @ApiResponse(responseCode = "200", description = "The schedule.")
  @ApiResponse(
    responseCode = "404",
    description = "No schedule with this id is owned by the caller, or it no longer exists in Temporal.",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA), examples = [ExampleObject(value = ApiExamples.SCHEDULE_NOT_FOUND_PROBLEM)])],
  )
  fun getSchedule(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(description = SCHEDULE_ID_DESCRIPTION, example = ApiExamples.SCHEDULE_ID)
    @PathVariable scheduleId: UUID,
  ): WorkflowScheduleResponse = workflowScheduleService.getSchedule(ownedBy, scheduleId)
    ?: throw WorkflowScheduleNotFoundException("Schedule $scheduleId not found")

  @PostMapping("/{scheduleId}/pause")
  @Operation(
    operationId = "pauseWorkflowSchedule",
    summary = "Pause a schedule",
    description = "Stops the schedule from firing until it is unpaused. Runs already started continue. Idempotent.",
  )
  @ApiResponse(responseCode = "204", description = "Paused.")
  @ApiResponse(
    responseCode = "404",
    description = "No schedule with this id is owned by the caller, or it no longer exists in Temporal.",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA), examples = [ExampleObject(value = ApiExamples.SCHEDULE_NOT_FOUND_PROBLEM)])],
  )
  fun pauseSchedule(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(description = SCHEDULE_ID_DESCRIPTION, example = ApiExamples.SCHEDULE_ID)
    @PathVariable scheduleId: UUID,
    @Parameter(description = "Note stored with the pause in Temporal.", example = "Paused for the database migration")
    @RequestParam(required = false) note: String?,
  ): ResponseEntity<Void> {
    workflowScheduleService.pauseSchedule(ownedBy, scheduleId, note)
    return ResponseEntity.noContent().build()
  }

  @PostMapping("/{scheduleId}/unpause")
  @Operation(
    operationId = "unpauseWorkflowSchedule",
    summary = "Resume a paused schedule",
    description = "Lets the schedule fire again from its next cron match (missed fires are not caught up). Idempotent.",
  )
  @ApiResponse(responseCode = "204", description = "Unpaused.")
  @ApiResponse(
    responseCode = "404",
    description = "No schedule with this id is owned by the caller, or it no longer exists in Temporal.",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA), examples = [ExampleObject(value = ApiExamples.SCHEDULE_NOT_FOUND_PROBLEM)])],
  )
  fun unpauseSchedule(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(description = SCHEDULE_ID_DESCRIPTION, example = ApiExamples.SCHEDULE_ID)
    @PathVariable scheduleId: UUID,
    @Parameter(description = "Note stored with the unpause in Temporal.", example = "Migration done")
    @RequestParam(required = false) note: String?,
  ): ResponseEntity<Void> {
    workflowScheduleService.unpauseSchedule(ownedBy, scheduleId, note)
    return ResponseEntity.noContent().build()
  }

  @PostMapping("/{scheduleId}/trigger")
  @Operation(
    operationId = "triggerWorkflowSchedule",
    summary = "Run a schedule's workflow now",
    description = """
Starts one run of the schedule's workflow immediately, outside the cron, even while paused. Not idempotent. The run's
workflow id is the schedule id, so Temporal's default overlap policy decides what happens while an earlier run of the
schedule is still going.""",
  )
  @ApiResponse(responseCode = "204", description = "Run requested.")
  @ApiResponse(
    responseCode = "404",
    description = "No schedule with this id is owned by the caller, or it no longer exists in Temporal.",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA), examples = [ExampleObject(value = ApiExamples.SCHEDULE_NOT_FOUND_PROBLEM)])],
  )
  fun triggerNow(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(description = SCHEDULE_ID_DESCRIPTION, example = ApiExamples.SCHEDULE_ID)
    @PathVariable scheduleId: UUID,
  ): ResponseEntity<Void> {
    workflowScheduleService.triggerNow(ownedBy, scheduleId)
    return ResponseEntity.noContent().build()
  }

  @DeleteMapping("/{scheduleId}")
  @Operation(
    operationId = "deleteWorkflowSchedule",
    summary = "Delete a schedule",
    description = """
Deletes the Temporal schedule and its record. Runs it already started continue; their `scheduleId` in the run history
becomes null. A second delete is a 404.""",
  )
  @ApiResponse(responseCode = "204", description = "Deleted.")
  @ApiResponse(
    responseCode = "404",
    description = "No schedule with this id is owned by the caller, or it no longer exists in Temporal.",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA), examples = [ExampleObject(value = ApiExamples.SCHEDULE_NOT_FOUND_PROBLEM)])],
  )
  fun deleteSchedule(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(description = SCHEDULE_ID_DESCRIPTION, example = ApiExamples.SCHEDULE_ID)
    @PathVariable scheduleId: UUID,
  ): ResponseEntity<Void> {
    workflowScheduleService.deleteSchedule(ownedBy, scheduleId)
    return ResponseEntity.noContent().build()
  }
}
