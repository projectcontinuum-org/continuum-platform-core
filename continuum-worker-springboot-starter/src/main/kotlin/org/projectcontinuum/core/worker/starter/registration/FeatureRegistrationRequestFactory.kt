package org.projectcontinuum.core.worker.starter.registration

import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import java.time.Instant

/**
 * Builds the announcement of one node. Pure: the same inputs always give the same message, so the message content can
 * be checked field by field.
 */
object FeatureRegistrationRequestFactory {

  /**
   * @param snapshot the node being announced.
   * @param workerId identifies this worker process; the same value in every announcement of one process lifetime.
   * @param taskQueue the Temporal task queue this worker's activities run on.
   * @param ttlSeconds how long the registry keeps listing the node after this message.
   * @param now the time of this announcement.
   */
  fun create(
    snapshot: NodeRegistrationSnapshot,
    workerId: String,
    taskQueue: String,
    ttlSeconds: Int,
    now: Instant
  ): FeatureRegistrationRequest =
    // Copy the node's data and this announcement's identity/timing into the Avro message. The ttlSeconds field is
    // what lets the registry expire the node when announcements stop; extensions are reserved and always empty.
    FeatureRegistrationRequest.newBuilder()
      .setNodeId(snapshot.nodeId)
      .setWorkerId(workerId)
      .setFeatureId(snapshot.featureId)
      .setTaskQueue(taskQueue)
      .setNodeManifest(snapshot.nodeManifestJson)
      .setDocumentationMarkdown(snapshot.documentationMarkdown)
      .setRegisteredAtTimestampUtc(now)
      .setCategories(snapshot.categories)
      .setExtensions(emptyMap())
      .setTtlSeconds(ttlSeconds)
      .build()
}
