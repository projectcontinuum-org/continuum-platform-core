package org.projectcontinuum.core.api.server.service

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.kotlin.any
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.api.server.exception.InvalidRequestException
import org.projectcontinuum.core.api.server.exception.ResourceNotFoundException
import org.projectcontinuum.core.api.server.model.CellDto
import org.projectcontinuum.core.api.server.model.Page
import org.projectcontinuum.core.api.server.repository.NodeOutputRepository
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * Node outputs are stored and addressed by the run's workflow id, the primary key of `workflow_runs`. Ownership of
 * that row decides access, and it is checked before anything is located or read.
 */
class NodeOutputServiceTest {

  private val workflowId = "wf-7cac18ee"

  private lateinit var nodeOutputRepository: NodeOutputRepository
  private lateinit var workflowRunRepository: WorkflowRunRepository
  private lateinit var service: NodeOutputService

  @BeforeEach
  fun setUp() {
    nodeOutputRepository = mock()
    workflowRunRepository = mock()
    service = NodeOutputService(nodeOutputRepository = nodeOutputRepository, workflowRunRepository = workflowRunRepository)
  }

  private fun emptyPage() = Page<List<CellDto>>(
    data = emptyList(), currentPage = 0, currentPageSize = 10,
    totalPages = 0, totalElements = 0, hasNext = false, hasPrevious = false
  )

  /** Reads one output as [ownedBy] with fixed paging, so each test states only what differs. */
  private fun readOutput(ownedBy: String, workflowId: String, nodeId: String = "node-1", outputId: String = "output") =
    service.getOutput(ownedBy = ownedBy, workflowId = workflowId, nodeId = nodeId, outputId = outputId, page = 0, pageSize = 10)

  @Test
  fun `owner can read the output of their own run, addressed by workflow id`() {
    // Given alice owns the run and its output exists
    val page = emptyPage()
    whenever(workflowRunRepository.findStatusByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "alice")).thenReturn("FINISHED")
    whenever(
      nodeOutputRepository.getOutput(workflowId = workflowId, nodeId = "node-1", outputId = "output", page = 0, pageSize = 10, cacheable = true)
    ).thenReturn(page)

    // When she reads it, then she gets the repository's page
    assertSame(expected = page, actual = readOutput(ownedBy = "alice", workflowId = workflowId))
  }

  @Test
  fun `ownership is checked by workflow id before the output is read`() {
    // Given alice owns the run
    whenever(workflowRunRepository.findStatusByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "alice")).thenReturn("FINISHED")
    whenever(
      nodeOutputRepository.getOutput(workflowId = any(), nodeId = any(), outputId = any(), page = any(), pageSize = any(), cacheable = any())
    ).thenReturn(emptyPage())

    // When she reads an output
    readOutput(ownedBy = "alice", workflowId = workflowId)

    // Then the ownership lookup by workflow id comes first, and the read uses the same id
    val order = inOrder(workflowRunRepository, nodeOutputRepository)
    order.verify(workflowRunRepository).findStatusByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "alice")
    order.verify(nodeOutputRepository).getOutput(workflowId = workflowId, nodeId = "node-1", outputId = "output", page = 0, pageSize = 10)
  }

  @Test
  fun `another owner's output is not found and no data is located or read`() {
    // Given mallory does not own the run
    whenever(workflowRunRepository.findStatusByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "mallory")).thenReturn(null)

    // When she asks for its output, then it is not found and the repository is never asked
    assertThrows<ResourceNotFoundException> { readOutput(ownedBy = "mallory", workflowId = workflowId) }
    verify(nodeOutputRepository, never()).getOutput(workflowId = any(), nodeId = any(), outputId = any(), page = any(), pageSize = any(), cacheable = any())
  }

  @Test
  fun `unknown run and another owner's run are indistinguishable`() {
    // Given no run is owned by anyone asking
    whenever(workflowRunRepository.findStatusByWorkflowIdAndOwnedBy(workflowId = any(), ownedBy = any())).thenReturn(null)

    // When an unknown id and someone else's id are read
    val unknown = assertThrows<ResourceNotFoundException> {
      readOutput(ownedBy = "alice", workflowId = "no-such-workflow", nodeId = "n", outputId = "o")
    }
    val unowned = assertThrows<ResourceNotFoundException> {
      readOutput(ownedBy = "mallory", workflowId = workflowId, nodeId = "n", outputId = "o")
    }

    // Then both fail with the same message, so a tenant cannot probe for other tenants' ids
    assertEquals(expected = "Workflow run not found", actual = unknown.message)
    assertEquals(expected = unknown.message, actual = unowned.message)
  }

  @Test
  fun `validation of ids still applies to the owner`() {
    // Given alice owns the run but sends a node id the repository rejects
    whenever(workflowRunRepository.findStatusByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "alice")).thenReturn("FINISHED")
    whenever(nodeOutputRepository.getOutput(workflowId = workflowId, nodeId = "../x", outputId = "output", page = 0, pageSize = 10, cacheable = true))
      .thenThrow(InvalidRequestException(message = "Invalid nodeId"))

    // Then the rejection reaches her unchanged
    assertThrows<InvalidRequestException> { readOutput(ownedBy = "alice", workflowId = workflowId, nodeId = "../x") }
  }

  @ParameterizedTest
  @CsvSource("PENDING,false", "STARTED,false", "RUNNING,false", "FINISHED,true", "FAILED,true", "CANCELLED,true", "TERMINATED,true")
  fun `only the output of a run in a final status may come from the cache`(status: String, cacheable: Boolean) {
    // Given alice owns a run in that status
    whenever(workflowRunRepository.findStatusByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = "alice")).thenReturn(status)
    whenever(
      nodeOutputRepository.getOutput(workflowId = any(), nodeId = any(), outputId = any(), page = any(), pageSize = any(), cacheable = any())
    ).thenReturn(emptyPage())

    // When she reads an output
    readOutput(ownedBy = "alice", workflowId = workflowId)

    // Then a run that can still rewrite it is read fresh, and only a final one is served from the cache
    verify(nodeOutputRepository).getOutput(
      workflowId = workflowId, nodeId = "node-1", outputId = "output", page = 0, pageSize = 10, cacheable = cacheable
    )
  }
}
