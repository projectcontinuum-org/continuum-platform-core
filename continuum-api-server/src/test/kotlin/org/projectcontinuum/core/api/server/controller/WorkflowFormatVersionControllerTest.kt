package org.projectcontinuum.core.api.server.controller

import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.schedules.Schedule
import io.temporal.client.schedules.ScheduleActionStartWorkflow
import io.temporal.client.schedules.ScheduleClient
import io.temporal.client.schedules.ScheduleDescription
import io.temporal.client.schedules.ScheduleHandle
import io.temporal.client.schedules.ScheduleInfo
import io.temporal.client.schedules.ScheduleSpec
import io.temporal.client.schedules.ScheduleState
import io.temporal.workflow.Functions
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.api.server.entity.jpa.WorkflowRunEntity
import org.projectcontinuum.core.api.server.exception.ApiExceptionHandler
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowScheduleRepository
import org.projectcontinuum.core.api.server.service.NodeExplorerService
import org.projectcontinuum.core.api.server.service.TimerWorkflowStopScheduler
import org.projectcontinuum.core.api.server.service.WorkflowScheduleService
import org.projectcontinuum.core.api.server.service.WorkflowService
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.WorkflowVersionNotIntegerException
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestConstructor.AutowireMode
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActions
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant

/**
 * The workflow format version on every HTTP path that leads to a run: start, dry run and schedule creation, through
 * the real [WorkflowService], [WorkflowScheduleService] and [ApiExceptionHandler]. Only Temporal, the database and
 * the node registry are mocked.
 *
 * The version is required and must be a JSON integer: a body without it, or with a decimal, a string, a boolean,
 * `null`, an array, an object or a number too large for an integer, cannot be read (400, the malformed-body problem;
 * the detail says the version must be an integer when it is present and of the wrong kind). Only the supported
 * version is accepted: another integer is an invalid workflow (400 on start and schedule creation, `valid: false` on
 * the dry run). Nothing is saved or sent to Temporal for a refused workflow. A body without the removed workflow `id`
 * is a normal, complete workflow.
 */
