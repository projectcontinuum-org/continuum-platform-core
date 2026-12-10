package org.projectcontinuum.core.api.server.controller

import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.workflow.Functions
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.api.server.entity.jpa.WorkflowRunEntity
import org.projectcontinuum.core.api.server.exception.ApiExceptionHandler
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.projectcontinuum.core.api.server.service.NodeExplorerService
import org.projectcontinuum.core.api.server.service.TimerWorkflowStopScheduler
import org.projectcontinuum.core.api.server.service.WorkflowService
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.workflow.IPartialWorkflow
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestConstructor.AutowireMode
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * `POST /api/v1/workflow/partial` through the real [WorkflowService] and [ApiExceptionHandler]; only Temporal, the
 * database and the node registry are mocked. Every rejected case must store nothing and never reach Temporal.
 */
@WebMvcTest(PartialWorkflowController::class)
@Import(WorkflowService::class, TimerWorkflowStopScheduler::class, ApiExceptionHandler::class)
@TestConstructor(autowireMode = AutowireMode.ALL)
@Suppress("LargeClass")
class PartialWorkflowControllerValidationTest(
  private val mockMvc: MockMvc,
  @MockitoBean private val workflowClient: WorkflowClient,
  @MockitoBean private val workflowRunRepository: WorkflowRunRepository,
  @MockitoBean private val nodeExplorerService: NodeExplorerService,
) {

  private val port = ContinuumWorkflowModel.NodePort(name = "table", contentType = "application/x-parquet")
  private val folder = "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"

  @BeforeEach
  fun registerNode() {
    whenever(methodCall = nodeExplorerService.getNodeMetadata(nodeId = "org.test.Step")).thenReturn(
      ContinuumWorkflowModel.NodeData(
        description = "",
        title = "Step",
        nodeModel = "org.test.Step",
        inputs = mapOf("in" to port),
        outputs = mapOf("out" to port),
      ),
    )
  }

  private fun nodeJson(id: String) = """
    {"id": "$id", "type": "default", "position": {"x": 0, "y": 0}, "width": 1, "height": 1, "selected": false,
     "data": {"title": "$id", "description": "", "nodeModel": "org.test.Step"}}
  """.trimIndent()

  private fun edgeJson(source: String, target: String) = """
    {"id": "$source-$target", "source": "$source", "sourceHandle": "out", "target": "$target", "targetHandle": "in"}
  """.trimIndent()

  /** A -> B -> C */
  private val chainJson = """
    {"version": 1, "name": "/systest/wf.cwf",
     "nodes": [${nodeJson(id = "A")}, ${nodeJson(id = "B")}, ${nodeJson(id = "C")}],
     "edges": [${edgeJson(source = "A", target = "B")}, ${edgeJson(source = "B", target = "C")}]}
  """.trimIndent()

  private fun cachedJson(nodeId: String, workflowId: String) = """
    "$nodeId": {"out": {"status": "SUCCESS", "contentType": "application/parquet", "tableSpec": [],
      "data": "{remote}$workflowId/$nodeId/$folder/output.out.parquet"}}
  """.trimIndent()

  private fun body(target: String = "\"C\"", cached: String = "") = """{"workflow": $chainJson, "targetNodeId": $target, "nodeToOutputsMap": {$cached}}"""

  private fun postPartial(content: String) = mockMvc.perform(post("/api/v1/workflow/partial").contentType(MediaType.APPLICATION_JSON).content(content))

  private fun assertNothingStoredOrStarted() {
    verifyNoInteractions(workflowClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
  }

  @Test
  fun `a valid request with cached ancestor outputs from the caller's run starts the run and returns its id`() {
    // Given the caller owns run-1 and sends A and B from it
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = "run-1", ownedBy = "alice")).thenReturn(true)
    whenever(methodCall = workflowClient.newWorkflowStub(eq(value = IPartialWorkflow::class.java), any<WorkflowOptions>()))
      .thenReturn(mock<IPartialWorkflow>())

    Mockito.mockStatic(WorkflowClient::class.java).use { static ->
      static.`when`<WorkflowExecution> {
        WorkflowClient.start(
          any<Functions.Func3<ContinuumWorkflowModel, Map<String, Map<String, PortData>>, String, Map<String, Map<String, PortData>>>>(),
          any(),
          any(),
          any(),
        )
      }.thenReturn(WorkflowExecution.newBuilder().setWorkflowId("wf-1").build())

      // When / then the id Temporal started comes back
      mockMvc.perform(
        post("/api/v1/workflow/partial").header("x-continuum-user-id", "alice")
          .contentType(MediaType.APPLICATION_JSON).content(
            body(
              cached = cachedJson(nodeId = "A", workflowId = "run-1") + "," +
                cachedJson(nodeId = "B", workflowId = "run-1"),
            ),
          ),
      )
        .andExpect(status().isOk)
        .andExpect(jsonPath("$.workflowId").value("wf-1"))
    }
  }

  @Test
  fun `an empty output map is accepted when the target has ancestors`() {
    whenever(methodCall = workflowClient.newWorkflowStub(eq(value = IPartialWorkflow::class.java), any<WorkflowOptions>()))
      .thenReturn(mock<IPartialWorkflow>())

    Mockito.mockStatic(WorkflowClient::class.java).use { static ->
      static.`when`<WorkflowExecution> {
        WorkflowClient.start(
          any<Functions.Func3<ContinuumWorkflowModel, Map<String, Map<String, PortData>>, String, Map<String, Map<String, PortData>>>>(),
          any(),
          any(),
          any(),
        )
      }.thenReturn(WorkflowExecution.newBuilder().setWorkflowId("wf-2").build())

      // When no cached output is sent, then the ancestors run in the same run and the request is valid
      mockMvc.perform(
        post("/api/v1/workflow/partial").header("x-continuum-user-id", "alice")
          .contentType(MediaType.APPLICATION_JSON).content(body()),
      )
        .andExpect(status().isOk)
        .andExpect(jsonPath("$.workflowId").value("wf-2"))
    }
  }

  @Test
  fun `a rule violation is 400 with the node-naming message and nothing is stored or started`() {
    // Given a target that already has an output
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = "run-1", ownedBy = "alice")).thenReturn(true)
    val cached = cachedJson(nodeId = "A", workflowId = "run-1") + "," +
      cachedJson(nodeId = "B", workflowId = "run-1") + "," +
      cachedJson(nodeId = "C", workflowId = "run-1")

    mockMvc.perform(
      post("/api/v1/workflow/partial").header("x-continuum-user-id", "alice")
        .contentType(MediaType.APPLICATION_JSON).content(body(cached = cached)),
    )
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.detail", containsString("Target 'C' cannot run: it already has an output")))

    assertNothingStoredOrStarted()
  }

  @Test
  fun `another tenant's location and a nonexistent run give the same 400 message`() {
    // Given neither run is owned by the caller
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = any(), ownedBy = any())).thenReturn(false)

    val foreign = postPartial(
      content = body(
        cached = cachedJson(nodeId = "A", workflowId = "run-bob") + "," +
          cachedJson(nodeId = "B", workflowId = "run-bob"),
      ),
    )
      .andExpect(status().isBadRequest).andReturn().response.contentAsString
    val missing = postPartial(
      content = body(
        cached = cachedJson(nodeId = "A", workflowId = "no-such-run") + "," +
          cachedJson(nodeId = "B", workflowId = "no-such-run"),
      ),
    )
      .andExpect(status().isBadRequest).andReturn().response.contentAsString

    // Then both bodies carry the same message and neither echoes the run id
    val tenantMessage = "Cached output 'out' of node 'A' does not point to an output of one of your runs."
    assert(value = foreign.contains(other = tenantMessage), lazyMessage = { foreign })
    assert(value = missing.contains(other = tenantMessage), lazyMessage = { missing })
    assert(value = !foreign.contains(other = "run-bob"), lazyMessage = { foreign })
    assertNothingStoredOrStarted()
  }

  @Test
  fun `a malformed cached location is 400`() {
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = "run-1", ownedBy = "anonymous"))
      .thenReturn(true)
    val cached =
      """"A": {"out": {"status": "SUCCESS", "contentType": "application/parquet", "tableSpec": [], "data": "{remote}../x/A/$folder/output.out.parquet"}},
      """ + cachedJson(nodeId = "B", workflowId = "run-1")

    postPartial(content = body(cached = cached))
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
      .andExpect(jsonPath("$.errors[0].message", containsString("invalid location")))

    assertNothingStoredOrStarted()
  }

  @Test
  fun `an invalid workflow is the same 400 as on start`() {
    val unknownNode = chainJson.replace(oldValue = "org.test.Step", newValue = "org.test.Unknown")

    postPartial(content = """{"workflow": $unknownNode, "targetNodeId": "C", "nodeToOutputsMap": {}}""")
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid workflow"))

    assertNothingStoredOrStarted()
  }

  @Test
  fun `a missing target, a missing workflow and a malformed body are 400`() {
    postPartial(content = """{"workflow": $chainJson, "nodeToOutputsMap": {}}""").andExpect(status().isBadRequest)
    postPartial(content = """{"targetNodeId": "C", "nodeToOutputsMap": {}}""").andExpect(status().isBadRequest)
    postPartial(content = "{not json").andExpect(status().isBadRequest)

    assertNothingStoredOrStarted()
  }

  @Test
  fun `a NUL character in the body is 400 before anything is read`() {
    postPartial(content = """{"workflow": $chainJson, "targetNodeId": "C\u0000", "nodeToOutputsMap": {}}""")
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid request body"))

    assertNothingStoredOrStarted()
  }
}
