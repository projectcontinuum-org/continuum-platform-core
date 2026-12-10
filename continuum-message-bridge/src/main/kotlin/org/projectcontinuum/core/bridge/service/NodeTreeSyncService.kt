package org.projectcontinuum.core.bridge.service

import org.projectcontinuum.core.bridge.model.NodeRegistration
import org.projectcontinuum.core.bridge.repository.NodeTreeEntryRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/**
 * Turns a registration into rows of the node registry tree: the node under each of its category paths, the categories
 * it needs, and the clean-up when a node moves to other categories. One call is one transaction, so readers never
 * see a half-written registration.
 */
@Service
class NodeTreeSyncService(
  private val repository: NodeTreeEntryRepository,
  private val emptyCategoryPruner: EmptyCategoryPruner = EmptyCategoryPruner(repository = repository),
) {

  /**
   * Stores one node registration: its placement under every category path, with the registration's expiry on each
   * placement.
   *
   * @param registration the node's fields and expiry, grouped as a single value. The expiry is always written, also
   *   as null, so the last registration of a node decides (a legacy registration clears an expiry that a newer worker
   *   set).
   * @param categories the category paths (e.g. `Analytics/Text`) the node should appear under. An empty list means a
   *   root-level node (parent id null).
   */
  @Transactional
  fun sync(
    registration: NodeRegistration,
    categories: List<String>,
  ) {
    // Remember where the node is listed today, to find placements that must go if its categories changed.
    val oldPlacements = repository.findPlacementsByNodeId(nodeId = registration.nodeId)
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
        name = registration.name,
        nodeId = registration.nodeId,
        taskQueue = registration.taskQueue,
        workerId = registration.workerId,
        featureId = registration.featureId,
        nodeManifest = registration.nodeManifest,
        documentationMarkdown = registration.documentationMarkdown,
        extensions = registration.extensions,
        registeredAt = registration.registeredAt,
        lastSeenAt = registration.lastSeenAt,
        expiresAt = registration.expiresAt,
      )
    }

    // Remove placements under categories the node no longer belongs to, then delete categories left empty. This is
    // the only place a node row is deleted; expiry itself never deletes anything.
    val staleParentIds = oldParentIds - desiredParentIds
    if (staleParentIds.isNotEmpty()) {
      val nonNullStale = staleParentIds.filterNotNull().toLongArray()
      val includeNullParent = staleParentIds.contains(null)
      repository.deleteStalePlacements(
        nodeId = registration.nodeId,
        nonNullStaleParentIds = nonNullStale,
        includeNullParent = includeNullParent,
      )
      emptyCategoryPruner.prune(seed = staleParentIds.filterNotNull().toSet())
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
}
