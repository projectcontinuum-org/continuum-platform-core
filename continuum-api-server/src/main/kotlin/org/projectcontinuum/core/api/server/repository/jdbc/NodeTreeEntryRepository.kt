package org.projectcontinuum.core.api.server.repository.jdbc

import org.projectcontinuum.core.api.server.config.CacheConfig
import org.projectcontinuum.core.api.server.entity.NodeTreeEntryEntity
import org.springframework.cache.annotation.Cacheable
import org.springframework.data.jdbc.repository.query.Query
import org.springframework.data.repository.CrudRepository

/**
 * Reads of the node registry (written by `continuum-message-bridge`).
 *
 * Two kinds of read, with different rules about expired registrations:
 * - Listing and search ([findRootChildren], [findChildrenByParentId], [searchNodes]) serve the node palette and the MCP
 *   list and search tools. They return only nodes whose registration has not expired and the categories that hold
 *   one ([NodeTreeVisibility]).
 * - Exact-id lookups ([findByNodeId], [findByNodeIdIn]) ignore expiry on purpose. They serve task-queue resolution,
 *   workflow and schedule validation, metadata and documentation, which must keep working for a node whose worker is
 *   briefly away.
 */
interface NodeTreeEntryRepository : CrudRepository<NodeTreeEntryEntity, Long> {

  /**
   * The root level of the palette: categories that hold a live node and live nodes with no category, categories
   * first (`type = 'CONTINUUM_NODE'` sorts false before true), then by name. The row alias must be `n` because the
   * visibility fragment refers to it.
   */
  @Query(
    """
    SELECT n.* FROM node_tree_entries n
    WHERE n.parent_id IS NULL
      AND (${NodeTreeVisibility.LISTED_ENTRY})
    ORDER BY n.type = 'CONTINUUM_NODE', n.name
  """,
  )
  fun findRootChildren(): List<NodeTreeEntryEntity>

  /**
   * The direct children of one category with the same visibility rule and ordering as [findRootChildren]. A category
   * whose nodes have all expired has no listed children, so the result is empty (not an error).
   */
  @Query(
    """
    SELECT n.* FROM node_tree_entries n
    WHERE n.parent_id = :parentId
      AND (${NodeTreeVisibility.LISTED_ENTRY})
    ORDER BY n.type = 'CONTINUUM_NODE', n.name
  """,
  )
  fun findChildrenByParentId(parentId: Long): List<NodeTreeEntryEntity>

  /**
   * Resolves one segment of a category path (null parent = root level). Used to turn a path from the palette into a
   * category id; it ignores expiry so the path of a category with only expired nodes still resolves.
   */
  @Query(
    """
    SELECT id FROM node_tree_entries
    WHERE type = 'CATEGORY' AND name = :name
      AND ((:parentId IS NULL AND parent_id IS NULL) OR parent_id = :parentId)
  """,
  )
  fun findCategoryIdByParentAndName(parentId: Long?, name: String): Long?

  /**
   * Finds live nodes whose name, description, documentation or node id matches [pattern] (an `ILIKE` pattern such as
   * `%table%`). Expired and expiry-less nodes are not matched; the categories on the path of a match are loaded
   * separately by their parent ids, and every ancestor of a live node is live, so no empty category appears.
   */
  @Query(
    """
    SELECT * FROM node_tree_entries
    WHERE ${NodeTreeVisibility.LIVE_NODE}
      AND (name ILIKE :pattern
       OR node_manifest->>'description' ILIKE :pattern
       OR documentation_markdown ILIKE :pattern
       OR node_id ILIKE :pattern)
  """,
  )
  fun searchNodes(pattern: String): List<NodeTreeEntryEntity>

  /**
   * Cached in [CacheConfig.REGISTERED_NODES] (`spring.cache.caffeine.spec`, 30 s after write by default). A miss is
   * never cached (`unless`): a node whose worker registers after a lookup is found on the very next call, and made-up
   * ids cannot fill the cache. Rows are written by `continuum-message-bridge` (another process), so there is nothing
   * to evict on here: a re-registered node is seen once its entry expires. Backs `NodeExplorerService.getNodeMetadata`
   * and `getDocumentation`, i.e. workflow property validation, the node documentation endpoints and the MCP tools.
   */
  @Cacheable(CacheConfig.REGISTERED_NODES, unless = "#result == null")
  @Query(
    """
    SELECT * FROM node_tree_entries
    WHERE type = 'CONTINUUM_NODE' AND node_id = :nodeId
    LIMIT 1
  """,
  )
  fun findByNodeId(nodeId: String): NodeTreeEntryEntity?

  /**
   * Resolves several node ids at once (task-queue lookup, workflow and schedule validation). Expired and expiry-less
   * rows are returned like live ones, and an unknown id is simply absent from the result.
   */
  @Query(
    """
    SELECT * FROM node_tree_entries
    WHERE type = 'CONTINUUM_NODE' AND node_id IN (:nodeIds)
  """,
  )
  fun findByNodeIdIn(nodeIds: List<String>): List<NodeTreeEntryEntity>

  /**
   * Reads, for several node ids in one query, whether each registered node is live. It applies the same rule as the
   * palette ([NodeTreeVisibility.LIVE_NODE], database clock) but returns expired and expiry-less rows too, flagged
   * `live = false`, so the caller can tell "expired" from "never registered" (absent from the result).
   * Not cached: availability must reflect the current clock, not a 30 s old lookup.
   */
  @Query(
    """
    SELECT node_id AS node_id, (${NodeTreeVisibility.LIVE_NODE}) AS live
    FROM node_tree_entries
    WHERE type = 'CONTINUUM_NODE' AND node_id IN (:nodeIds)
  """,
  )
  fun findAvailabilityByNodeIdIn(nodeIds: List<String>): List<NodeAvailabilityRow>
}
