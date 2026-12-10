package org.projectcontinuum.core.orchestration.registration

import com.fasterxml.jackson.databind.ObjectMapper
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import java.time.Instant

/**
 * Builds the [FeatureRegistrationRequest] of a [BuiltinNodeDefinition]. Pure apart from JSON serialization, so the
 * payload can be checked field by field.
 *
 * The manifest is the node's `NodeData` serialized the way `continuum-worker-springboot-starter`'s
 * `FeatureRegistrationPublisher` serializes a worker node's metadata (a plain Jackson 2 mapper), so the message bridge
 * and the api-server read it exactly like any other registration.
 */
object BuiltinNodeRegistrationRequests {

  private val manifestMapper = ObjectMapper()

  /**
   * @param ttlSeconds how long the registry keeps listing the node after this message; every message of a built-in
   *   node carries it, so the node expires like any worker's node if the orchestration service stops.
   */
  fun build(
    definition: BuiltinNodeDefinition,
    workerId: String,
    registeredAt: Instant,
    ttlSeconds: Int,
  ): FeatureRegistrationRequest {
    // The manifest is the node's definition (ports, schemas, defaults) as JSON, the same form a worker announces.
    val nodeManifestJson = manifestMapper.writeValueAsString(definition.nodeData)
    // Fill in the message: built-in nodes share one feature id and the marker task queue (they run in the
    // orchestrator, not on a worker queue); ttlSeconds lets the registry expire the node like any other.
    return FeatureRegistrationRequest.newBuilder()
      .setNodeId(definition.nodeId)
      .setWorkerId(workerId)
      .setFeatureId(BuiltinNodes.FEATURE_ID)
      .setTaskQueue(BuiltinNodes.TASK_QUEUE)
      .setNodeManifest(nodeManifestJson)
      .setDocumentationMarkdown(definition.documentationMarkdown)
      .setRegisteredAtTimestampUtc(registeredAt)
      .setCategories(definition.categories)
      .setExtensions(emptyMap())
      .setTtlSeconds(ttlSeconds)
      .build()
  }
}
