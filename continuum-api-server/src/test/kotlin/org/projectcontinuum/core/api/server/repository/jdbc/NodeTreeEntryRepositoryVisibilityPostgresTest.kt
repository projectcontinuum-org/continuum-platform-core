package org.projectcontinuum.core.api.server.repository.jdbc

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.api.server.entity.NodeTreeEntryType
import org.projectcontinuum.core.api.server.model.NodeAvailabilityStatus
import org.projectcontinuum.core.api.server.service.NodeAvailabilityService
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.time.Instant
import java.time.temporal.ChronoUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs the node explorer queries against a real PostgreSQL server. Only nodes whose registration has not expired are
 * listed, with the categories that hold one; looking a node up by its exact id ignores expiry.
 */
@Testcontainers(disabledWithoutDocker = true)
@Suppress("LargeClass")
class NodeTreeEntryRepositoryVisibilityPostgresTest {

  private val future: Instant = Instant.now().plus(1, ChronoUnit.HOURS)
  private val past: Instant = Instant.now().minus(1, ChronoUnit.HOURS)

  @BeforeEach
  fun setUp() {
    fixture.resetTable()
  }

  // --- availability --------------------------------------------------------------------------------------------

  @Test
  fun `availability flags live, expired and expiry-less rows and omits unknown ids in one query`() {
    // Given a live node, an expired node and a node without expiry (the last two under a category)
    val category = fixture.insertCategory(name = "Analytics")
    fixture.insertNode(nodeId = "node.live", parentId = category, expiresAt = future)
    fixture.insertNode(nodeId = "node.expired", parentId = category, expiresAt = past)
    fixture.insertNode(nodeId = "node.legacy", parentId = null, expiresAt = null)

    // When availability is read for those ids plus an unregistered one
    val rows = fixture.repository.findAvailabilityByNodeIdIn(
      nodeIds = listOf("node.live", "node.expired", "node.legacy", "node.unknown"),
    ).associate { it.nodeId to it.live }

    // Then only the live row is live, and the unknown id has no row
    assertEquals(expected = mapOf("node.live" to true, "node.expired" to false, "node.legacy" to false), actual = rows)
  }

  @Test
  fun `an id registered in two places is live when any of its rows is live, whichever was written first`() {
    // Given ids registered in two places each (the registry is unique per node id and parent, so one id can have
    // several rows): one whose live row was written first, one whose expired row was written first, and one whose
    // rows have both expired
    val category = fixture.insertCategory(name = "Analytics")
    fixture.insertNode(nodeId = "node.liveFirst", parentId = category, expiresAt = future)
    fixture.insertNode(nodeId = "node.liveFirst", parentId = null, expiresAt = past)
    fixture.insertNode(nodeId = "node.expiredFirst", parentId = category, expiresAt = past)
    fixture.insertNode(nodeId = "node.expiredFirst", parentId = null, expiresAt = future)
    fixture.insertNode(nodeId = "node.bothExpired", parentId = category, expiresAt = past)
    fixture.insertNode(nodeId = "node.bothExpired", parentId = null, expiresAt = null)
    val nodeIds = listOf("node.liveFirst", "node.expiredFirst", "node.bothExpired")

    // When availability is read through the real query and the service rule on top of it
    val rowsById = fixture.repository.findAvailabilityByNodeIdIn(nodeIds = nodeIds)
      .groupBy(keySelector = { it.nodeId }, valueTransform = { it.live })
    val statusById = NodeAvailabilityService(repository = fixture.repository)
      .getAvailability(nodeIds = nodeIds)
      .nodes
      .associate { it.nodeId to it.status }

    // Then the query returns both rows of every id, one live and one expired where the id has a live registration
    assertEquals(expected = listOf(true, false), actual = rowsById.getValue(key = "node.liveFirst").sortedDescending())
    assertEquals(expected = listOf(true, false), actual = rowsById.getValue(key = "node.expiredFirst").sortedDescending())
    assertEquals(expected = listOf(false, false), actual = rowsById.getValue(key = "node.bothExpired"))

    // And a live row wins over an expired one, while an id with no live row is EXPIRED
    assertEquals(
      expected = mapOf(
        "node.liveFirst" to NodeAvailabilityStatus.LIVE,
        "node.expiredFirst" to NodeAvailabilityStatus.LIVE,
        "node.bothExpired" to NodeAvailabilityStatus.EXPIRED,
      ),
      actual = statusById,
    )
  }

  // --- listing -------------------------------------------------------------------------------------------------

  @Test
  fun `a live node under a root category is listed`() {
    // Given a category holding one live node; when the root and the category are listed; then the category appears at
    // the root and the node under it.
    val category = fixture.insertCategory(name = "Analytics")
    fixture.insertNode(nodeId = "node.live", parentId = category, expiresAt = future)

    assertEquals(expected = listOf("Analytics"), actual = rootNames())
    assertEquals(expected = listOf("node.live"), actual = childNodeIds(parentId = category))
  }

