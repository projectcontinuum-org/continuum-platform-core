package org.projectcontinuum.core.bridge.repository

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs the registry upsert and the `schema.sql` migration against a real PostgreSQL server: the expiry column is
 * written by the production repository interface and the script is the one the service applies at start-up.
 */
@Testcontainers(disabledWithoutDocker = true)
class NodeTreeEntryRepositoryPostgresTest {

  private val registeredAt = Instant.parse("2026-01-01T00:00:00Z")

  @BeforeEach
  fun setUp() {
    fixture.resetWithBridgeSchema()
  }

  @Test
  fun `an upsert stores the expiry on a new row`() {
    // Given an empty table; when a node is upserted with an expiry; then the new row holds that expiry.
    val expiresAt = registeredAt.plusSeconds(180)

    upsert(nodeId = "node-1", expiresAt = expiresAt)

    assertEquals(expected = listOf<Instant?>(expiresAt), actual = fixture.expiresAtOf(nodeId = "node-1"))
  }

  @Test
  fun `a later upsert overwrites the expiry`() {
    // Given a stored node with an expiry; when it is upserted again with a later expiry; then the row is updated
    // (not duplicated) and holds the later expiry.
    upsert(nodeId = "node-1", expiresAt = registeredAt.plusSeconds(180))
    val later = registeredAt.plusSeconds(240)

    upsert(nodeId = "node-1", expiresAt = later)

    assertEquals(expected = listOf<Instant?>(later), actual = fixture.expiresAtOf(nodeId = "node-1"))
  }

  @Test
  fun `a registration without an expiry clears an expiry set earlier`() {
    // Given a stored node with an expiry; when it is upserted with no expiry (a legacy message);
    // then the expiry becomes null.
    upsert(nodeId = "node-1", expiresAt = registeredAt.plusSeconds(180))

    upsert(nodeId = "node-1", expiresAt = null)

    assertEquals(expected = listOf<Instant?>(null), actual = fixture.expiresAtOf(nodeId = "node-1"))
  }

  @Test
  fun `a registration without an expiry creates the row with no expiry`() {
    // Given an empty table; when a node is upserted with no expiry; then the row is created with a null expiry.
    upsert(nodeId = "node-1", expiresAt = null)

    assertEquals(expected = listOf<Instant?>(null), actual = fixture.expiresAtOf(nodeId = "node-1"))
  }

  @Test
  fun `replicas of one node share one row and the later expiry wins`() {
    // Given two replicas (different worker ids) announcing the same node with different expiries; when both are
    // upserted in turn; then there is one row, with the later message's expiry and worker id.
    val firstExpiry = registeredAt.plusSeconds(180)
    val secondExpiry = registeredAt.plusSeconds(200)

    upsert(nodeId = "node-1", workerId = "worker-a", expiresAt = firstExpiry)
    upsert(nodeId = "node-1", workerId = "worker-b", expiresAt = secondExpiry)

    assertEquals(expected = listOf<Instant?>(secondExpiry), actual = fixture.expiresAtOf(nodeId = "node-1"))
    val workerIds = fixture.jdbc.queryForList(
      "SELECT worker_id FROM node_tree_entries WHERE node_id = :nodeId",
      mapOf("nodeId" to "node-1"),
      String::class.java,
    )
    assertEquals(expected = listOf("worker-b"), actual = workerIds)
  }

  @Test
  fun `the expiry of one node does not change the expiry of another`() {
    // Given a node with an expiry; when a different node is upserted with no expiry; then the first node's expiry
    // is untouched.
    val firstExpiry = registeredAt.plusSeconds(180)
    upsert(nodeId = "node-1", expiresAt = firstExpiry)

    upsert(nodeId = "node-2", expiresAt = null)

    assertEquals(expected = listOf<Instant?>(firstExpiry), actual = fixture.expiresAtOf(nodeId = "node-1"))
    assertEquals(expected = listOf<Instant?>(null), actual = fixture.expiresAtOf(nodeId = "node-2"))
  }

