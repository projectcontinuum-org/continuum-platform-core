package org.projectcontinuum.core.bridge.handler

import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.projectcontinuum.core.commons.model.WorkflowUpdateEvent
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.Message
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.util.function.Consumer

/**
 * This handler listens to WorkflowUpdateEvent messages and forwards them to an MQTT topic.
 * The MQTT topic is structured as "continuum/workflow/execution/{workflowId}/update".
 * The message payload is serialized as JSON and sent with QoS level 1 and retained flag set to true.
 */
@Component
class WorkflowExecutionSnapshotToMqttSyncHandler(
  private val mqttClient: MqttClient,
  private val objectMapper: ObjectMapper,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(WorkflowExecutionSnapshotToMqttSyncHandler::class.java)
    private const val MQTT_TOPIC_PREFIX = "continuum/workflow/execution"
  }

  /**
   * Builds the consumer bean Spring Cloud Stream binds to the workflow snapshot topic. The bean name (the [Bean]
   * annotation value) is what Spring Cloud Stream's function definition references; the method name is kept different
   * from the class name to avoid confusion.
   */
  @Bean("continuum-core-event-WorkflowExecutionSnapshot-input")
  // A consumer boundary catch-all: any failure in one message must not stop the consumer. Catching the broad
  // Exception base is intentional here — this is the last line of defence before the Kafka consumer loop.
  @Suppress("TooGenericExceptionCaught")
  fun handleSnapshotToMqtt(): Consumer<Message<WorkflowUpdateEvent>> = Consumer { message ->
    try {
      handle(message)
    } catch (e: Exception) {
      // A consumer boundary catch-all: any failure in one message must not stop the consumer.
      logger.error("Error occurred in WorkflowExecutionSnapshot consumer.", e)
    }
  }

  fun handle(message: Message<WorkflowUpdateEvent>) {
    val messagePayloads = objectMapper
      .writeValueAsString(message.payload)
      .toByteArray(Charsets.UTF_8)
    logger.debug("Forwarding to MQTT: ${String(messagePayloads)}")
    val workflowId = message.headers[KafkaHeaders.RECEIVED_KEY] as String
    val mqttMessage = MqttMessage().apply {
      payload = messagePayloads
      qos = 1
      isRetained = true
    }
    mqttClient.publish(
      "$MQTT_TOPIC_PREFIX/$workflowId/update",
      mqttMessage,
    )
  }
}