@WebMvcTest(controllers = [WorkflowController::class, WorkflowScheduleController::class])
@Import(WorkflowService::class, WorkflowScheduleService::class, TimerWorkflowStopScheduler::class, ApiExceptionHandler::class)
@TestConstructor(autowireMode = AutowireMode.ALL)
@Suppress("LargeClass")
class WorkflowFormatVersionControllerTest(
  private val mockMvc: MockMvc,
  @MockitoBean private val workflowClient: WorkflowClient,
  @MockitoBean private val workflowRunRepository: WorkflowRunRepository,
  @MockitoBean private val scheduleClient: ScheduleClient,
  @MockitoBean private val workflowScheduleRepository: WorkflowScheduleRepository,
  // Required in the Spring context (WorkflowService depends on it) but not referenced directly in tests.
  @Suppress("UnusedPrivateProperty")
  @MockitoBean private val nodeExplorerService: NodeExplorerService,
) {

  /**
   * An empty workflow body (no nodes, so the registry is never asked), with [versionMember] as its version member,
   * e.g. `"version": 1, ` or an empty string for no version at all. It never carries a workflow `id`.
   */
  private fun workflowBody(versionMember: String) = """{$versionMember"name": "examples/version-check.cwf", "nodes": [], "edges": []}"""

  /** A schedule request whose workflow is [workflowBody] with [versionMember]. */
  private fun scheduleBody(versionMember: String) = """{"name": "Hourly run", "cronExpression": "0 * * * *", "continuumWorkflowModel": ${workflowBody(versionMember = versionMember)}}"""

  private fun post(path: String, body: String): ResultActions = mockMvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(body))

  /** Checks that a refused request wrote nothing and reached neither Temporal nor the schedule store. */
  private fun assertNothingStartedOrSaved() {
    verifyNoInteractions(workflowClient)
    verifyNoInteractions(scheduleClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
    verifyNoInteractions(workflowScheduleRepository)
  }

  // --- A missing version: the body cannot be read ---

  @Test
  fun `a start without a version is 400 and nothing is started`() {
    // Given a workflow without a version, when it is started
    post(path = "/api/v1/workflow", body = workflowBody(versionMember = ""))
      // Then it is refused as a body that cannot be read, in the documented refused-body shape
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.detail").value("Failed to read request"))
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))

    // And nothing was saved or started
    assertNothingStartedOrSaved()
  }

  @Test
  fun `a dry run without a version is 400`() {
    // Given a workflow without a version, when it is validated, then the body is refused (not a 200 with errors)
    post(path = "/api/v1/workflow/validate", body = workflowBody(versionMember = ""))
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.detail").value("Failed to read request"))

    assertNothingStartedOrSaved()
  }

  @Test
  fun `a schedule without a workflow version is 400 and nothing is created`() {
    // Given a schedule request whose workflow has no version, when it is created
    post(path = "/api/v1/workflow/schedule", body = scheduleBody(versionMember = ""))
      // Then it is refused as a body that cannot be read
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.detail").value("Failed to read request"))

    // And no Temporal schedule or schedule row was created
    assertNothingStartedOrSaved()
  }

  // --- A version that is not a JSON integer: the body cannot be read, and the 400 says what the version must be ---

  /**
   * Checks the 400 of a version that is not a JSON integer: Spring's malformed-body problem in the documented shape
   * (`errors` with one entry, empty `warnings`), whose detail is the fixed text that names `version` and says it must
   * be an integer.
   */
  private fun ResultActions.andExpectVersionMustBeInteger(): ResultActions = andExpect(status().isBadRequest)
    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
    .andExpect(jsonPath("$.title").value("Bad Request"))
    .andExpect(jsonPath("$.detail").value(WorkflowVersionNotIntegerException.MESSAGE))
    .andExpect(jsonPath("$.detail", containsString("\"version\"")))
    .andExpect(jsonPath("$.detail", containsString("JSON integer")))
    .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
    .andExpect(jsonPath("$.errors[0].message").value(WorkflowVersionNotIntegerException.MESSAGE))
    .andExpect(jsonPath("$.warnings", hasSize<Any>(0)))

  @ParameterizedTest(name = "a start with version {0} is 400")
  @MethodSource("nonIntegerVersions")
  fun `a start with a version that is not a JSON integer is 400 and nothing is started`(versionToken: String) {
    // Given a workflow whose version is not an integer token (a decimal, a string, null, ...), when it is started
    post(path = "/api/v1/workflow", body = workflowBody(versionMember = """"version": $versionToken, """))
      // Then it is refused as a body that cannot be read, and the detail says the version must be an integer
      .andExpectVersionMustBeInteger()

    // And nothing was saved or started
    assertNothingStartedOrSaved()
  }

  @ParameterizedTest(name = "a dry run with version {0} is 400")
  @MethodSource("nonIntegerVersions")
  fun `a dry run with a version that is not a JSON integer is 400`(versionToken: String) {
    // Given the same kind of version, when the workflow is only validated
    post(path = "/api/v1/workflow/validate", body = workflowBody(versionMember = """"version": $versionToken, """))
      // Then the body is refused just as on start (not a 200 that reads it as version 1)
      .andExpectVersionMustBeInteger()

    assertNothingStartedOrSaved()
  }

  @ParameterizedTest(name = "a schedule with workflow version {0} is 400")
  @MethodSource("nonIntegerVersions")
  fun `a schedule whose workflow version is not a JSON integer is 400 and nothing is created`(versionToken: String) {
    // Given a schedule request whose nested workflow has such a version, when it is created
    post(path = "/api/v1/workflow/schedule", body = scheduleBody(versionMember = """"version": $versionToken, """))
      // Then it is refused exactly like a start of that workflow
      .andExpectVersionMustBeInteger()

    // And no Temporal schedule or schedule row was created
    assertNothingStartedOrSaved()
  }

  @Test
  fun `the 400 for a version that is not an integer repeats nothing the client sent`() {
    // Given a version that is a recognisable string, sent to every endpoint that reads a workflow
    val sent = "leaked-secret-9f3a"
    val versionMember = """"version": "$sent", """

    // When each is refused, then no part of the problem contains the value that was sent
    listOf(
      "/api/v1/workflow" to workflowBody(versionMember = versionMember),
      "/api/v1/workflow/validate" to workflowBody(versionMember = versionMember),
      "/api/v1/workflow/schedule" to scheduleBody(versionMember = versionMember),
    ).forEach { (path, body) ->
      post(path = path, body = body)
        .andExpect(status().isBadRequest)
        .andExpect(content().string(not(containsString(sent))))
    }

    assertNothingStartedOrSaved()
  }

  // --- An unsupported version: the workflow is invalid ---

  @ParameterizedTest
  @ValueSource(ints = [2, 0, -1])
  fun `a start with an unsupported version is 400 naming the supported version`(version: Int) {
    // Given a workflow of a version this server does not support (newer, zero or negative), when it is started
    post(path = "/api/v1/workflow", body = workflowBody(versionMember = """"version": $version, """))
      // Then it is an invalid workflow whose error names the sent and the supported version
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid workflow"))
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
      .andExpect(jsonPath("$.errors[0].message", containsString("format version $version is not supported")))
      .andExpect(jsonPath("$.errors[0].message", containsString("accepts version 1")))

    // And nothing was saved or started
    assertNothingStartedOrSaved()
  }

  @Test
  fun `a dry run with an unsupported version reports it as an error`() {
    // Given a workflow of version 2, when it is validated
    post(path = "/api/v1/workflow/validate", body = workflowBody(versionMember = """"version": 2, """))
      // Then the dry run answers normally with the version error, like any other invalid workflow
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(false))
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
      .andExpect(jsonPath("$.errors[0].message", containsString("accepts version 1")))

    assertNothingStartedOrSaved()
  }

  @Test
  fun `a schedule with an unsupported workflow version is 400 and nothing is created`() {
    // Given a schedule request whose workflow is version 2, when it is created
    post(path = "/api/v1/workflow/schedule", body = scheduleBody(versionMember = """"version": 2, """))
      // Then it is refused exactly like a start of that workflow
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid workflow"))
      .andExpect(jsonPath("$.errors[0].message", containsString("accepts version 1")))

    assertNothingStartedOrSaved()
  }

  // --- The supported version, without a workflow id: accepted ---

  @Test
  fun `a dry run of version 1 without an id is valid`() {
    // Given a version 1 workflow with no workflow id, when it is validated, then it is valid
    post(path = "/api/v1/workflow/validate", body = workflowBody(versionMember = """"version": 1, """))
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(true))
      .andExpect(jsonPath("$.errors", hasSize<Any>(0)))
  }

  @Test
  fun `a start of version 1 without an id is accepted and gets a server-assigned workflow id`() {
    // Given Temporal accepts the start and assigns the workflow id it was given
    whenever(
      methodCall = workflowClient.newWorkflowStub(Mockito.eq(IContinuumWorkflow::class.java), any<WorkflowOptions>()),
    ).thenReturn(mock<IContinuumWorkflow>())
    Mockito.mockStatic(WorkflowClient::class.java).use { static ->
      static.`when`<WorkflowExecution> {
        WorkflowClient.start(any<Functions.Func1<ContinuumWorkflowModel, Map<String, Map<String, PortData>>>>(), any())
      }.thenAnswer { WorkflowExecution.newBuilder().setWorkflowId("server-assigned").build() }

      // When a version 1 workflow without an id is started
      post(path = "/api/v1/workflow", body = workflowBody(versionMember = """"version": 1, """))
        // Then the start is accepted and answers with the id the server chose
        .andExpect(status().isOk)
        .andExpect(jsonPath("$.workflowId").value("server-assigned"))
    }

    // And the pending run row was written
    verify(mock = workflowRunRepository).save(any<WorkflowRunEntity>())
  }

  @Test
  fun `a schedule of a version 1 workflow without an id is created`() {
    // Given Temporal accepts the schedule and the database stores it
    val handle = mock<ScheduleHandle>()
    whenever(methodCall = handle.describe()).thenReturn(scheduleDescription())
    whenever(methodCall = scheduleClient.getHandle(any())).thenReturn(handle)
    whenever(methodCall = workflowScheduleRepository.save(any())).thenAnswer { invocation -> invocation.arguments[0] }

    // When a schedule of a version 1 workflow without an id is created
    post(path = "/api/v1/workflow/schedule", body = scheduleBody(versionMember = """"version": 1, """))
      // Then it is created and the stored workflow keeps its version
      .andExpect(status().isCreated)
      .andExpect(jsonPath("$.continuumWorkflowModel.version").value(1))
  }

  /** What Temporal describes for a freshly created, unpaused hourly schedule. */
  private fun scheduleDescription(): ScheduleDescription = ScheduleDescription(
    "schedule",
    ScheduleInfo(0, 0, 0, emptyList(), emptyList(), emptyList(), Instant.now(), Instant.now()),
    Schedule.newBuilder()
      .setAction(ScheduleActionStartWorkflow.newBuilder().setWorkflowType("IContinuumWorkflow").build())
      .setSpec(ScheduleSpec.newBuilder().setCronExpressions(listOf("0 * * * *")).build())
      .setState(ScheduleState.newBuilder().setPaused(false).build())
      .build(),
    emptyMap(),
    null,
    emptyMap(),
    null,
  )

  companion object {

    /**
     * Version values as they are written in the JSON body, none of which is a JSON integer that fits in an Int: the
     * decimals a lenient reader would round to 1, a string that holds a number, a boolean, null, an array, an object and
     * integers beyond the 32-bit range. A raw token is used (not a Kotlin value) so `1.0` and `1e0` reach the server as
     * they are written.
     */
    @JvmStatic
    fun nonIntegerVersions(): List<String> = listOf("1.9", "1.0", "1e0", "\"1\"", "true", "null", "[]", "{}", "2147483648", "-2147483649")
  }
}
