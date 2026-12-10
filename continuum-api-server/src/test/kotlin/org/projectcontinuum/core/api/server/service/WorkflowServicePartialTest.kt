package org.projectcontinuum.core.api.server.service

import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.workflow.Functions
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.api.server.entity.jpa.WorkflowRunEntity
import org.projectcontinuum.core.api.server.exception.WorkflowValidationException
import org.projectcontinuum.core.api.server.model.StartPartialWorkflowRequest
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.projectcontinuum.core.commons.context.ContinuumOwnerContext
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.workflow.IPartialWorkflow
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Tests `WorkflowService.startPartialWorkflow`: the stages run before anything is stored or started. */
@Suppress("LargeClass")
class WorkflowServicePartialTest {

  private lateinit var workflowClient: WorkflowClient
  private lateinit var workflowRunRepository: WorkflowRunRepository
  private lateinit var nodeExplorerService: NodeExplorerService
  private lateinit var service: WorkflowService

  private val port = ContinuumWorkflowModel.NodePort(name = "table", contentType = "application/x-parquet")
  private val folder = "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"

  @BeforeEach
  fun setUp() {
    workflowClient = mock()
    workflowRunRepository = mock()
    nodeExplorerService = mock()
    service = WorkflowService(
      workflowClient = workflowClient,
      workflowRunRepository = workflowRunRepository,
      nodeExplorerService = nodeExplorerService,
      stopScheduler = WorkflowStopScheduler { _, stop -> stop() },
    )
    // One registered node type with an input and an output port, no required properties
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

  private fun node(id: String) = ContinuumWorkflowModel.Node(
    id = id,
    type = "default",
    position = ContinuumWorkflowModel.Position(x = 0.0, y = 0.0),
    width = 1,
    height = 1,
    selected = false,
    data = ContinuumWorkflowModel.NodeData(description = "", title = id, nodeModel = "org.test.Step"),
  )

  private fun edge(source: String, target: String) = ContinuumWorkflowModel.Edge(
    id = "$source-$target",
    source = source,
    target = target,
    sourceHandle = "out",
    targetHandle = "in",
  )

  /** A -> B -> C */
  private val chain = ContinuumWorkflowModel(
    version = WORKFLOW_SUPPORTED_VERSION_MAX,
    name = "/systest/wf.cwf",
    nodes = listOf(node(id = "A"), node(id = "B"), node(id = "C")),
    edges = listOf(edge(source = "A", target = "B"), edge(source = "B", target = "C")),
  )

  /** The cached output of [nodeId] as a run of [workflowId] stored it. */
  private fun cached(nodeId: String, workflowId: String) = mapOf(
    "out" to PortData(
      status = PortDataStatus.SUCCESS,
      contentType = "application/parquet",
      tableSpec = emptyList(),
      data = "{remote}$workflowId/$nodeId/$folder/output.out.parquet",
    ),
  )

  private fun execution(workflowId: String): WorkflowExecution = WorkflowExecution.newBuilder().setWorkflowId(workflowId).build()

  /** Runs [block] with the static `WorkflowClient.start(...)` of the three-argument partial method replaced. */
  private fun <T> withTemporalStart(onStart: () -> WorkflowExecution, block: () -> T): T {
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
      }.thenAnswer { onStart() }
      return block()
    }
  }

  private fun assertRejectedBeforeAnything(request: StartPartialWorkflowRequest): WorkflowValidationException {
    val rejection = assertThrows<WorkflowValidationException>(executable = {
      withTemporalStart(onStart = { error(message = "must not start") }) {
        service.startPartialWorkflow(request = request, ownedBy = "alice")
      }
    })
    // No row, no Temporal stub, no start
    verify(mock = workflowRunRepository, mode = never()).save(any<WorkflowRunEntity>())
    verifyNoInteractions(workflowClient)
    return rejection
  }

  @Test
  fun `a valid request saves a pending partial row with the cached outputs and starts the partial workflow`() {
    // Given alice owns run-1 and sends A's output from it, with C as target
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = "run-1", ownedBy = "alice")).thenReturn(true)
    val cachedOutputs = mapOf(
      "A" to cached(nodeId = "A", workflowId = "run-1"),
      "B" to cached(nodeId = "B", workflowId = "run-1"),
    )
    var ownerWhileStarting: String? = null

    // When the partial run is started
    val response = withTemporalStart(onStart = {
      ownerWhileStarting = ContinuumOwnerContext.get()
      execution(workflowId = "wf-partial")
    }) {
      service.startPartialWorkflow(
        request = StartPartialWorkflowRequest(workflow = chain, targetNodeId = "C", nodeToOutputsMap = cachedOutputs),
        ownedBy = "alice",
      )
    }

    // Then the response carries the started id
    assertEquals(expected = "wf-partial", actual = response.workflowId)
    // and one PENDING row owned by alice, typed IPartialWorkflow, with the cached outputs on it, was saved
    val saved = argumentCaptor<WorkflowRunEntity>()
    verify(mock = workflowRunRepository).save(saved.capture())
    assertEquals(expected = "alice", actual = saved.firstValue.ownedBy)
    assertEquals(expected = "PENDING", actual = saved.firstValue.status)
    assertEquals(expected = IPartialWorkflow::class.java.simpleName, actual = WorkflowService.PARTIAL_WORKFLOW_TYPE)
    assertEquals(expected = WorkflowService.PARTIAL_WORKFLOW_TYPE, actual = saved.firstValue.workflowType)
    assertEquals(expected = cachedOutputs, actual = saved.firstValue.data.nodeToOutputMap)
    // and the owner context was set for the Temporal headers during the start, and cleared afterwards
    assertEquals(expected = "alice", actual = ownerWhileStarting)
    assertNull(actual = ContinuumOwnerContext.get())
  }

  @Test
  fun `an empty cache is accepted for a target with ancestors because they run in the same run`() {
    // Given no cached outputs at all and C (with ancestors A and B) as target
    val response = withTemporalStart(onStart = { execution(workflowId = "wf-all") }) {
      service.startPartialWorkflow(
        request = StartPartialWorkflowRequest(workflow = chain, targetNodeId = "C"),
        ownedBy = "alice",
      )
    }

    // Then the run starts and a row is saved
    assertEquals(expected = "wf-all", actual = response.workflowId)
    verify(mock = workflowRunRepository).save(any<WorkflowRunEntity>())
  }

  @Test
  fun `a rule violation is a validation error and nothing is saved or started`() {
    // Given B is the target but already has an output
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = "run-1", ownedBy = "alice")).thenReturn(true)
    val request = StartPartialWorkflowRequest(
      workflow = chain,
      targetNodeId = "B",
      nodeToOutputsMap = mapOf(
        "A" to cached(nodeId = "A", workflowId = "run-1"),
        "B" to cached(nodeId = "B", workflowId = "run-1"),
      ),
    )

    val rejection = assertRejectedBeforeAnything(request = request)

    assertTrue(actual = rejection.errors.any { "Target 'B' cannot run" in it.message })
  }

  @Test
  fun `an unknown target is rejected`() {
    val rejection = assertRejectedBeforeAnything(
      request = StartPartialWorkflowRequest(workflow = chain, targetNodeId = "nope"),
    )

    assertEquals(
      expected = listOf("Target 'nope' is not a node of the workflow"),
      actual = rejection.errors.map { it.message },
    )
  }

  @Test
  fun `an invalid workflow is rejected like a start`() {
    // Given a workflow with a node whose type is not registered
    val bad = chain.copy(
      nodes = chain.nodes + ContinuumWorkflowModel.Node(
        id = "X",
        type = "default",
        position = ContinuumWorkflowModel.Position(x = 0.0, y = 0.0),
        width = 1,
        height = 1,
        selected = false,
        data = ContinuumWorkflowModel.NodeData(description = "", title = "X", nodeModel = "org.test.Unknown"),
      ),
    )

    val rejection = assertRejectedBeforeAnything(
      request = StartPartialWorkflowRequest(workflow = bad, targetNodeId = "C"),
    )

    assertTrue(actual = rejection.errors.isNotEmpty())
  }

  @Test
  fun `a cached location of another tenant's run is rejected and nothing is saved or started`() {
    // Given alice sends an output stored under bob's run
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = "run-bob", ownedBy = "alice")).thenReturn(false)
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = "run-1", ownedBy = "alice")).thenReturn(true)
    val request = StartPartialWorkflowRequest(
      workflow = chain,
      targetNodeId = "C",
      nodeToOutputsMap = mapOf(
        "A" to cached(nodeId = "A", workflowId = "run-bob"),
        "B" to cached(nodeId = "B", workflowId = "run-1"),
      ),
    )

    val rejection = assertRejectedBeforeAnything(request = request)

    assertTrue(actual = rejection.errors.single().message.contains(other = "does not point to an output of one of your runs"))
  }

  @Test
  fun `the shared rules are checked before the tenant lookup, so a broken request does no database lookup`() {
    val request = StartPartialWorkflowRequest(
      workflow = chain,
      targetNodeId = "C",
      nodeToOutputsMap = mapOf("C" to cached(nodeId = "C", workflowId = "run-bob")),
    )

    // The target already having an output breaks the rules
    assertRejectedBeforeAnything(request = request)

    verify(mock = workflowRunRepository, mode = never()).existsByWorkflowIdAndOwnedBy(workflowId = any(), ownedBy = any())
  }

  @Test
  fun `a failed temporal start removes the orphan row and rethrows`() {
    val failure = RuntimeException("temporal is down")
    whenever(methodCall = workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = "run-1", ownedBy = "alice")).thenReturn(true)

    val thrown = assertThrows<RuntimeException>(executable = {
      withTemporalStart(onStart = { throw failure }) {
        service.startPartialWorkflow(
          request = StartPartialWorkflowRequest(
            workflow = chain,
            targetNodeId = "C",
            nodeToOutputsMap = mapOf(
              "A" to cached(nodeId = "A", workflowId = "run-1"),
              "B" to cached(nodeId = "B", workflowId = "run-1"),
            ),
          ),
          ownedBy = "alice",
        )
      }
    })

    assertSame(expected = failure, actual = thrown)
    val saved = argumentCaptor<WorkflowRunEntity>()
    verify(mock = workflowRunRepository).save(saved.capture())
    verify(mock = workflowRunRepository).deleteById(saved.firstValue.workflowId)
    assertNull(actual = ContinuumOwnerContext.get())
  }
}
