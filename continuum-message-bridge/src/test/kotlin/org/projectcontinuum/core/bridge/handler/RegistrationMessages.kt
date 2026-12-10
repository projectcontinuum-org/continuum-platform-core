package org.projectcontinuum.core.bridge.handler

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.Message
import org.springframework.messaging.support.MessageBuilder
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant

/** Builds registration messages the way the Kafka consumer hands them to the handler. */
object RegistrationMessages {

  private val manifestMapper = jacksonObjectMapper()

  /** Builds a registration of the sample node with the given time to live, announcement time and category paths. */
  fun request(
    nodeId: String = "org.example.node.SampleNodeModel",
    ttlSeconds: Int?,
    registeredAt: Instant = Instant.parse("2026-06-01T11:59:00Z"),
    categories: List<String> = listOf("Analytics"),
  ): FeatureRegistrationRequest {
    val manifest = manifestMapper.writeValueAsString(
      ContinuumWorkflowModel.NodeData(description = "A sample node", title = "Sample", nodeModel = nodeId),
    )
    return FeatureRegistrationRequest.newBuilder()
      .setNodeId(nodeId)
      .setWorkerId("worker-1")
      .setFeatureId("org.example")
      .setTaskQueue("QUEUE")
      .setNodeManifest(manifest)
      .setDocumentationMarkdown("# Sample")
      .setRegisteredAtTimestampUtc(registeredAt)
      .setCategories(categories)
      .setExtensions(emptyMap())
      .setTtlSeconds(ttlSeconds)
      .build()
  }

  /** The message with the broker's record timestamp as header; null leaves the header out. */
  fun message(request: FeatureRegistrationRequest, recordTimestamp: Instant?): Message<FeatureRegistrationRequest> {
    val builder = MessageBuilder.withPayload(request)
    if (recordTimestamp != null) {
      builder.setHeader(KafkaHeaders.RECEIVED_TIMESTAMP, recordTimestamp.toEpochMilli())
    }
    return builder.build()
  }
}
