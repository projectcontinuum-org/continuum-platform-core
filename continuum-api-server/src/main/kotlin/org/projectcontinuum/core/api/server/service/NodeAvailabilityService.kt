package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.api.server.exception.InvalidRequestException
import org.projectcontinuum.core.api.server.model.NodeAvailabilityItem
import org.projectcontinuum.core.api.server.model.NodeAvailabilityResponse
import org.projectcontinuum.core.api.server.model.NodeAvailabilityStatus
import org.projectcontinuum.core.api.server.repository.jdbc.NodeTreeEntryRepository
import org.springframework.stereotype.Service

/**
 * Tells, for a batch of node ids, whether each node is currently registered and alive.
 *
 * It exists so an editor can warn about workflow nodes whose worker has stopped, without one request per node. The
 * liveness rule is the palette's (see `NodeTreeVisibility.LIVE_NODE`), evaluated by the database in a single query for
 * all ids. Read-only and not user-scoped, like the rest of the node registry.
 */
@Service
class NodeAvailabilityService(
  private val repository: NodeTreeEntryRepository,
) {

  companion object {
    /** Most ids one request may carry; bounds the size of the `IN` list. */
    const val MAX_NODE_IDS = 500

    /** Longest accepted node id; matches the width of the registry's `node_id` column. */
    const val MAX_NODE_ID_LENGTH = 500
  }

  /**
   * Resolves the availability of [nodeIds].
   *
   * @param nodeIds requested node ids; duplicates are answered once.
   * @return one entry per distinct id, in the order the ids first appear.
   * @throws InvalidRequestException when the list is too long or an id is blank or too long.
   */
  fun getAvailability(nodeIds: List<String>): NodeAvailabilityResponse {
    // Validate the request before touching the database.
    validate(nodeIds = nodeIds)

    // Drop duplicates but keep the first-seen order so the answer is predictable.
    val distinctIds = nodeIds.distinct()
    if (distinctIds.isEmpty()) return NodeAvailabilityResponse(nodes = emptyList())

    // One query for every id; the database decides liveness with its own clock.
    val rows = repository.findAvailabilityByNodeIdIn(nodeIds = distinctIds)

    // An id may in principle have several registry rows: it is live if any of them is.
    val liveById = rows.groupBy(keySelector = { it.nodeId }, valueTransform = { it.live })
      .mapValues { (_, flags) -> flags.any { it } }

    // An id with no row is UNKNOWN; a row that is not live is EXPIRED.
    val items = distinctIds.map { nodeId ->
      val status = when (liveById[nodeId]) {
        null -> NodeAvailabilityStatus.UNKNOWN
        true -> NodeAvailabilityStatus.LIVE
        false -> NodeAvailabilityStatus.EXPIRED
      }
      NodeAvailabilityItem(nodeId = nodeId, status = status)
    }
    return NodeAvailabilityResponse(nodes = items)
  }

  /** Rejects an oversized list and ids that cannot name a node, reporting the index of the first bad id. */
  private fun validate(nodeIds: List<String>) {
    if (nodeIds.size > MAX_NODE_IDS) {
      throw InvalidRequestException(message = "At most $MAX_NODE_IDS node ids may be requested at once, got ${nodeIds.size}")
    }
    val badId = nodeIds.withIndex().firstOrNull { (index, nodeId) ->
      nodeId.isBlank() || nodeId.length > MAX_NODE_ID_LENGTH
    }
    if (badId != null) {
      val (index, nodeId) = badId
      val reason = when {
        nodeId.isBlank() -> "must not be blank"
        else -> "is longer than $MAX_NODE_ID_LENGTH characters"
      }
      throw InvalidRequestException(message = "Node id at index $index $reason")
    }
  }
}