  @Test
  fun `an expired node is not listed`() {
    // Given a category with one live and one expired node; when the category is listed; then only the live node shows.
    val category = fixture.insertCategory(name = "Analytics")
    fixture.insertNode(nodeId = "node.live", parentId = category, expiresAt = future)
    fixture.insertNode(nodeId = "node.expired", parentId = category, expiresAt = past)

    assertEquals(expected = listOf("node.live"), actual = childNodeIds(parentId = category))
  }

  @Test
  fun `a node that never reported an expiry is not listed`() {
    // Given a node with no expiry (a worker on an older SDK); when its category is listed; then it is not shown.
    val category = fixture.insertCategory(name = "Analytics")
    fixture.insertNode(nodeId = "node.legacy", parentId = category, expiresAt = null)

    assertEquals(expected = emptyList(), actual = childNodeIds(parentId = category))
  }

  @Test
  fun `a live node with no category is listed at the root and an expired one is not`() {
    // Given three root-level nodes: live, expired and without expiry; when the root is listed; then only the live
    // node is returned.
    fixture.insertNode(nodeId = "root.live", parentId = null, expiresAt = future)
    fixture.insertNode(nodeId = "root.expired", parentId = null, expiresAt = past)
    fixture.insertNode(nodeId = "root.legacy", parentId = null, expiresAt = null)

    assertEquals(expected = listOf("root.live"), actual = rootNodeIds())
  }

  @Test
  fun `a root category with only expired nodes is not listed`() {
    // Given a root category whose only node has expired; when the root is listed; then the category is absent too
    // (no empty folders in the palette).
    val category = fixture.insertCategory(name = "Gone")
    fixture.insertNode(nodeId = "node.expired", parentId = category, expiresAt = past)

    assertEquals(expected = emptyList(), actual = rootNames())
  }

  @Test
  fun `a root category with only nodes without expiry is not listed`() {
    // Given a root category whose only node has no expiry; when the root is listed; then the category is absent.
    val category = fixture.insertCategory(name = "Legacy")
    fixture.insertNode(nodeId = "node.legacy", parentId = category, expiresAt = null)

    assertEquals(expected = emptyList(), actual = rootNames())
  }

  @Test
  fun `a category with no nodes at all is not listed`() {
    // Given a category without any node; when the root is listed; then it is absent.
    fixture.insertCategory(name = "Empty")

    assertEquals(expected = emptyList(), actual = rootNames())
  }

  @Test
  fun `a nested category with only expired nodes is not listed one level down`() {
    // Given a parent with two sub-categories, one holding an expired node and one a live node; when the parent is
    // listed; then only the sub-category with the live node appears.
    val parent = fixture.insertCategory(name = "Parent")
    val deadChild = fixture.insertCategory(name = "Dead", parentId = parent)
    val liveChild = fixture.insertCategory(name = "Alive", parentId = parent)
    fixture.insertNode(nodeId = "node.dead", parentId = deadChild, expiresAt = past)
    fixture.insertNode(nodeId = "node.alive", parentId = liveChild, expiresAt = future)

    assertEquals(expected = listOf("Alive"), actual = childNames(parentId = parent))
  }

  @Test
  fun `a deeply nested category is listed at every level when only its deepest node is live`() {
    // Given a path A/B/C with a live node at the bottom and an expired sibling at A; when each level is listed;
    // then every level shows the next one down, because a live node exists below it at any depth.
    val a = fixture.insertCategory(name = "A")
    val b = fixture.insertCategory(name = "B", parentId = a)
    val c = fixture.insertCategory(name = "C", parentId = b)
    fixture.insertNode(nodeId = "node.deep", parentId = c, expiresAt = future)
    fixture.insertNode(nodeId = "node.expired.sibling", parentId = a, expiresAt = past)

    assertEquals(expected = listOf("A"), actual = rootNames())
    assertEquals(expected = listOf("B"), actual = childNames(parentId = a))
    assertEquals(expected = listOf("C"), actual = childNames(parentId = b))
    assertEquals(expected = listOf("node.deep"), actual = childNodeIds(parentId = c))
  }

  @Test
  fun `a category with one expired and one live node is listed with only the live one`() {
    // Given a category holding an expired and a live node; when the root and the category are listed; then the
    // category is shown with the live node only.
    val category = fixture.insertCategory(name = "Mixed")
    fixture.insertNode(nodeId = "node.expired", parentId = category, expiresAt = past)
    fixture.insertNode(nodeId = "node.live", parentId = category, expiresAt = future)

    assertEquals(expected = listOf("Mixed"), actual = rootNames())
    assertEquals(expected = listOf("node.live"), actual = childNodeIds(parentId = category))
  }