  @Test
  fun `a database created before the expiry column gets it without losing a row`() {
    // Given a table created the old way (no expires_at column) holding one node;
    // when the bridge's schema script runs; then the column exists and the old row is still there with no expiry.
    fixture.jdbc.jdbcOperations.execute("DROP TABLE IF EXISTS node_tree_entries CASCADE")
    fixture.jdbc.jdbcOperations.execute(PREVIOUS_TABLE_DDL)
    fixture.jdbc.jdbcOperations.execute(
      """
        INSERT INTO node_tree_entries (type, name, node_id, task_queue, worker_id, node_manifest)
        VALUES ('CONTINUUM_NODE', 'Old node', 'old-node', 'queue', 'worker', '{"title":"Old node"}')
      """.trimIndent(),
    )

    fixture.runBridgeSchema()

    assertTrue(actual = columnExists(columnName = "expires_at"))
    assertEquals(expected = 1, actual = rowCount())
    assertEquals(expected = listOf<Instant?>(null), actual = fixture.expiresAtOf(nodeId = "old-node"))
  }

  @Test
  fun `running the schema a second time changes nothing`() {
    // Given a table with one node and an expiry; when the schema script runs twice more; then nothing fails and the
    // row and its expiry are unchanged (the script is idempotent, as it runs at every start).
    upsert(nodeId = "node-1", expiresAt = registeredAt.plusSeconds(180))

    fixture.runBridgeSchema()
    fixture.runBridgeSchema()

    assertEquals(expected = 1, actual = rowCount())
    assertEquals(
      expected = listOf<Instant?>(registeredAt.plusSeconds(180)),
      actual = fixture.expiresAtOf(nodeId = "node-1"),
    )
  }

  @Test
  fun `the expiry column is nullable`() {
    // Given the schema as created by the script; when the column's definition is read from the catalog;
    // then it allows null (legacy registrations and categories have no expiry).
    val isNullable = fixture.jdbc.queryForObject(
      """
        SELECT is_nullable = 'YES' FROM information_schema.columns
        WHERE table_name = 'node_tree_entries' AND column_name = 'expires_at'
      """.trimIndent(),
      emptyMap<String, Any>(),
      Boolean::class.java,
    )

    assertEquals(expected = true, actual = isNullable)
  }

  /** Upserts a root-level node through the real repository, with the given expiry and otherwise fixed sample data. */
  private fun upsert(
    nodeId: String,
    workerId: String = "worker-1",
    expiresAt: Instant?,
  ) {
    fixture.repository.upsertNodeEntry(
      parentId = null,
      name = "Node $nodeId",
      nodeId = nodeId,
      taskQueue = "queue-1",
      workerId = workerId,
      featureId = "org.example.feature",
      nodeManifest = """{"title":"Node $nodeId"}""",
      documentationMarkdown = "# Docs",
      extensions = "{}",
      registeredAt = registeredAt,
      lastSeenAt = registeredAt,
      expiresAt = expiresAt,
    )
  }

  private fun rowCount(): Int = fixture.jdbc.queryForObject(
    "SELECT COUNT(*) FROM node_tree_entries",
    emptyMap<String, Any>(),
    Int::class.java,
  ) ?: 0

  private fun columnExists(columnName: String): Boolean = fixture.jdbc.queryForObject(
    """
      SELECT COUNT(*) > 0 FROM information_schema.columns
      WHERE table_name = 'node_tree_entries' AND column_name = :columnName
    """.trimIndent(),
    mapOf("columnName" to columnName),
    Boolean::class.java,
  ) ?: false

  companion object {
    @Container
    @JvmField
    val postgreSql = PostgreSQLContainer<Nothing>("postgres:16-alpine")

    private lateinit var fixture: NodeTreePostgresFixture

    /** The registry table as it was before nodes carried an expiry. */
    private const val PREVIOUS_TABLE_DDL = """
      CREATE TABLE node_tree_entries (
          id                      BIGSERIAL PRIMARY KEY,
          parent_id               BIGINT NULL REFERENCES node_tree_entries(id) ON DELETE RESTRICT,
          type                    VARCHAR(20) NOT NULL CHECK (type IN ('CATEGORY', 'CONTINUUM_NODE')),
          name                    VARCHAR(500) NOT NULL,
          node_id                 VARCHAR(500) NULL,
          task_queue              VARCHAR(255) NULL,
          worker_id               VARCHAR(255) NULL,
          feature_id              VARCHAR(500) NULL,
          node_manifest           JSON NULL,
          documentation_markdown  TEXT NULL,
          extensions              JSONB NULL DEFAULT '{}',
          registered_at           TIMESTAMPTZ NULL,
          last_seen_at            TIMESTAMPTZ NULL,
          CONSTRAINT chk_node_tree_shape CHECK (
              (type = 'CATEGORY' AND node_id IS NULL AND node_manifest IS NULL)
              OR
              (type = 'CONTINUUM_NODE' AND node_id IS NOT NULL AND node_manifest IS NOT NULL)
          )
      )
    """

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
