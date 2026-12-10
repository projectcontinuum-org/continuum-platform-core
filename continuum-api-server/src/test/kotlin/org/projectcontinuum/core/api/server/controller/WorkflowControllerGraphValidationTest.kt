package org.projectcontinuum.core.api.server.controller

import io.temporal.client.WorkflowClient
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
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
import org.projectcontinuum.core.commons.model.LoopNode
import org.projectcontinuum.core.commons.node.builtin.LoopNodeDescriptor
import org.projectcontinuum.core.commons.validation.NodeIdRule
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestConstructor.AutowireMode
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import tools.jackson.module.kotlin.jacksonObjectMapper
import kotlin.test.assertFalse

/**
 * The graph checks on `POST /api/v1/workflow`, through the real [WorkflowService] and
 * [ApiExceptionHandler]. Only Temporal, the DB and the registry lookup are mocked. Each rejected case must leave no
 * `workflow_runs` row behind and never reach Temporal.
 */
@WebMvcTest(WorkflowController::class)
@Import(WorkflowService::class, TimerWorkflowStopScheduler::class, ApiExceptionHandler::class)
@TestConstructor(autowireMode = AutowireMode.ALL)
@Suppress("LargeClass")
class WorkflowControllerGraphValidationTest(
  private val mockMvc: MockMvc,
  @MockitoBean private val workflowClient: WorkflowClient,
  @MockitoBean private val workflowRunRepository: WorkflowRunRepository,
  @MockitoBean private val nodeExplorerService: NodeExplorerService,
) {

  private val port = ContinuumWorkflowModel.NodePort(name = "table", contentType = "application/x-parquet")

  @BeforeEach
  fun registerNodes() {
    whenever(nodeExplorerService.getNodeMetadata("org.test.Source")).thenReturn(
      ContinuumWorkflowModel.NodeData(description = "", title = "Source", nodeModel = "org.test.Source", outputs = mapOf("out" to port)),
    )
    whenever(nodeExplorerService.getNodeMetadata("org.test.Step")).thenReturn(
      ContinuumWorkflowModel.NodeData(
        description = "",
        title = "Step",
        nodeModel = "org.test.Step",
        inputs = mapOf("in" to port),
        outputs = mapOf("out" to port),
        propertiesSchema = mapOf(
          "type" to "object",
          "properties" to mapOf("width" to mapOf("type" to "integer")),
          "required" to listOf("width"),
        ),
      ),
    )
    whenever(nodeExplorerService.getNodeMetadata(LoopNode.NODE_MODEL)).thenReturn(LoopNodeDescriptor.nodeData)
  }

  private fun loopNode(id: String, conditionJson: String = "\"vars[\\\"hasMore\\\"] == true\"") = """
    {"id": "$id", "type": "Loop", "position": {"x": 0, "y": 0}, "width": 520, "height": 320, "selected": false,
     "data": {"title": "Loop", "description": "", "nodeModel": "${LoopNode.NODE_MODEL}", "collapsed": false,
              "properties": {"condition": $conditionJson, "maxIterations": 50, "onLimit": "fail",
                             "onNonBooleanResult": "fail", "check": "after"}}}
  """.trimIndent()

  /** s -> X1 inside loop L, with [condition] as the loop's condition. */
  private fun loopWorkflowWithCondition(condition: String) = workflow(
    nodes = listOf(
      node(id = "s", model = "org.test.Source"),
      loopNode(id = "L", conditionJson = jacksonObjectMapper().writeValueAsString(condition)),
      memberNode(id = "X1", parent = "L"),
    ),
    edges = listOf(edge(source = "s", sourceHandle = "out", target = "X1", targetHandle = "in")),
  )

  private fun memberNode(id: String, parent: String) = """
    {"id": "$id", "type": "BaseNode", "parentId": "$parent", "extent": "parent", "position": {"x": 40, "y": 60},
     "width": 1, "height": 1, "selected": false,
     "data": {"title": "t", "description": "", "nodeModel": "org.test.Step", "properties": {"width": 1}}}
  """.trimIndent()

  /** s -> X1 -> Y -> X2 with X1 and X2 inside loop L and Y outside: a path that leaves the loop and comes back. */
  private val loopReentryWorkflow
    get() = workflow(
      nodes = listOf(
        node(id = "s", model = "org.test.Source"),
        loopNode(id = "L"),
        memberNode(id = "X1", parent = "L"),
        node(id = "Y", model = "org.test.Step"),
        memberNode(id = "X2", parent = "L"),
      ),
      edges = listOf(
        edge(source = "s", sourceHandle = "out", target = "X1", targetHandle = "in"),
        edge(source = "X1", sourceHandle = "out", target = "Y", targetHandle = "in"),
        edge(source = "Y", sourceHandle = "out", target = "X2", targetHandle = "in"),
      ),
    )

  private fun node(id: String, model: String, properties: String = """{"width": 1}""") = """
    {"id": "$id", "type": "default", "position": {"x": 0, "y": 0}, "width": 1, "height": 1, "selected": false,
     "data": {"title": "t", "description": "", "nodeModel": "$model", "properties": $properties}}
  """.trimIndent()

  private fun edge(source: String, sourceHandle: String, target: String, targetHandle: String) = """
    {"id": "$source-$sourceHandle-$target-$targetHandle", "source": "$source", "sourceHandle": "$sourceHandle",
     "target": "$target", "targetHandle": "$targetHandle"}
  """.trimIndent()

  private fun workflow(nodes: List<String>, edges: List<String>) = """{"version": 1, "name": "/systest/wf.cwf", "nodes": [${nodes.joinToString(",")}], "edges": [${edges.joinToString(",")}]}"""

  private fun startWorkflow(body: String) = mockMvc.perform(post("/api/v1/workflow").contentType(MediaType.APPLICATION_JSON).content(body))

  private fun assertRejected(body: String, vararg expectedInDetail: String) {
    val result = startWorkflow(body).andExpect(status().isBadRequest)
    expectedInDetail.forEach { result.andExpect(jsonPath("$.detail", containsString(it))) }

    verifyNoInteractions(workflowClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
  }

  @Test
  fun `a cycle is 400`() = assertRejected(
    workflow(
      listOf(node(id = "a", model = "org.test.Step"), node(id = "b", model = "org.test.Step")),
      listOf(edge(source = "a", sourceHandle = "out", target = "b", targetHandle = "in"), edge(source = "b", sourceHandle = "out", target = "a", targetHandle = "in")),
    ),
    "cycle through nodes 'a', 'b'",
  )

  @Test
  fun `a duplicate edge is 400`() = assertRejected(
    workflow(
      listOf(node(id = "s", model = "org.test.Source"), node(id = "a", model = "org.test.Step")),
      listOf(edge(source = "s", sourceHandle = "out", target = "a", targetHandle = "in"), edge(source = "s", sourceHandle = "out", target = "a", targetHandle = "in")),
    ),
    "listed more than once",
  )

  @Test
  fun `an unknown node id is 400`() = assertRejected(
    workflow(listOf(node(id = "x", model = "org.test.Missing")), emptyList()),
    "Node 'x': no registered node with id 'org.test.Missing'",
  )

  @Test
  fun `an unknown port is 400`() = assertRejected(
    workflow(
      listOf(node(id = "s", model = "org.test.Source"), node(id = "a", model = "org.test.Step")),
      listOf(edge(source = "s", sourceHandle = "nope", target = "a", targetHandle = "in"), edge(source = "s", sourceHandle = "out", target = "a", targetHandle = "nope")),
    ),
    "has no output port 'nope'",
    "has no input port 'nope'",
  )

  @Test
  fun `two edges into one input are 400`() = assertRejected(
    workflow(
      listOf(node(id = "s1", model = "org.test.Source"), node(id = "s2", model = "org.test.Source"), node(id = "a", model = "org.test.Step")),
      listOf(edge(source = "s1", sourceHandle = "out", target = "a", targetHandle = "in"), edge(source = "s2", sourceHandle = "out", target = "a", targetHandle = "in")),
    ),
    "already fed by s1.out",
  )

  @Test
  fun `a missing required property is 400`() = assertRejected(
    workflow(listOf(node(id = "a", model = "org.test.Step", properties = "{}")), emptyList()),
    "Node 'a' properties",
    "width",
  )

  @Test
  fun `all errors are returned in one response`() {
    val body = workflow(
      listOf(node(id = "a", model = "org.test.Step", properties = "{}"), node(id = "x", model = "org.test.Missing")),
      listOf(edge(source = "a", sourceHandle = "out", target = "a", targetHandle = "in")),
    )

    startWorkflow(body)
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.errors", hasSize<Any>(3)))

    verifyNoInteractions(workflowClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
  }

  // --- POST /api/v1/workflow/validate: the same checks, no run ---

  private fun validateWorkflow(body: String, userId: String? = null) = mockMvc.perform(
    post("/api/v1/workflow/validate")
      .contentType(MediaType.APPLICATION_JSON)
      .content(body)
      .apply { userId?.let { header("x-continuum-user-id", it) } },
  )

  @Test
  fun `validate reports every error as a 200 and never touches Temporal or the database`() {
    val body = workflow(
      nodes = listOf(node(id = "a", model = "org.test.Step", properties = "{}"), node(id = "x", model = "org.test.Missing")),
      edges = listOf(edge(source = "a", sourceHandle = "out", target = "a", targetHandle = "in")),
    )

    validateWorkflow(body)
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(false))
      .andExpect(jsonPath("$.nodeCount").value(2))
      .andExpect(jsonPath("$.edgeCount").value(1))
      .andExpect(jsonPath("$.errors", hasSize<Any>(3)))

    verifyNoInteractions(workflowClient)
    verifyNoInteractions(workflowRunRepository)
  }

  @Test
  fun `validate of a good workflow is valid and returns warnings without starting it`() {
    val body = workflow(nodes = listOf(node(id = "a", model = "org.test.Step")), edges = emptyList())

    validateWorkflow(body)
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(true))
      .andExpect(jsonPath("$.errors", hasSize<Any>(0)))
      .andExpect(jsonPath("$.warnings[?(@.message =~ /.*input port 'in' has no incoming edge.*/)].node").value("a"))

    verifyNoInteractions(workflowClient)
    verifyNoInteractions(workflowRunRepository)
  }

  @Test
  fun `validate accepts the owner header and works without it`() {
    val body = workflow(nodes = listOf(node(id = "a", model = "org.test.Step")), edges = emptyList())

    validateWorkflow(body = body, userId = "alice").andExpect(status().isOk).andExpect(jsonPath("$.valid").value(true))
    validateWorkflow(body = body).andExpect(status().isOk).andExpect(jsonPath("$.valid").value(true))
  }

  @Test
  fun `a path that leaves a loop and comes back is 400 on start`() = assertRejected(
    loopReentryWorkflow,
    "The edges leave loop 'L' and come back into it through 'Y'.",
  )

  @Test
  fun `a path that leaves a loop and comes back is valid false on validate`() {
    validateWorkflow(body = loopReentryWorkflow)
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(false))
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
      .andExpect(jsonPath("$.errors[0].node").value("L"))

    verifyNoInteractions(workflowClient)
    verifyNoInteractions(workflowRunRepository)
  }

  @Test
  fun `a loop with members connected through its members is valid`() {
    val body = workflow(
      nodes = listOf(node(id = "s", model = "org.test.Source"), loopNode(id = "L"), memberNode(id = "X1", parent = "L")),
      edges = listOf(edge(source = "s", sourceHandle = "out", target = "X1", targetHandle = "in")),
    )

    validateWorkflow(body = body)
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(true))
  }

  @Test
  fun `a rejected loop condition is 400 on start and valid false on validate, with one error on the condition`() {
    listOf(
      "now() > 1" to "does not type-check",
      "vars[\"p\"] + 1" to "does not return true or false",
      "cel.bind(a, 1, cel.bind(a, a + a, a > 0))" to "binds a name that is already bound",
    ).forEach { (condition, reason) ->
      val body = loopWorkflowWithCondition(condition = condition)

      assertRejected(body, "Loop 'L': the condition $reason")
      validateWorkflow(body = body)
        .andExpect(status().isOk)
        .andExpect(jsonPath("$.valid").value(false))
        .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
        .andExpect(jsonPath("$.errors[0].node").value("L"))
        .andExpect(jsonPath("$.errors[0].property").value("condition"))
    }
  }

  @Test
  fun `a full CEL condition is valid on validate`() {
    validateWorkflow(body = loopWorkflowWithCondition(condition = "vars[\"page\"] < 10 && vars[\"hasMore\"]"))
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(true))
  }

  @Test
  fun `validate and start agree on what is invalid`() {
    val body = workflow(
      nodes = listOf(node(id = "a", model = "org.test.Step"), node(id = "b", model = "org.test.Step")),
      edges = listOf(
        edge(source = "a", sourceHandle = "out", target = "b", targetHandle = "in"),
        edge(source = "b", sourceHandle = "out", target = "a", targetHandle = "in"),
      ),
    )

    validateWorkflow(body).andExpect(jsonPath("$.valid").value(false))
    startWorkflow(body).andExpect(status().isBadRequest)
  }

  // --- Node ids: letters, digits and underscores, 1 to 64 characters ---

  /** One registered source node with the key [nodeKey] and no edges, as a start body. */
  private fun singleNodeWorkflow(nodeKey: String) = workflow(nodes = listOf(node(id = nodeKey, model = "org.test.Source")), edges = emptyList())

  @Test
  fun `a node key containing NUL is 400 problem json naming where it is, and nothing is saved or started`() {
    // Given a node key with a NUL character, which the run record (PostgreSQL jsonb) cannot store; in JSON it is
    // the escape \u0000, so the body is written with that escape
    val body = singleNodeWorkflow(nodeKey = "a\\u0000b")

    // When the workflow is started
    startWorkflow(body = body)
      // Then the body check answers before validation: a 400 problem detail pointing at the node id
      .andExpect(status().isBadRequest)
      .andExpect(header().string("Content-Type", containsString("application/problem+json")))
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.pointer").value("/nodes/0/id"))
      .andExpect(jsonPath("$.detail", containsString("NUL character")))
      // and it has the documented shape of the endpoint's 400: one error, no warnings
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
      .andExpect(jsonPath("$.warnings", hasSize<Any>(0)))

    // And no run row was written and Temporal was never called
    verifyNoInteractions(workflowClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
  }

  /** A valid two-node workflow with [propertiesJson] as the second node's properties and [workflowName] as its name. */
  private fun workflowWith(propertiesJson: String = """{"width": 1}""", workflowName: String = "/systest/wf.cwf", edgeId: String? = null): String {
    val nodes = listOf(node(id = "s", model = "org.test.Source"), node(id = "a", model = "org.test.Step", properties = propertiesJson))
    val edgeJson = """{"id": "${edgeId ?: "s-out-a-in"}", "source": "s", "sourceHandle": "out", "target": "a", "targetHandle": "in"}"""
    return """{"version": 1, "name": "$workflowName", "nodes": [${nodes.joinToString(separator = ",")}], "edges": [$edgeJson]}"""
  }

  @ParameterizedTest
  @CsvSource(
    delimiter = '|',
    value = [
      "property value         | {\"width\": 1, \"text\": \"a\\u0000b\"} | /systest/wf.cwf | s-out-a-in    | /nodes/1/data/properties/text",
      "nested property value  | {\"width\": 1, \"o\": {\"l\": [\"x\\u0000\"]}} | /systest/wf.cwf | s-out-a-in | /nodes/1/data/properties/o/l/0",
      "property key           | {\"width\": 1, \"k\\u0000\": 1} | /systest/wf.cwf         | s-out-a-in    | /nodes/1/data/properties/k\\u0000",
      "workflow name          | {\"width\": 1}                     | wf\\u0000.cwf           | s-out-a-in    | /name",
      "edge id                | {\"width\": 1}                     | /systest/wf.cwf         | e\\u0000      | /edges/0/id",
    ],
  )
  fun `a NUL anywhere in the start body is 400 before anything is saved or started`(
    // The first CSV column labels the test case for readability; it is not referenced in the body.
    @Suppress("UNUSED_PARAMETER") place: String,
    propertiesJson: String,
    workflowName: String,
    edgeId: String,
    expectedPointer: String,
  ) {
    // Given an otherwise valid workflow with a NUL in one place (named by the first column)
    val body = workflowWith(propertiesJson = propertiesJson, workflowName = workflowName, edgeId = edgeId)

    // When it is started, then the answer is a 400 problem detail pointing at that place
    startWorkflow(body = body)
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.pointer").value(expectedPointer))

    // And nothing was stored and Temporal was never called
    verifyNoInteractions(workflowClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
  }

  @Test
  fun `the problem detail never contains the raw NUL character`() {
    // Given a NUL in a property value
    val body = workflowWith(propertiesJson = """{"width": 1, "text": "a\u0000b"}""")

    // When it is started
    val responseBody = startWorkflow(body = body).andExpect(status().isBadRequest).andReturn().response.contentAsString

    // Then the response carries no NUL (neither raw nor as a JSON escape) and no part of the value
    assertFalse(actual = responseBody.contains(char = '\u0000'), message = responseBody)
    assertFalse(actual = responseBody.contains(other = "\\u0000b"), message = responseBody)
  }

  @Test
  fun `validate also refuses a NUL in the body with the same 400`() {
    // Given a NUL in a property value, when the workflow is only validated
    validateWorkflow(body = workflowWith(propertiesJson = """{"width": 1, "text": "a\u0000b"}"""))
      // Then validate answers like start, so the two agree
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.pointer").value("/nodes/1/data/properties/text"))
  }

  @Test
  fun `a body with other control characters but no NUL still starts normally`() {
    // Given tabs and line breaks in a property value, which PostgreSQL can store
    val body = workflowWith(propertiesJson = """{"width": 1, "text": "a\tb\nc"}""")

    // When it is validated, then the NUL check lets it through
    validateWorkflow(body = body).andExpect(status().isOk).andExpect(jsonPath("$.valid").value(true))
  }

  /** Posts [body] to start as raw bytes with the literal `Content-Type` header [contentType]. */
  private fun startWorkflowAsBytes(body: ByteArray, contentType: String) = mockMvc.perform(post("/api/v1/workflow").contentType(contentType).content(body))

  @Test
  fun `a Latin-1 body with a NUL is 400 although it is not valid UTF-8`() {
    // Given a body declared as ISO-8859-1 whose property holds an e-acute (one byte 0xE9, broken UTF-8) and the
    // escape of a NUL, which the converter would decode as Latin-1 and bind
    val body = workflowWith(propertiesJson = """{"width": 1, "text": "caf\u00e9", "note": "a\u0000b"}""")
      .replace(oldValue = "caf\\u00e9", newValue = "caf\u00e9")
      .toByteArray(charset = Charsets.ISO_8859_1)

    // When it is started with that charset
    startWorkflowAsBytes(body = body, contentType = "application/json;charset=ISO-8859-1")
      // Then the NUL check reads it in its declared charset and refuses it, naming the place
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.pointer").value("/nodes/1/data/properties/note"))

    // And nothing was stored and Temporal was never called
    verifyNoInteractions(workflowClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
  }

  @Test
  fun `a valid Latin-1 body without NUL passes the body check`() {
    // Given a body declared as ISO-8859-1 with an e-acute and no NUL
    val body = workflowWith(propertiesJson = """{"width": 1, "text": "caf\u00e9"}""")
      .replace(oldValue = "caf\\u00e9", newValue = "caf\u00e9")
      .toByteArray(charset = Charsets.ISO_8859_1)

    // When it is validated with that charset, then it is read and validated normally
    mockMvc.perform(post("/api/v1/workflow/validate").contentType("application/json;charset=ISO-8859-1").content(body))
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(true))
  }

  @Test
  fun `a body its declared charset cannot decode is 400 without echoing any content`() {
    // Given a body declared as windows-1252 holding byte 0x81, which windows-1252 does not define
    val text = workflowWith(propertiesJson = """{"width": 1, "text": "SECRET_MARK"}""")
    val body = text.toByteArray(charset = Charsets.UTF_8).let { bytes ->
      val markerAt = text.indexOf(string = "SECRET_MARK")
      bytes.copyOf().also { copy -> copy[markerAt] = 0x81.toByte() }
    }

    // When it is started
    val response = startWorkflowAsBytes(body = body, contentType = "application/json;charset=windows-1252")
      // Then it is refused with the refused-body problem, without a pointer
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.detail", containsString("windows-1252")))
      .andExpect(jsonPath("$.pointer").doesNotExist())
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
      .andReturn().response.contentAsString

    // And no part of the body comes back, and nothing was stored or started
    assertFalse(actual = response.contains(other = "ECRET_MARK"), message = response)
    verifyNoInteractions(workflowClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
  }

  @Test
  fun `a body that names an unknown charset is 400 with the refused-body problem, not 415`() {
    // Given a start body whose Content-Type names a charset that does not exist
    val body = workflowWith().toByteArray(charset = Charsets.UTF_8)

    // When it is started, then it is the same 400 as an undecodable body and the made-up name is not echoed
    val response = startWorkflowAsBytes(body = body, contentType = "application/json;charset=klingon")
      .andExpect(status().isBadRequest)
      .andExpect(header().string("Content-Type", containsString("application/problem+json")))
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.pointer").doesNotExist())
      .andReturn().response.contentAsString
    assertFalse(actual = response.contains(other = "klingon"), message = response)
    verifyNoInteractions(workflowClient)
  }

  @Test
  fun `an unsupported media type is still 415`() {
    // Given a start body sent as plain text, a media type the endpoint does not consume
    // When it is started, then Spring's 415 is unchanged by the charset handling
    mockMvc.perform(post("/api/v1/workflow").contentType(MediaType.TEXT_PLAIN).content(workflowWith()))
      .andExpect(status().isUnsupportedMediaType)
  }

  @Test
  fun `a non-JSON media type with an unknown charset keeps its 415`() {
    // Given a start body sent as plain text whose charset parameter names a charset that does not exist
    val body = workflowWith().toByteArray(charset = Charsets.UTF_8)

    // When it is started, then the media type itself is refused, as for any plain-text body
    startWorkflowAsBytes(body = body, contentType = "text/plain;charset=klingon")
      .andExpect(status().isUnsupportedMediaType)
    verifyNoInteractions(workflowClient)
  }

  @Test
  fun `a malformed start body is 400 with the refused-body shape and does not echo the body`() {
    // Given a start body that is not valid JSON and carries a recognisable marker
    val response = startWorkflow(body = """{"version": 1, "name": SECRET_MARK""")
      // Then Spring's malformed-body 400 carries the documented errors and warnings lists
      .andExpect(status().isBadRequest)
      .andExpect(header().string("Content-Type", containsString("application/problem+json")))
      .andExpect(jsonPath("$.title").value("Bad Request"))
      .andExpect(jsonPath("$.detail").value("Failed to read request"))
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
      .andExpect(jsonPath("$.errors[0].message").value("Failed to read request"))
      .andExpect(jsonPath("$.warnings", hasSize<Any>(0)))
      .andReturn().response.contentAsString

    // And no part of the body comes back, and nothing was stored or started
    assertFalse(actual = response.contains(other = "ECRET_MARK"), message = response)
    verifyNoInteractions(workflowClient)
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
  }

  @Test
  fun `a malformed validate body is 400 with the refused-body shape`() {
    // Given a validate body that is not valid JSON, when it is validated
    validateWorkflow(body = "{not json")
      // Then it is the same refused-body shape as on start, not a 200 with valid false
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.detail").value("Failed to read request"))
      .andExpect(jsonPath("$.errors", hasSize<Any>(1)))
      .andExpect(jsonPath("$.errors[0].message").value("Failed to read request"))
      .andExpect(jsonPath("$.warnings", hasSize<Any>(0)))
    verifyNoInteractions(workflowClient)
  }

  @ParameterizedTest
  @ValueSource(strings = ["../escape", "a/b", "a\\\\b", ".", "..", "a\\u0001b", "a\\tb", "node-2", "a.b", "trigger:1", "a b"])
  fun `a node key outside the node id rule is 400 on start`(jsonEncodedKey: String) {
    // Given a node key that is a path, a dot name, has a control character or a character outside the allow-list
    // When the workflow is started, then it is rejected before anything is saved or started
    assertRejected(
      body = singleNodeWorkflow(nodeKey = jsonEncodedKey),
      expectedInDetail = arrayOf("is not a valid node id", NodeIdRule.PATTERN_TEXT),
    )
  }

  @Test
  fun `a node key longer than 64 characters is 400 on start`() {
    // Given a node key one character over the limit
    val tooLongKey = "a".repeat(n = NodeIdRule.MAX_LENGTH + 1)

    // When the workflow is started, then it is rejected
    assertRejected(body = singleNodeWorkflow(nodeKey = tooLongKey), expectedInDetail = arrayOf("is not a valid node id"))
  }

  @Test
  fun `an edge to a node key outside the rule is 400 and the bad key is named`() {
    // Given a valid source and a step whose key breaks the rule, connected by an edge
    val body = workflow(
      nodes = listOf(node(id = "s", model = "org.test.Source"), node(id = "bad-key", model = "org.test.Step")),
      edges = listOf(edge(source = "s", sourceHandle = "out", target = "bad-key", targetHandle = "in")),
    )

    // When the workflow is started, then it is rejected naming the bad key
    assertRejected(body = body, expectedInDetail = arrayOf("Node key 'bad-key' is not a valid node id"))
  }

  @Test
  fun `an edge to a node key that does not exist is 400`() {
    // Given an edge whose source names a key that is not a node, and is not a valid node id either
    val body = workflow(
      nodes = listOf(node(id = "a", model = "org.test.Step")),
      edges = listOf(edge(source = "../x", sourceHandle = "out", target = "a", targetHandle = "in")),
    )

    // When the workflow is started, then it is rejected with the missing source
    assertRejected(body = body, expectedInDetail = arrayOf("source node key '../x' does not exist"))
  }

  @Test
  fun `workbench numeric keys, underscores and a 64 character key start normally`() {
    // Given the keys the workbench generates (numbers) and hand-written ones within the rule
    val longestKey = "k".repeat(n = NodeIdRule.MAX_LENGTH)
    val body = workflow(
      nodes = listOf(
        node(id = "1", model = "org.test.Source"),
        node(id = "create_table_2", model = "org.test.Step"),
        node(id = longestKey, model = "org.test.Step"),
      ),
      edges = listOf(
        edge(source = "1", sourceHandle = "out", target = "create_table_2", targetHandle = "in"),
        edge(source = "create_table_2", sourceHandle = "out", target = longestKey, targetHandle = "in"),
      ),
    )

    // When the workflow is only validated (a start needs a Temporal stub), then the keys raise no error
    validateWorkflow(body = body)
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(true))
  }

  @Test
  fun `validate reports a node key outside the rule as valid false`() {
    // Given a workflow whose only node has a hyphen in its key
    // When it is validated, then the same rule as on start reports it, as a 200
    validateWorkflow(body = singleNodeWorkflow(nodeKey = "node-1"))
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.valid").value(false))
      .andExpect(jsonPath("$.errors[0].node").value("node-1"))
      .andExpect(jsonPath("$.errors[0].message", containsString("is not a valid node id")))
  }
}
