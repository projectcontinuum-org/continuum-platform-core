package org.projectcontinuum.core.bridge.model

import java.time.Instant

/**
 * The fields of one node registration that the bridge writes to the node registry, grouped so they travel as a single
 * value through the service and handler layers instead of as a long parameter list.
 *
 * These fields come straight from the Avro `FeatureRegistrationRequest` (after the handler reads the manifest), and
 * every placement of the node under its category paths shares the same values. The expiry is always written, also as
 * null, so the latest registration of a node decides whether it is listed.
 */
data class NodeRegistration(
  /** The node's stable id, used as the conflict key across placements. */
  val nodeId: String,
  /** The display title read from the node manifest. */
  val name: String,
  /** The Temporal task queue the node's worker listens on. */
  val taskQueue: String,
  /** The worker instance that announced the node. */
  val workerId: String,
  /** The feature module the node belongs to. */
  val featureId: String,
  /** The node manifest as JSON text, stored unchanged for the api-server to read. */
  val nodeManifest: String,
  /** The node documentation in Markdown, stored for the api-server to serve. */
  val documentationMarkdown: String,
  /** The node extensions metadata as JSON text. */
  val extensions: String,
  /** When the worker first announced the node. */
  val registeredAt: Instant,
  /** The processing time of the current announcement (informational only; the expiry is what hides a node). */
  val lastSeenAt: Instant,
  /** When this registration stops being valid, or null if the worker reported no time to live. */
  val expiresAt: Instant?,
)