  @Test
  fun `a refreshed node makes its whole path listed again`() {
    // Given a node under A/B that has expired, so nothing is listed; when its expiry is moved into the future (the
    // worker announced it again); then A, B and the node are all listed again.
    val a = fixture.insertCategory(name = "A")
    val b = fixture.insertCategory(name = "B", parentId = a)
    val node = fixture.insertNode(nodeId = "node.back", parentId = b, expiresAt = past)
    assertEquals(expected = emptyList(), actual = rootNames())

    fixture.setExpiry(entryId = node, expiresAt = future)

    assertEquals(expected = listOf("A"), actual = rootNames())
    assertEquals(expected = listOf("B"), actual = childNames(parentId = a))
    assertEquals(expected = listOf("node.back"), actual = childNodeIds(parentId = b))
  }

  @Test
  fun `a node that expires moves out of the listing without any row being deleted`() {
    // Given a live node in a category; when its expiry passes; then the category disappears from the listing but
    // both rows (category and node) are still in the table.
    val category = fixture.insertCategory(name = "A")
    val node = fixture.insertNode(nodeId = "node.fading", parentId = category, expiresAt = future)
    assertEquals(expected = listOf("A"), actual = rootNames())

    fixture.setExpiry(entryId = node, expiresAt = past)

    assertEquals(expected = emptyList(), actual = rootNames())
    assertEquals(expected = 2, actual = rowCount())
  }

  @Test
  fun `the listing keeps categories first and sorts by name`() {
    // Given two categories and a root-level node, created in a mixed order; when the root is listed; then
    // categories come first (alphabetically) and the node after them.
    val category = fixture.insertCategory(name = "Zeta")
    fixture.insertNode(nodeId = "node.in.zeta", parentId = category, expiresAt = future)
    val alpha = fixture.insertCategory(name = "Alpha")
    fixture.insertNode(nodeId = "node.in.alpha", parentId = alpha, expiresAt = future)
    fixture.insertNode(nodeId = "root.node", parentId = null, expiresAt = future, name = "Bravo")

    assertEquals(expected = listOf("Alpha", "Zeta", "Bravo"), actual = rootNames())
  }

  // --- search --------------------------------------------------------------------------------------------------

  @Test
  fun `search finds a live node and ignores expired and expiry-less nodes with the same name`() {
    // Given three nodes with matching names: live, expired and without expiry; when searching for the common word;
    // then only the live node is found.
    val category = fixture.insertCategory(name = "Chem")
    fixture.insertNode(nodeId = "chem.live", parentId = category, expiresAt = future, name = "Fingerprint live")
    fixture.insertNode(nodeId = "chem.expired", parentId = category, expiresAt = past, name = "Fingerprint expired")
    fixture.insertNode(nodeId = "chem.legacy", parentId = category, expiresAt = null, name = "Fingerprint legacy")

    val found = fixture.repository.searchNodes(pattern = "%Fingerprint%")

    assertEquals(expected = listOf("chem.live"), actual = found.map { it.nodeId })
  }

  @Test
  fun `search matches the node id and the documentation of a live node only`() {
    // Given a live and an expired node whose ids both contain "Special"; when searching for "Special"; then only the
    // live node is found (the search also looks at the node id).
    fixture.insertNode(nodeId = "org.example.Special", parentId = null, expiresAt = future)
    fixture.insertNode(nodeId = "org.example.Special.Old", parentId = null, expiresAt = past)

    val found = fixture.repository.searchNodes(pattern = "%Special%")

    assertEquals(expected = listOf("org.example.Special"), actual = found.map { it.nodeId })
  }

  // --- exact-id reads ------------------------------------------------------------------------------------------

  @Test
  fun `exact id lookups still return expired and expiry-less nodes`() {
    // Given an expired, an expiry-less and a live node; when they are looked up by exact id (one and many);
    // then all three are returned and an unknown id is simply absent: lookups by id ignore expiry.
    fixture.insertNode(nodeId = "node.expired", parentId = null, expiresAt = past)
    fixture.insertNode(nodeId = "node.legacy", parentId = null, expiresAt = null)
    fixture.insertNode(nodeId = "node.live", parentId = null, expiresAt = future)

    val expired = fixture.repository.findByNodeId(nodeId = "node.expired")
    val legacy = fixture.repository.findByNodeId(nodeId = "node.legacy")
    val many = fixture.repository.findByNodeIdIn(nodeIds = listOf("node.expired", "node.legacy", "node.live", "none"))

    assertNotNull(actual = expired)
    assertNotNull(actual = legacy)
    assertEquals(expected = "queue-1", actual = expired.taskQueue)
    assertEquals(expected = NodeTreeEntryType.CONTINUUM_NODE, actual = legacy.type)
    assertEquals(
      expected = setOf("node.expired", "node.legacy", "node.live"),
      actual = many.map { it.nodeId }.toSet(),
    )
    assertNull(actual = fixture.repository.findByNodeId(nodeId = "none"))
  }

