package org.projectcontinuum.core.bridge.service

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.bridge.model.NodeRegistration
import org.projectcontinuum.core.bridge.repository.NodeTreeEntryRepository
import java.time.Instant
import kotlin.test.assertEquals

class NodeTreeSyncServiceTest {

  private val registeredAt = Instant.parse("2026-01-01T00:00:00Z")
  private lateinit var repository: NodeTreeEntryRepository
  private lateinit var service: NodeTreeSyncService

  @BeforeEach
  fun setUp() {
    repository = mock()
    whenever(methodCall = repository.findPlacementsByNodeId(nodeId = any())).thenReturn(emptyList())
    service = NodeTreeSyncService(repository = repository)
  }

  @Test
  fun `the expiry is passed to every placement`() {
    // Given a node announced under two categories that already exist; when it is synced with an expiry;
    // then the repository upserts two placements, each with that expiry.
    val expiresAt = registeredAt.plusSeconds(180)
    whenever(methodCall = repository.findCategoryIdByParentAndName(parentId = anyOrNull(), name = eq(value = "a"))).thenReturn(1L)
    whenever(methodCall = repository.findCategoryIdByParentAndName(parentId = anyOrNull(), name = eq(value = "b"))).thenReturn(2L)

    sync(categories = listOf("a", "b"), expiresAt = expiresAt)

    val expiries = argumentCaptor<Instant>()
    verify(mock = repository, mode = times(numInvocations = 2)).upsertNodeEntry(
      parentId = anyOrNull(),
      name = any(),
      nodeId = any(),
      taskQueue = any(),
      workerId = any(),
      featureId = any(),
      nodeManifest = any(),
      documentationMarkdown = any(),
      extensions = any(),
      registeredAt = any(),
      lastSeenAt = any(),
      expiresAt = expiries.capture(),
    )
    assertEquals(expected = listOf<Instant?>(expiresAt, expiresAt), actual = expiries.allValues as List<Instant?>)
  }

  @Test
  fun `a missing expiry is passed on as null`() {
    // Given a node with no category and no expiry; when it is synced; then the single root-level upsert receives a
    // null expiry.
    sync(categories = emptyList(), expiresAt = null)

    val expiries = argumentCaptor<Instant>()
    verify(mock = repository).upsertNodeEntry(
      parentId = anyOrNull(),
      name = any(),
      nodeId = any(),
      taskQueue = any(),
      workerId = any(),
      featureId = any(),
      nodeManifest = any(),
      documentationMarkdown = any(),
      extensions = any(),
      registeredAt = any(),
      lastSeenAt = any(),
      expiresAt = expiries.capture(),
    )
    assertEquals(expected = listOf<Instant?>(null), actual = expiries.allValues as List<Instant?>)
  }

  @Test
  fun `a category that already exists is looked up and not inserted again`() {
    // Given a category that the lookup finds; when a node under it is synced; then no category insert is attempted.
    whenever(methodCall = repository.findCategoryIdByParentAndName(parentId = anyOrNull(), name = eq(value = "a"))).thenReturn(1L)

    sync(categories = listOf("a"), expiresAt = registeredAt.plusSeconds(180))

    verify(mock = repository, mode = never()).insertCategoryIfAbsent(parentId = anyOrNull(), name = any())
  }

  @Test
  fun `a category that does not exist yet is inserted`() {
    // Given a category the lookup does not find and an insert that returns id 7; when a node under it is synced;
    // then the category is inserted and the node is upserted under id 7.
    whenever(methodCall = repository.findCategoryIdByParentAndName(parentId = anyOrNull(), name = eq(value = "a"))).thenReturn(null)
    whenever(methodCall = repository.insertCategoryIfAbsent(parentId = anyOrNull(), name = eq(value = "a"))).thenReturn(7L)

    sync(categories = listOf("a"), expiresAt = registeredAt.plusSeconds(180))

    verify(mock = repository).insertCategoryIfAbsent(parentId = anyOrNull(), name = eq(value = "a"))
    verify(mock = repository).upsertNodeEntry(
      parentId = eq(value = 7L),
      name = any(),
      nodeId = any(),
      taskQueue = any(),
      workerId = any(),
      featureId = any(),
      nodeManifest = any(),
      documentationMarkdown = any(),
      extensions = any(),
      registeredAt = any(),
      lastSeenAt = any(),
      expiresAt = anyOrNull(),
    )
  }

  /** Syncs the sample node ("node-1") with the given categories and expiry through the service under test. */
  private fun sync(categories: List<String>, expiresAt: Instant?) {
    service.sync(
      registration = NodeRegistration(
        nodeId = "node-1",
        name = "Node 1",
        taskQueue = "queue-1",
        workerId = "worker-1",
        featureId = "org.example.feature",
        nodeManifest = "{}",
        documentationMarkdown = "# Docs",
        extensions = "{}",
        registeredAt = registeredAt,
        lastSeenAt = registeredAt,
        expiresAt = expiresAt,
      ),
      categories = categories,
    )
  }
}
