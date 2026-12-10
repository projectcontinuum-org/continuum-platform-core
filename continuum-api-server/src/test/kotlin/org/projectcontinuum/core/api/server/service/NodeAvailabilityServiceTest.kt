package org.projectcontinuum.core.api.server.service

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.api.server.exception.InvalidRequestException
import org.projectcontinuum.core.api.server.model.NodeAvailabilityItem
import org.projectcontinuum.core.api.server.model.NodeAvailabilityStatus
import org.projectcontinuum.core.api.server.repository.jdbc.NodeAvailabilityRow
import org.projectcontinuum.core.api.server.repository.jdbc.NodeTreeEntryRepository
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NodeAvailabilityServiceTest {

  private lateinit var repository: NodeTreeEntryRepository
  private lateinit var service: NodeAvailabilityService

  @BeforeEach
  fun setUp() {
    repository = mock()
    service = NodeAvailabilityService(repository = repository)
  }

  @Test
  fun `live, expired and unregistered ids get LIVE, EXPIRED and UNKNOWN`() {
    // Given a registry holding one live and one expired row, and no row for the third id
    whenever(methodCall = repository.findAvailabilityByNodeIdIn(nodeIds = listOf("a.Live", "b.Expired", "c.Missing"))).thenReturn(
      listOf(
        NodeAvailabilityRow(nodeId = "b.Expired", live = false),
        NodeAvailabilityRow(nodeId = "a.Live", live = true),
      ),
    )

    // When the three ids are checked
    val response = service.getAvailability(nodeIds = listOf("a.Live", "b.Expired", "c.Missing"))

    // Then each id carries its own status, in request order
    assertEquals(
      expected = listOf(
        NodeAvailabilityItem(nodeId = "a.Live", status = NodeAvailabilityStatus.LIVE),
        NodeAvailabilityItem(nodeId = "b.Expired", status = NodeAvailabilityStatus.EXPIRED),
        NodeAvailabilityItem(nodeId = "c.Missing", status = NodeAvailabilityStatus.UNKNOWN),
      ),
      actual = response.nodes,
    )
  }

  @Test
  fun `duplicate ids are answered once and queried once, keeping first-seen order`() {
    // Given a repeated id
    whenever(methodCall = repository.findAvailabilityByNodeIdIn(nodeIds = listOf("b", "a"))).thenReturn(
      listOf(NodeAvailabilityRow(nodeId = "a", live = true)),
    )

    // When it is checked
    val response = service.getAvailability(nodeIds = listOf("b", "a", "b", "a"))

    // Then there is one entry per distinct id, and the repository was asked exactly once for the distinct ids
    assertEquals(expected = listOf("b", "a"), actual = response.nodes.map { it.nodeId })
    verify(mock = repository).findAvailabilityByNodeIdIn(nodeIds = listOf("b", "a"))
  }

  @Test
  fun `an id with several registry rows is LIVE when any row is live`() {
    // Given two rows for one id, one expired and one live
    whenever(methodCall = repository.findAvailabilityByNodeIdIn(nodeIds = listOf("a"))).thenReturn(
      listOf(NodeAvailabilityRow(nodeId = "a", live = false), NodeAvailabilityRow(nodeId = "a", live = true)),
    )

    // When it is checked, then it is LIVE
    assertEquals(expected = NodeAvailabilityStatus.LIVE, actual = service.getAvailability(nodeIds = listOf("a")).nodes.single().status)
  }

  @Test
  fun `an empty list answers an empty list without querying`() {
    // When nothing is requested, then nothing is answered and the database is not touched
    assertTrue(actual = service.getAvailability(nodeIds = emptyList()).nodes.isEmpty())
    verifyNoInteractions(repository)
  }

  @Test
  fun `more than the maximum number of ids is rejected before any query`() {
    // Given one id more than allowed
    val tooMany = (0..NodeAvailabilityService.MAX_NODE_IDS).map { "node.$it" }

    // When checked, then the request is refused and the repository is not asked
    assertThrows<InvalidRequestException> { service.getAvailability(nodeIds = tooMany) }
    verify(mock = repository, mode = never()).findAvailabilityByNodeIdIn(nodeIds = tooMany)
  }

  @Test
  fun `exactly the maximum number of ids is accepted`() {
    // Given the maximum number of distinct ids, none registered
    val atLimit = (1..NodeAvailabilityService.MAX_NODE_IDS).map { "node.$it" }
    whenever(methodCall = repository.findAvailabilityByNodeIdIn(nodeIds = atLimit)).thenReturn(emptyList())

    // When checked, then all are UNKNOWN
    val response = service.getAvailability(nodeIds = atLimit)
    assertEquals(expected = atLimit.size, actual = response.nodes.size)
    assertTrue(actual = response.nodes.all { it.status == NodeAvailabilityStatus.UNKNOWN })
  }

  @Test
  fun `a blank id is rejected with its index`() {
    // When the second id is blank, then the request is refused and names index 1
    val failure = assertThrows<InvalidRequestException> { service.getAvailability(nodeIds = listOf("a", "  ")) }
    assertTrue(actual = failure.message!!.contains("index 1"), message = failure.message)
    verifyNoInteractions(repository)
  }

  @Test
  fun `an over-long id is rejected`() {
    // When an id exceeds the maximum length, then the request is refused
    val longId = "x".repeat(NodeAvailabilityService.MAX_NODE_ID_LENGTH + 1)
    assertThrows<InvalidRequestException> { service.getAvailability(nodeIds = listOf(longId)) }
    verifyNoInteractions(repository)
  }
}
