package org.projectcontinuum.core.bridge.service

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.bridge.model.NodeRegistration
import org.projectcontinuum.core.bridge.repository.NodeTreePostgresFixture
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import kotlin.test.assertEquals

/** Runs the whole registration sync (categories, placements, expiry) on a real PostgreSQL server. */
@Testcontainers(disabledWithoutDocker = true)
class NodeTreeSyncServicePostgresTest {

  private val registeredAt = Instant.parse("2026-01-01T00:00:00Z")

  @BeforeEach
  fun setUp() {
    fixture.resetWithBridgeSchema()
  }

  @Test
  fun `every category placement of a node gets the same expiry`() {
    // Given a node announced under two category paths; when it is synced with an expiry; then both placements carry
    // that same expiry.
    val expiresAt = registeredAt.plusSeconds(180)

    sync(categories = listOf("analytics/data", "math/transform"), expiresAt = expiresAt)

    assertEquals(
      expected = listOf<Instant?>(expiresAt, expiresAt),
      actual = fixture.expiresAtOf(nodeId = "node-1"),
    )
  }

  @Test
  fun `a node with no category is stored at the root with its expiry`() {
    // Given a node announced with no category; when it is synced with an expiry; then one root-level row exists with
    // that expiry.
    val expiresAt = registeredAt.plusSeconds(180)

    sync(categories = emptyList(), expiresAt = expiresAt)

    assertEquals(expected = listOf<Instant?>(expiresAt), actual = fixture.expiresAtOf(nodeId = "node-1"))
  }

  @Test
  fun `the next registration refreshes the expiry on every placement`() {
    // Given a node synced under two categories; when it is synced again with a later expiry; then both placements
    // show the refreshed expiry.
    sync(categories = listOf("a/b", "c"), expiresAt = registeredAt.plusSeconds(180))
    val refreshed = registeredAt.plusSeconds(240)

    sync(categories = listOf("a/b", "c"), expiresAt = refreshed)

    assertEquals(expected = listOf<Instant?>(refreshed, refreshed), actual = fixture.expiresAtOf(nodeId = "node-1"))
  }

  @Test
  fun `a registration without an expiry clears it on every placement`() {
    // Given a node synced under two categories with an expiry; when it is synced again with no expiry (legacy);
    // then both placements have no expiry.
    sync(categories = listOf("a", "b"), expiresAt = registeredAt.plusSeconds(180))

    sync(categories = listOf("a", "b"), expiresAt = null)

    assertEquals(expected = listOf<Instant?>(null, null), actual = fixture.expiresAtOf(nodeId = "node-1"))
  }

  @Test
  fun `a repeated registration does not create categories or use up category ids`() {
    // Given a node synced once under the path a/b; when the same registration is repeated five times;
    // then the categories are unchanged and the id sequence advanced only by the node row's own upserts (the
    // category lookup comes before any insert, so no category id is drawn).
    sync(categories = listOf("a/b"), expiresAt = registeredAt.plusSeconds(180))
    val categoryIdsBefore = categoryIds()
    val sequenceBefore = nextSequenceValue()
    val repeats = 5

    repeat(times = repeats) { sync(categories = listOf("a/b"), expiresAt = registeredAt.plusSeconds(180)) }

    assertEquals(expected = categoryIdsBefore, actual = categoryIds())
    // The node row's own upsert draws one id per call even when it updates (PostgreSQL evaluates the default before
    // it detects the conflict); the two category segments must draw none.
    assertEquals(expected = sequenceBefore + repeats + 1, actual = nextSequenceValue())
  }

  @Test
  fun `moving a node to another category removes its old placement and keeps the expiry`() {
    // Given a node synced under the category "old"; when it is synced again under "new";
    // then only the "new" placement remains (the empty "old" category is pruned) and the expiry is kept.
    val expiresAt = registeredAt.plusSeconds(180)
    sync(categories = listOf("old"), expiresAt = expiresAt)

    sync(categories = listOf("new"), expiresAt = expiresAt)

    assertEquals(expected = listOf<Instant?>(expiresAt), actual = fixture.expiresAtOf(nodeId = "node-1"))
    assertEquals(expected = listOf("new"), actual = categoryNames())
  }

  /** Syncs the sample node ("node-1") with the given category paths and expiry through the real service. */
  private fun sync(categories: List<String>, expiresAt: Instant?) {
    fixture.syncService.sync(
      registration = NodeRegistration(
        nodeId = "node-1",
        name = "Node 1",
        taskQueue = "queue-1",
        workerId = "worker-1",
        featureId = "org.example.feature",
        nodeManifest = """{"title":"Node 1"}""",
        documentationMarkdown = "# Docs",
        extensions = "{}",
        registeredAt = registeredAt,
        lastSeenAt = registeredAt,
        expiresAt = expiresAt,
      ),
      categories = categories,
    )
  }

  private fun categoryIds(): List<Long> = fixture.jdbc.queryForList(
    "SELECT id FROM node_tree_entries WHERE type = 'CATEGORY' ORDER BY id",
    emptyMap<String, Any>(),
    Long::class.javaObjectType,
  ).filterNotNull()

  private fun categoryNames(): List<String> = fixture.jdbc.queryForList(
    "SELECT name FROM node_tree_entries WHERE type = 'CATEGORY' ORDER BY name",
    emptyMap<String, Any>(),
    String::class.java,
  ).filterNotNull()

  /** Draws one value from the id sequence, so a test can see whether anything used values in between. */
  private fun nextSequenceValue(): Long = fixture.jdbc.queryForObject(
    "SELECT nextval(pg_get_serial_sequence('node_tree_entries', 'id'))",
    emptyMap<String, Any>(),
    Long::class.javaObjectType,
  )!!

  companion object {
    @Container
    @JvmField
    val postgreSql = PostgreSQLContainer<Nothing>("postgres:16-alpine")

    private lateinit var fixture: NodeTreePostgresFixture

    @BeforeAll
    @JvmStatic
    fun createFixture() {
      fixture = NodeTreePostgresFixture(postgreSql = postgreSql)
    }

    @AfterAll
    @JvmStatic
    fun closeFixture() {
      fixture.close()
    }
  }
}
