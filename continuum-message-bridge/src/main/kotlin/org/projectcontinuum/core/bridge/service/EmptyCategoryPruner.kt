package org.projectcontinuum.core.bridge.service

import org.projectcontinuum.core.bridge.repository.NodeTreeEntryRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

/**
 * Deletes empty categories left behind by a node that moved to another category path.
 *
 * When a node moves, its old placements are removed. The categories that contained only that node may now be empty,
 * and their parents in turn may become empty. This class walks the category tree upwards from the removed placements,
 * deleting each empty category and collecting its parent for the next round, so the palette tree does not keep dead
 * branches.
 */
@Component
class EmptyCategoryPruner(
  private val repository: NodeTreeEntryRepository,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(EmptyCategoryPruner::class.java)
  }

  /**
   * Deletes the given categories if they are empty, then does the same for their parents, upwards.
   *
   * @param seed the category ids of the placements that were just removed (the starting point of the upward walk).
   */
  fun prune(seed: Set<Long>) {
    var candidates = seed
    // Each round handles one level; the parents of the deleted categories become the next candidates.
    while (candidates.isNotEmpty()) {
      candidates = pruneOneLevel(categoryIds = candidates)
    }
  }

  /**
   * Deletes every empty category in [categoryIds], collecting the parents of the deleted ones for the next round.
   *
   * @return the parent ids of the categories that were deleted (the next level to check), or an empty set when nothing
   *   was deleted.
   */
  private fun pruneOneLevel(categoryIds: Set<Long>): Set<Long> {
    val next = mutableSetOf<Long>()
    for (categoryId in categoryIds) {
      if (repository.countChildren(categoryId = categoryId) == 0L) {
        // The category is empty: read its parent before deleting it, then queue the parent for the next round.
        val parentId = repository.findParentId(categoryId = categoryId)
        repository.deleteCategoryById(categoryId = categoryId)
        logger.debug("Pruned empty category id={}", categoryId)
        if (parentId != null) next.add(element = parentId)
      }
    }
    return next
  }
}
