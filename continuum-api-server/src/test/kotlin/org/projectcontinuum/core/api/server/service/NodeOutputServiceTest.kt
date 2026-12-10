package org.projectcontinuum.core.api.server.service

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.api.server.entity.jpa.WorkflowRunEntity
import org.projectcontinuum.core.api.server.exception.InvalidRequestException
import org.projectcontinuum.core.api.server.exception.ResourceNotFoundException
import org.projectcontinuum.core.api.server.model.CellDto
import org.projectcontinuum.core.api.server.model.Page
import org.projectcontinuum.core.api.server.model.WorkflowRunData
import org.projectcontinuum.core.api.server.repository.NodeOutputRepository
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import java.net.URI
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * Node outputs are addressed by the run's workflow id, the primary key of `workflow_runs`. Ownership of that row
 * decides access and is checked first; the output is then located through the reference stored in the row, because
 * every attempt of a node writes into its own execution folder.
 */
@Suppress("LargeClass")
class NodeOutputServiceTest {

  private val workflowId = "wf-7cac18ee"
  private val executionFolder = "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"

  private lateinit var nodeOutputRepository: NodeOutputRepository
  private lateinit var workflowRunRepository: WorkflowRunRepository
  private lateinit var service: NodeOutputService

  @BeforeEach
  fun setUp() {
    nodeOutputRepository = mock()
    workflowRunRepository = mock()
    whenever(methodCall = nodeOutputRepository.dataFileExtension).thenReturn("parquet")
    service = NodeOutputService(nodeOutputRepository = nodeOutputRepository, workflowRunRepository = workflowRunRepository)
  }

  private fun emptyPage() = Page<List<CellDto>>(
    data = emptyList(),
    currentPage = 0,
    currentPageSize = 10,
    totalPages = 0,
    totalElements = 0,
    hasNext = false,
    hasPrevious = false,
  )

  /** A run row whose record stores [reference] for `node-1` / `output` of the test run. */
  private fun run(
    workflowId: String = this.workflowId,
    workflowType: String = "IContinuumWorkflow",
    ownedBy: String = "alice",
    status: String = "FINISHED",
    reference: Any? = "{remote}$workflowId/node-1/$executionFolder/output.output.parquet",
  ) = WorkflowRunEntity(
    workflowId = workflowId,
    workflowType = workflowType,
    ownedBy = ownedBy,
    workflowUri = URI.create("file:///workflows/test.cwf"),
    status = status,
    data = WorkflowRunData(
      workflowSnapshot = ContinuumWorkflowModel(version = WORKFLOW_SUPPORTED_VERSION_MAX, name = "test"),
      nodeToOutputMap = if (reference == null) emptyMap() else mapOf("node-1" to mapOf("output" to mapOf("data" to reference))),
    ),
  )

