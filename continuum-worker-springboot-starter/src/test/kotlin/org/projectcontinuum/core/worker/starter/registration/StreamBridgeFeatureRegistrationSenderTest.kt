package org.projectcontinuum.core.worker.starter.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.commons.event.Channels
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.Message
import java.time.Instant

class StreamBridgeFeatureRegistrationSenderTest {

  private val streamBridge: StreamBridge = mock()
  private val sender = StreamBridgeFeatureRegistrationSender(streamBridge = streamBridge)

  private val request: FeatureRegistrationRequest = FeatureRegistrationRequest.newBuilder()
    .setNodeId("org.example.node.SampleNodeModel")
    .setWorkerId("worker-1")
    .setFeatureId("org.example")
    .setTaskQueue("QUEUE")
    .setNodeManifest("{}")
    .setDocumentationMarkdown("docs")
    .setRegisteredAtTimestampUtc(Instant.parse("2026-01-02T03:04:05Z"))
    .setCategories(emptyList())
    .setExtensions(emptyMap())
    .setTtlSeconds(180)
    .build()

  @Test
  fun `sends the request on the registration binding keyed by node id`() {
    // Given a stream bridge that accepts the message; when the request is sent; then the result is "sent" and the
    // message on the registration channel carries the request as payload and the node id as Kafka key.
    whenever(methodCall = streamBridge.send(eq(value = Channels.CONTINUUM_FEATURE_REGISTRATION_OUTPUT), any<Message<*>>())).thenReturn(true)

    val result = sender.send(request = request)

    assertEquals(FeatureRegistrationSendResult.Sent, result)
    val messageCaptor = argumentCaptor<Message<*>>()
    verify(mock = streamBridge).send(eq(value = Channels.CONTINUUM_FEATURE_REGISTRATION_OUTPUT), messageCaptor.capture())
    assertEquals(request, messageCaptor.firstValue.payload)
    assertEquals("org.example.node.SampleNodeModel", messageCaptor.firstValue.headers[KafkaHeaders.KEY])
  }

  @Test
  fun `a message the binder refuses is reported as not accepted`() {
    // Given a stream bridge that returns false; when the request is sent; then the result is "not accepted".
    whenever(methodCall = streamBridge.send(any<String>(), any<Message<*>>())).thenReturn(false)

    assertEquals(FeatureRegistrationSendResult.NotAccepted, sender.send(request = request))
  }

  @Test
  fun `an exception from the binder is reported as failed and not thrown`() {
    // Given a stream bridge that throws; when the request is sent; then no exception escapes and the result is
    // "failed" with the original message.
    whenever(methodCall = streamBridge.send(any<String>(), any<Message<*>>())).thenThrow(IllegalStateException("broker down"))

    val result = sender.send(request = request)

    assertTrue(result is FeatureRegistrationSendResult.Failed)
    assertEquals("broker down", (result as FeatureRegistrationSendResult.Failed).exception.message)
  }
}
