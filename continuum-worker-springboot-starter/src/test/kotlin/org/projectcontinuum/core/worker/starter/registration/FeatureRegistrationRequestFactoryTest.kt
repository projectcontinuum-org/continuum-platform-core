package org.projectcontinuum.core.worker.starter.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant

class FeatureRegistrationRequestFactoryTest {

  private val snapshot = NodeRegistrationSnapshot(
    nodeId = "org.example.feature.node.SampleNodeModel",
    featureId = "org.example.feature",
    nodeManifestJson = "{\"title\":\"Sample\"}",
    documentationMarkdown = "# Sample",
    categories = listOf("Analytics", "Text"),
    title = "Sample",
  )
  private val now = Instant.parse("2026-01-02T03:04:05Z")

  private fun create(ttlSeconds: Int) = FeatureRegistrationRequestFactory.create(
    snapshot = snapshot,
    workerId = "worker-1",
    taskQueue = "QUEUE",
    ttlSeconds = ttlSeconds,
    now = now,
  )

  @Test
  fun `carries the time to live of the timing`() {
    // Given the factory; when messages are created with a 180 s and a 90 s time to live; then each carries its value.
    assertEquals(180, create(ttlSeconds = 180).getTtlSeconds())
    assertEquals(90, create(ttlSeconds = 90).getTtlSeconds())
  }

  @Test
  fun `copies every field from the snapshot and the call`() {
    // Given a node snapshot, a worker id, a task queue and a time; when a message is created; then every field of the
    // message equals the corresponding input and the extensions are empty.
    val request = create(ttlSeconds = 180)

    assertEquals("org.example.feature.node.SampleNodeModel", request.getNodeId())
    assertEquals("worker-1", request.getWorkerId())
    assertEquals("org.example.feature", request.getFeatureId())
    assertEquals("QUEUE", request.getTaskQueue())
    assertEquals("{\"title\":\"Sample\"}", request.getNodeManifest())
    assertEquals("# Sample", request.getDocumentationMarkdown())
    assertEquals(now, request.getRegisteredAtTimestampUtc())
    assertEquals(listOf("Analytics", "Text"), request.getCategories())
    assertEquals(emptyMap<String, String>(), request.getExtensions())
  }
}