  /** Makes [run] the row the owner lookup returns for alice. */
  private fun givenAliceOwns(run: WorkflowRunEntity) {
    whenever(
      methodCall = workflowRunRepository.findByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "alice"),
    ).thenReturn(run)
  }

  /** Lets any repository read return an empty page. */
  private fun givenAnyReadSucceeds() {
    whenever(
      methodCall = nodeOutputRepository.getOutput(
        workflowId = any(),
        nodeId = any(),
        outputId = any(),
        page = any(),
        pageSize = any(),
        cacheable = any(),
        executionFolder = any(),
      ),
    ).thenReturn(emptyPage())
  }

  /** Verifies that the repository was never asked to read anything. */
  private fun verifyNothingWasRead() {
    verify(mock = nodeOutputRepository, mode = never()).getOutput(
      workflowId = any(),
      nodeId = any(),
      outputId = any(),
      page = any(),
      pageSize = any(),
      cacheable = any(),
      executionFolder = any(),
    )
  }

  /** Reads one output as [ownedBy] with fixed paging, so each test states only what differs. */
  @Suppress("LongParameterList")
  private fun readOutput(
    ownedBy: String,
    workflowId: String,
    nodeId: String = "node-1",
    outputId: String = "output",
    page: Int = 0,
    pageSize: Int = 10,
  ) = service.getOutput(ownedBy = ownedBy, workflowId = workflowId, nodeId = nodeId, outputId = outputId, page = page, pageSize = pageSize)

  @Test
  fun `owner reads the output in the execution folder named by the run record`() {
    // Given alice owns a finished run whose record names an execution folder
    val page = emptyPage()
    givenAliceOwns(run = run())
    whenever(
      methodCall = nodeOutputRepository.getOutput(
        workflowId = workflowId,
        nodeId = "node-1",
        outputId = "output",
        page = 0,
        pageSize = 10,
        cacheable = true,
        executionFolder = executionFolder,
      ),
    ).thenReturn(page)

    // When she reads it, then she gets the repository's page for that folder
    assertSame(expected = page, actual = readOutput(ownedBy = "alice", workflowId = workflowId))
  }

  @Test
  fun `an output stored without an execution folder is not found`() {
    // Given a record whose reference has no execution folder (only 3 segments)
    givenAliceOwns(run = run(reference = "{remote}$workflowId/node-1/output.output.parquet"))

    // When she reads it, then it is not found and nothing is read
    assertThrows<ResourceNotFoundException> { readOutput(ownedBy = "alice", workflowId = workflowId) }
    verifyNothingWasRead()
  }

  @Test
  fun `ownership is checked by workflow id before the output is read`() {
    // Given alice owns the run
    givenAliceOwns(run = run())
    givenAnyReadSucceeds()

    // When she reads an output
    readOutput(ownedBy = "alice", workflowId = workflowId)

    // Then the ownership lookup by workflow id comes first, and the read uses the same id
    val order = inOrder(workflowRunRepository, nodeOutputRepository)
    order.verify(workflowRunRepository).findByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "alice")
    order.verify(nodeOutputRepository).getOutput(
      workflowId = workflowId,
      nodeId = "node-1",
      outputId = "output",
      page = 0,
      pageSize = 10,
      cacheable = true,
      executionFolder = executionFolder,
    )
  }

  @Test
  fun `another owner's output is not found and no data is located or read`() {
    // Given mallory does not own the run
    whenever(methodCall = workflowRunRepository.findByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "mallory")).thenReturn(null)

    // When she asks for its output, then it is not found and the repository is never asked
    assertThrows<ResourceNotFoundException> { readOutput(ownedBy = "mallory", workflowId = workflowId) }
    verifyNothingWasRead()
  }

  @Test
  fun `unknown run and another owner's run are indistinguishable`() {
    // Given no run is owned by anyone asking
    whenever(methodCall = workflowRunRepository.findByWorkflowIdAndOwnedBy(workflowId = any(), ownedBy = any())).thenReturn(null)

    // When an unknown id and someone else's id are read, even with ids that would be invalid
    val unknown = assertThrows<ResourceNotFoundException> {
      readOutput(ownedBy = "alice", workflowId = "no-such-workflow", nodeId = "n", outputId = "o")
    }
    val unowned = assertThrows<ResourceNotFoundException> {
      readOutput(ownedBy = "mallory", workflowId = workflowId, nodeId = "../x", outputId = "o")
    }

    // Then both fail with the same message, so a tenant cannot probe for other tenants' ids
    assertEquals(expected = "Workflow run not found", actual = unknown.message)
    assertEquals(expected = unknown.message, actual = unowned.message)
  }

  @ParameterizedTest
  @ValueSource(strings = ["../x", ".", "a/b", "a b", ""])
  fun `an invalid node or output id is still a client error for the owner`(hostile: String) {
    // Given alice owns the run
    givenAliceOwns(run = run())

    // When she sends an id that breaks the id rule as node or output, then it is a 400, not "not found"
    assertThrows<InvalidRequestException> { readOutput(ownedBy = "alice", workflowId = workflowId, nodeId = hostile) }
    assertThrows<InvalidRequestException> { readOutput(ownedBy = "alice", workflowId = workflowId, outputId = hostile) }
    verifyNothingWasRead()
  }

  @Test
  fun `invalid paging is still a client error for the owner`() {
    // Given alice owns the run
    givenAliceOwns(run = run())

    // When she asks for a negative page or a page size out of range, then it is a 400
    assertThrows<InvalidRequestException> { readOutput(ownedBy = "alice", workflowId = workflowId, page = -1) }
    assertThrows<InvalidRequestException> { readOutput(ownedBy = "alice", workflowId = workflowId, pageSize = 0) }
    verifyNothingWasRead()
  }

  @Test
  fun `no stored reference for the node and port is not found without reading storage`() {
    // Given a run whose record has no output for that node
    givenAliceOwns(run = run(reference = null))

    // When she reads it, then it is the same 404 as a missing object, and storage is never asked
    val notFound = assertThrows<ResourceNotFoundException> { readOutput(ownedBy = "alice", workflowId = workflowId) }
    assertEquals(expected = "Node output not found", actual = notFound.message)
    verifyNothingWasRead()
  }

  @Test
  fun `a stored reference to another run is not followed`() {
    // Given a record whose reference names a different run
    givenAliceOwns(run = run(reference = "{remote}other-run/node-1/$executionFolder/output.output.parquet"))

    // Then it is not found and nothing is read
    assertThrows<ResourceNotFoundException> { readOutput(ownedBy = "alice", workflowId = workflowId) }
    verifyNothingWasRead()
    verify(
      mock = workflowRunRepository,
      mode = never(),
    ).findByWorkflowIdAndOwnedBy(workflowId = "other-run", ownedBy = "alice")
  }

  @Test
  fun `a partial run can read a reused output through its same-owner producer run`() {
    val producerWorkflowId = "producer-run"
    givenAliceOwns(
      run(
        workflowType = WorkflowService.PARTIAL_WORKFLOW_TYPE,
        status = "RUNNING",
        reference = "{remote}$producerWorkflowId/node-1/$executionFolder/output.output.parquet",
      ),
    )
    whenever(
      methodCall = workflowRunRepository.findByWorkflowIdAndOwnedBy(
        workflowId = producerWorkflowId,
        ownedBy = "alice",
      ),
    ).thenReturn(run(workflowId = producerWorkflowId, status = "FINISHED", reference = null))
    givenAnyReadSucceeds()

    readOutput(ownedBy = "alice", workflowId = workflowId)

    verify(mock = workflowRunRepository).findByWorkflowIdAndOwnedBy(
      workflowId = producerWorkflowId,
      ownedBy = "alice",
    )
    verify(mock = nodeOutputRepository).getOutput(
      workflowId = producerWorkflowId,
      nodeId = "node-1",
      outputId = "output",
      page = 0,
      pageSize = 10,
      cacheable = true,
      executionFolder = executionFolder,
    )
  }

  @Test
  fun `a missing or foreign producer run is indistinguishable and is never read`() {
    val missingProducerId = "missing-producer"
    val foreignProducerId = "foreign-producer"
    whenever(
      methodCall = workflowRunRepository.findByWorkflowIdAndOwnedBy(
        workflowId = any(),
        ownedBy = any(),
      ),
    ).thenReturn(null)
    whenever(
      methodCall = workflowRunRepository.findByWorkflowIdAndOwnedBy(
        workflowId = workflowId,
        ownedBy = "alice",
      ),
    ).thenReturn(
      run(
        workflowType = WorkflowService.PARTIAL_WORKFLOW_TYPE,
        reference = "{remote}$missingProducerId/node-1/$executionFolder/output.output.parquet",
      ),
      run(
        workflowType = WorkflowService.PARTIAL_WORKFLOW_TYPE,
        reference = "{remote}$foreignProducerId/node-1/$executionFolder/output.output.parquet",
      ),
    )

    val missing = assertThrows<ResourceNotFoundException> {
      readOutput(ownedBy = "alice", workflowId = workflowId)
    }
    val foreign = assertThrows<ResourceNotFoundException> {
      readOutput(ownedBy = "alice", workflowId = workflowId)
    }

    assertEquals(expected = "Node output not found", actual = missing.message)
    assertEquals(expected = missing.message, actual = foreign.message)
    verifyNothingWasRead()
  }

  @ParameterizedTest
  @CsvSource("PENDING,false", "STARTED,false", "RUNNING,false", "FINISHED,true", "FAILED,true", "CANCELLED,true", "TERMINATED,true")
  fun `only the output of a run in a final status may come from the cache`(status: String, cacheable: Boolean) {
    // Given alice owns a run in that status
    givenAliceOwns(run = run(status = status))
    givenAnyReadSucceeds()

    // When she reads an output
    readOutput(ownedBy = "alice", workflowId = workflowId)

    // Then a run that is still going is read fresh, only a final one is served from the cache, and the execution
    // folder from the record is passed on either way
    verify(mock = nodeOutputRepository).getOutput(
      workflowId = workflowId,
      nodeId = "node-1",
      outputId = "output",
      page = 0,
      pageSize = 10,
      cacheable = cacheable,
      executionFolder = executionFolder,
    )
  }
}
