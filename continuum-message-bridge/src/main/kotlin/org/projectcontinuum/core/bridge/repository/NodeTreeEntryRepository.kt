package org.projectcontinuum.core.bridge.repository

import org.projectcontinuum.core.bridge.entity.NodeTreeEntryEntity
import org.springframework.data.jdbc.repository.query.Modifying
import org.springframework.data.jdbc.repository.query.Query
import org.springframework.data.repository.CrudRepository
import java.time.Instant

/**
 * Writes the node registry tree (`node_tree_entries`): category rows and one node row per category placement.
 * The message bridge is the only writer; the api-server reads the same table.
 */
interface NodeTreeEntryRepository : CrudRepository<NodeTreeEntryEntity, Long> {

  /**
   * Looks a category up by name under a parent (null parent = root level).
   * Used before inserting so a repeated registration does not burn a sequence value on every announcement.
   *
   * @return the category's id, or null when it does not exist yet.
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
   * Creates a category unless another writer created it first.
   *
   * @return the new id, or null when the category already existed (the conflict does nothing and returns no row).
   */
  @Query(
    """
    INSERT INTO node_tree_entries (parent_id, type, name)
    VALUES (:parentId, 'CATEGORY', :name)
    ON CONFLICT (COALESCE(parent_id, -1), name) WHERE type = 'CATEGORY' DO NOTHING
    RETURNING id
  """,
  )
  fun insertCategoryIfAbsent(parentId: Long?, name: String): Long?

  /** All current placements (rows) of a node, used to find placements that are no longer wanted. */
  @Query(
    """
    SELECT id, parent_id, name, type FROM node_tree_entries
    WHERE type = 'CONTINUUM_NODE' AND node_id = :nodeId
  """,
  )
  fun findPlacementsByNodeId(nodeId: String): List<NodeTreeEntryEntity>

  /**
   * Inserts the node's placement under [parentId], or overwrites it when the node is already there.
   *
   * The expiry [expiresAt] is always written, also as null, so the latest registration decides whether the node is
   * listed (a legacy registration without a time to live clears an expiry that a newer worker set). Replicas of one
   * worker share the row (the conflict key is node id + parent), so the row's expiry is that of the latest message.
   */
  // The parameters are SQL bind parameters, each mapping to a :named placeholder in the @Query above. Grouping them
  // into a data class would require SpEL (#{} syntax) that the rest of the data layer does not use, so the
  // parameter count is accepted here rather than hidden behind indirection.
  @Suppress("LongParameterList")
  @Modifying
  @Query(
    """
    INSERT INTO node_tree_entries (
      parent_id, type, name, node_id, task_queue, worker_id, feature_id,
      node_manifest, documentation_markdown, extensions, registered_at, last_seen_at, expires_at
    )
    VALUES (
      :parentId, 'CONTINUUM_NODE', :name, :nodeId, :taskQueue, :workerId, :featureId,
      CAST(:nodeManifest AS JSON), :documentationMarkdown, CAST(:extensions AS JSONB), :registeredAt, :lastSeenAt,
      :expiresAt
    )
    ON CONFLICT (node_id, COALESCE(parent_id, -1)) WHERE type = 'CONTINUUM_NODE'
    DO UPDATE SET
      name = :name,
      task_queue = :taskQueue,
      worker_id = :workerId,
      feature_id = :featureId,
      node_manifest = CAST(:nodeManifest AS JSON),
      documentation_markdown = :documentationMarkdown,
      extensions = CAST(:extensions AS JSONB),
      last_seen_at = :lastSeenAt,
      expires_at = :expiresAt
  """,
  )
  fun upsertNodeEntry(
    parentId: Long?,
    name: String,
    nodeId: String,
    taskQueue: String,
    workerId: String,
    featureId: String,
    nodeManifest: String,
    documentationMarkdown: String,
    extensions: String,
    registeredAt: Instant,
    lastSeenAt: Instant,
    expiresAt: Instant?,
  )

  /**
   * Removes a node's placements under categories it no longer belongs to (it moved to another category path).
   *
   * @param nonNullStaleParentIds category ids that no longer list the node.
   * @param includeNullParent also remove the root-level placement.
   */
  @Modifying
  @Query(
    """
    DELETE FROM node_tree_entries
    WHERE type = 'CONTINUUM_NODE' AND node_id = :nodeId
      AND ((:includeNullParent = TRUE AND parent_id IS NULL) OR parent_id = ANY(:nonNullStaleParentIds))
  """,
  )
  fun deleteStalePlacements(nodeId: String, nonNullStaleParentIds: LongArray, includeNullParent: Boolean)

  /** How many rows (categories or nodes) sit directly under a category; zero means it is empty. */
  @Query(
    """
    SELECT COUNT(*) FROM node_tree_entries WHERE parent_id = :categoryId
  """,
  )
  fun countChildren(categoryId: Long): Long

  /** The parent of a row, or null for a root-level row. */
  @Query(
    """
    SELECT parent_id FROM node_tree_entries WHERE id = :categoryId
  """,
  )
  fun findParentId(categoryId: Long): Long?

  /** Removes an (empty) category row; node rows are never removed by this. */
  @Modifying
  @Query(
    """
    DELETE FROM node_tree_entries WHERE id = :categoryId AND type = 'CATEGORY'
  """,
  )
  fun deleteCategoryById(categoryId: Long)
}
