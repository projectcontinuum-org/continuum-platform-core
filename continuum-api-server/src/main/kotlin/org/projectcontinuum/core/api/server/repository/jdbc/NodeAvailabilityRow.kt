package org.projectcontinuum.core.api.server.repository.jdbc

import org.springframework.data.relational.core.mapping.Column

/**
 * One registry row reduced to what an availability check needs: the node id and whether its registration is live.
 *
 * @property nodeId exact registered node model id.
 * @property live true when the row's `expires_at` is set and in the future by the database clock
 *   ([NodeTreeVisibility.LIVE_NODE]); false for an expired row or one without an expiry.
 */
data class NodeAvailabilityRow(
  @Column("node_id")
  val nodeId: String,
  @Column("live")
  val live: Boolean,
)