  @Test
  fun `the expiry is read into the entity`() {
    // Given a node with a known expiry; when it is read by id; then the entity's expiresAt equals it.
    fixture.insertNode(nodeId = "node.live", parentId = null, expiresAt = future.truncatedTo(ChronoUnit.SECONDS))

    val entity = fixture.repository.findByNodeId(nodeId = "node.live")

    assertEquals(expected = future.truncatedTo(ChronoUnit.SECONDS), actual = entity?.expiresAt)
  }

  @Test
  fun `a category path can still be resolved when it is hidden`() {
    // Given a category whose only node expired (so it is hidden from listings); when its path is resolved to an id;
    // then it still resolves and its children list is simply empty.
    val category = fixture.insertCategory(name = "Hidden")
    fixture.insertNode(nodeId = "node.expired", parentId = category, expiresAt = past)

    val resolved = fixture.repository.findCategoryIdByParentAndName(parentId = null, name = "Hidden")

    assertEquals(expected = category, actual = resolved)
    assertEquals(expected = emptyList(), actual = childNodeIds(parentId = category))
  }

  // --- schema --------------------------------------------------------------------------------------------------

  @Test
  fun `the schema adds the expiry column to a table created before it existed and keeps its rows`() {
    // Given a table without the expires_at column that already holds a node; when the api-server's schema script
    // runs (twice, as a restart would); then the column exists, the row is kept, and the old node is not listed.
    fixture.jdbc.jdbcOperations.execute("DROP TABLE IF EXISTS node_tree_entries CASCADE")
    fixture.jdbc.jdbcOperations.execute(NodeTreePostgresFixture.PREVIOUS_BRIDGE_TABLE_DDL)
    fixture.jdbc.jdbcOperations.execute(
      """
        INSERT INTO node_tree_entries (type, name, node_id, node_manifest)
        VALUES ('CONTINUUM_NODE', 'Old', 'old.node', '{"title":"Old"}')
      """.trimIndent(),
    )
    assertFalse(actual = columnExists(), message = "precondition: the previous table has no expires_at")

    fixture.runApiServerSchema()
    fixture.runApiServerSchema()

    assertTrue(actual = columnExists(), message = "the schema script must add expires_at")
    assertEquals(expected = 1, actual = rowCount())
    assertEquals(expected = emptyList(), actual = rootNodeIds())
    assertNotNull(actual = fixture.repository.findByNodeId(nodeId = "old.node"))
  }

  @Test
  fun `the schema does nothing when the registry table does not exist yet`() {
    // Given no registry table (the bridge has not created it yet); when the api-server's schema script runs;
    // then it does not fail and does not create the table.
    fixture.jdbc.jdbcOperations.execute("DROP TABLE IF EXISTS node_tree_entries CASCADE")

    fixture.runApiServerSchema()

    assertFalse(actual = tableExists())
  }

  // --- helpers -------------------------------------------------------------------------------------------------

  private fun rootNames(): List<String> = fixture.repository.findRootChildren().map { it.name }

  private fun rootNodeIds(): List<String> = fixture.repository.findRootChildren()
    .filter { it.type == NodeTreeEntryType.CONTINUUM_NODE }
    .mapNotNull { it.nodeId }

  private fun childNames(parentId: Long): List<String> = fixture.repository.findChildrenByParentId(parentId = parentId).map { it.name }

  private fun childNodeIds(parentId: Long): List<String> = fixture.repository.findChildrenByParentId(parentId = parentId)
    .filter { it.type == NodeTreeEntryType.CONTINUUM_NODE }
    .mapNotNull { it.nodeId }

  private fun rowCount(): Int = fixture.jdbc.queryForObject(
    "SELECT COUNT(*) FROM node_tree_entries",
    emptyMap<String, Any>(),
    Int::class.javaObjectType,
  ) ?: 0

  private fun columnExists(): Boolean = fixture.jdbc.queryForObject(
    """
      SELECT COUNT(*) > 0 FROM information_schema.columns
      WHERE table_name = 'node_tree_entries' AND column_name = 'expires_at'
    """.trimIndent(),
    emptyMap<String, Any>(),
    Boolean::class.javaObjectType,
  ) ?: false

  private fun tableExists(): Boolean = fixture.jdbc.queryForObject(
    "SELECT to_regclass('node_tree_entries') IS NOT NULL",
    emptyMap<String, Any>(),
    Boolean::class.javaObjectType,
  ) ?: false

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
