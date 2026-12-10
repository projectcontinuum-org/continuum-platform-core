package org.projectcontinuum.core.bridge.service

import org.projectcontinuum.core.bridge.repository.NodeTreeEntryRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Turns a registration into rows of the node registry tree: the node under each of its category paths, the categories
 * it needs, and the clean-up when a node moves to other categories. One call is one transaction, so readers never
 * see a half-written registration.
 */
@Service
class NodeTreeSyncService(
  private val repository: NodeTreeEntryRepository,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(NodeTreeSyncService::class.java)
  }

  /**
   * Stores one node registration: its placement under every category path, with [expiresAt] on each placement.
   *
   * @param expiresAt when this registration stops being valid, or null if the worker reported no time to live.
   *   Always written, also as null, so the last registration of a node decides (a legacy registration clears an
   *   expiry that a newer worker set).
   */
  @Transactional
  fun sync(
    nodeId: String,
    name: String,
    taskQueue: String,
    workerId: String,
    featureId: String,
    nodeManifest: String,
    documentationMarkdown: String,
    categories: List<String>,
    extensions: String,
    registeredAt: Instant,
    lastSeenAt: Instant,
    expiresAt: Instant?,
  ) {
    // Remember where the node is listed today, to find placements that must go if its categories changed.
    val oldPlacements = repository.findPlacementsByNodeId(nodeId = nodeId)
    val oldParentIds = oldPlacements.map { it.parentId }.toSet()

    // Resolve every category path of the message to a category id (creating missing categories). No category
    // path means a root-level node (parent id null).
    val distinctPaths = categories.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val desiredParentIds: Set<Long?> = if (distinctPaths.isEmpty()) {
      setOf(null)
    } else {
      distinctPaths.map { resolveOrCreateCategoryChain(path = it) }.toSet()
    }

    // Upsert the node under every wanted category, each with the same expiry.
    for (parentId in desiredParentIds) {
      repository.upsertNodeEntry(
        parentId = parentId,
        name = name,
        nodeId = nodeId,
        taskQueue = taskQueue,
        workerId = workerId,
        featureId = featureId,
        nodeManifest = nodeManifest,
        documentationMarkdown = documentationMarkdown,
        extensions = extensions,
        registeredAt = registeredAt,
        lastSeenAt = lastSeenAt,
        expiresAt = expiresAt,
      )
    }

    // Remove placements under categories the node no longer belongs to, then delete categories left empty. This is
    // the only place a node row is deleted; expiry itself never deletes anything.
    val staleParentIds = oldParentIds - desiredParentIds
    if (staleParentIds.isNotEmpty()) {
      val nonNullStale = staleParentIds.filterNotNull().toLongArray()
      val includeNullParent = staleParentIds.contains(null)
      repository.deleteStalePlacements(
        nodeId = nodeId,
        nonNullStaleParentIds = nonNullStale,
        includeNullParent = includeNullParent,
      )
      pruneEmptyAncestors(seed = staleParentIds.filterNotNull().toSet())
    }
  }

  /**
   * Walks a category path such as `Analytics/Text` from the root, creating each missing segment.
   *
   * @return the id of the last category of the path.
   */
  private fun resolveOrCreateCategoryChain(path: String): Long {
    var parentId: Long? = null
    for (segment in path.split("/").map { it.trim() }.filter { it.isNotEmpty() }) {
      // Look the category up first: registrations repeat every interval and an insert that finds the row already
      // there still consumes a sequence value, so inserting blindly would burn ids on every announcement.
      // Order: existing row -> insert -> look up again (another writer may have inserted it between our two steps).
      parentId = repository.findCategoryIdByParentAndName(parentId = parentId, name = segment)
        ?: repository.insertCategoryIfAbsent(parentId = parentId, name = segment)
        ?: repository.findCategoryIdByParentAndName(parentId = parentId, name = segment)
        ?: error(message = "Failed to resolve or create category '$segment' under parent $parentId")
    }
    return parentId ?: error(message = "Category path '$path' resolved to no segments")
  }

  /**
   * Deletes the given categories if they are empty, then does the same for their parents, upwards, so a category
   * left behind by a node that moved does not stay in the palette tree.
   */
  private fun pruneEmptyAncestors(seed: Set<Long>) {
    var candidates = seed
    // Each round handles one level; the parents of the deleted categories become the next candidates.
    while (candidates.isNotEmpty()) {
      val next = mutableSetOf<Long>()
      for (categoryId in candidates) {
        if (repository.countChildren(categoryId = categoryId) == 0L) {
          val parentId = repository.findParentId(categoryId = categoryId)
          repository.deleteCategoryById(categoryId = categoryId)
          logger.debug("Pruned empty category id={}", categoryId)
          if (parentId != null) next.add(element = parentId)
        }
      }
      candidates = next
    }
  }
}
