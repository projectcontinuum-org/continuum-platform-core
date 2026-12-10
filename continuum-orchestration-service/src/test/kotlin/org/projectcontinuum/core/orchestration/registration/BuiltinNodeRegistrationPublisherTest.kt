package org.projectcontinuum.core.orchestration.registration

import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.commons.constant.TaskQueues
import org.projectcontinuum.core.commons.event.Channels
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.LoopNode
import org.projectcontinuum.core.commons.node.builtin.LoopNodeDescriptor
import org.projectcontinuum.core.commons.registration.RegistrationTiming
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.Message
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The orchestration service registers the built-in Loop in the node registry at start-up, and a failed send never stops it. */
@Suppress("LargeClass")
class BuiltinNodeRegistrationPublisherTest {

  /** Reads the manifest the way the message bridge does (Jackson 3 into the commons model). */
  private val bridgeMapper = jacksonObjectMapper()

  private val timing = RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 0)

  /**
   * The start-up retries run on [scheduler]; the periodic renewal runs on [heartbeatScheduler], which a test only
   * advances when it is about the renewal, so retry tests count only start-up sends.
   */
  private fun publisherOn(
    streamBridge: StreamBridge,
    scheduler: VirtualTimeScheduler = VirtualTimeScheduler(),
    heartbeatScheduler: VirtualTimeScheduler = VirtualTimeScheduler(),
  ): BuiltinNodeRegistrationPublisher {
    val sender = BuiltinNodeRegistrationSender(streamBridge = streamBridge)
    return BuiltinNodeRegistrationPublisher(
      sender = sender,
      scheduler = scheduler,
      retryPolicy = RegistrationRetryPolicy(),
      ttlSeconds = timing.ttlSeconds,
      heartbeat = BuiltinNodeRegistrationHeartbeat(
        sender = sender,
        timing = timing,
        scheduler = heartbeatScheduler,
        clock = heartbeatScheduler.clock(start = Instant.parse("2026-11-25T10:00:00Z")),
      ),
      shutdownAction = { scheduler.shutDown() },
    )
  }

  private fun capturedMessages(streamBridge: StreamBridge, expectedSends: Int): List<Message<*>> {
    val captor = argumentCaptor<Any>()
    verify(mock = streamBridge, mode = times(numInvocations = expectedSends)).send(
      eq(value = Channels.CONTINUUM_FEATURE_REGISTRATION_OUTPUT),
      captor.capture(),
    )
    return captor.allValues.map { value -> value as Message<*> }
  }

  @Test
  fun `the ready event sends exactly one Loop registration with the contract fields`() {
    // Given a stream bridge that accepts messages; when the ready event runs; then exactly one registration for the
    // Loop is sent, with the built-in feature id, task queue, category and a time to live of 180 s.
    val streamBridge = mock<StreamBridge>()
    whenever(methodCall = streamBridge.send(any<String>(), any<Any>())).thenReturn(true)
    val scheduler = VirtualTimeScheduler()
    val publisher = publisherOn(streamBridge = streamBridge, scheduler = scheduler)

    publisher.publishBuiltinNodeRegistrations()
    scheduler.runAll()

    val message = capturedMessages(streamBridge = streamBridge, expectedSends = 1).single()
    val request = message.payload as FeatureRegistrationRequest
    assertEquals(LoopNode.NODE_MODEL, request.getNodeId())
    assertEquals(LoopNode.NODE_MODEL, message.headers[KafkaHeaders.KEY])
    assertEquals("org.projectcontinuum.core.builtin", request.getFeatureId())
    assertEquals(TaskQueues.BUILTIN_NO_ACTIVITY, request.getTaskQueue())
    assertEquals("\$builtin", request.getTaskQueue())
    assertTrue(
      actual = request.getWorkerId().startsWith(prefix = "orchestration-"),
      message = "workerId was ${request.getWorkerId()}",
    )
    assertEquals(listOf("Flow Control"), request.getCategories())
    assertEquals(emptyMap(), request.getExtensions())
    assertEquals(LoopNodeDescriptor.documentationMarkdown, request.getDocumentationMarkdown())
    assertEquals(expected = 180, actual = request.getTtlSeconds())
  }

  @Test
  fun `the start-up retries and the periodic renewal use one worker id and the same time to live`() {
    // Given a ready publisher whose start-up send succeeds; when three renewal intervals pass; then one start-up
    // send plus three renewals were sent, all with the same worker id and a 180 s time to live.
    val streamBridge = mock<StreamBridge>()
    whenever(methodCall = streamBridge.send(any<String>(), any<Any>())).thenReturn(true)
    val scheduler = VirtualTimeScheduler()
    val heartbeatScheduler = VirtualTimeScheduler()
    val publisher = publisherOn(streamBridge = streamBridge, scheduler = scheduler, heartbeatScheduler = heartbeatScheduler)

    publisher.publishBuiltinNodeRegistrations()
    scheduler.runAll()
    heartbeatScheduler.advanceBy(duration = java.time.Duration.ofSeconds(60 * 3))

    val requests = capturedMessages(streamBridge = streamBridge, expectedSends = 1 + 3)
      .map { message -> message.payload as FeatureRegistrationRequest }
    assertEquals(expected = 1, actual = requests.map { request -> request.getWorkerId() }.toSet().size)
    assertEquals(expected = setOf(180), actual = requests.map { request -> request.getTtlSeconds() }.toSet())
  }

  @Test
  fun `shutdown stops the periodic renewal as well as the retries`() {
    // Given a ready publisher that has renewed once; when it is shut down and ten more minutes pass; then no further
    // renewal is sent (two sends in total: start-up and the one renewal).
    val streamBridge = mock<StreamBridge>()
    whenever(methodCall = streamBridge.send(any<String>(), any<Any>())).thenReturn(true)
    val scheduler = VirtualTimeScheduler()
    val heartbeatScheduler = VirtualTimeScheduler()
    val publisher = publisherOn(streamBridge = streamBridge, scheduler = scheduler, heartbeatScheduler = heartbeatScheduler)

    publisher.publishBuiltinNodeRegistrations()
    scheduler.runAll()
    heartbeatScheduler.advanceBy(duration = java.time.Duration.ofSeconds(60))
    publisher.stopRegistrations()
    heartbeatScheduler.advanceBy(duration = java.time.Duration.ofSeconds(60 * 10))

    verify(mock = streamBridge, mode = times(numInvocations = 2)).send(any<String>(), any<Any>())
  }

  @Test
  fun `the manifest is the Loop descriptor and reads back as NodeData with both schemas`() {
    val request = BuiltinNodeRegistrationRequests.build(
      definition = BuiltinNodes.loop,
      workerId = "orchestration-test",
      registeredAt = Instant.parse("2026-11-25T10:00:00Z"),
      ttlSeconds = 180,
    )

    val manifest = bridgeMapper.readValue(request.getNodeManifest(), ContinuumWorkflowModel.NodeData::class.java)

    assertEquals(LoopNodeDescriptor.nodeData.copy(), manifest)
    assertEquals(LoopNodeDescriptor.propertiesSchema, manifest.propertiesSchema)
    assertEquals(LoopNodeDescriptor.propertiesUISchema, manifest.propertiesUISchema)
    assertEquals(LoopNodeDescriptor.defaultProperties, manifest.properties)
    assertNull(manifest.inputs)
    assertNull(manifest.outputs)
    assertEquals(Instant.parse("2026-11-25T10:00:00Z"), request.getRegisteredAtTimestampUtc())
  }

  @Test
  fun `one worker id is shared by every registration of one start`() {
    val streamBridge = mock<StreamBridge>()
    whenever(methodCall = streamBridge.send(any<String>(), any<Any>())).thenReturn(true)
    val scheduler = VirtualTimeScheduler()
    val publisher = publisherOn(streamBridge = streamBridge, scheduler = scheduler)
    val definitions = listOf(BuiltinNodes.loop, BuiltinNodes.loop.copy(nodeId = "org.projectcontinuum.core.builtin.Other"))

    publisher.publish(definitions = definitions, workerId = "orchestration-fixed", registeredAt = Instant.EPOCH)
    scheduler.runAll()

    val requests = capturedMessages(streamBridge = streamBridge, expectedSends = 2)
      .map { message -> message.payload as FeatureRegistrationRequest }
    assertEquals(listOf("orchestration-fixed", "orchestration-fixed"), requests.map { request -> request.getWorkerId() })
  }

  @Test
  fun `a throwing stream bridge is retried and the next node is still sent`() {
    val streamBridge = mock<StreamBridge>()
    whenever(methodCall = streamBridge.send(any<String>(), any<Any>()))
      .thenThrow(IllegalStateException("schema registry unreachable"))
      .thenReturn(true)
    val scheduler = VirtualTimeScheduler()
    val publisher = publisherOn(streamBridge = streamBridge, scheduler = scheduler)
    val definitions = listOf(BuiltinNodes.loop, BuiltinNodes.loop.copy(nodeId = "org.projectcontinuum.core.builtin.Other"))

    publisher.publish(definitions = definitions, workerId = "orchestration-fixed", registeredAt = Instant.EPOCH)
    scheduler.runAll()

    val requests = capturedMessages(streamBridge = streamBridge, expectedSends = 3)
      .map { message -> message.payload as FeatureRegistrationRequest }
    assertEquals(
      setOf(LoopNode.NODE_MODEL, "org.projectcontinuum.core.builtin.Other"),
      requests.map { request -> request.getNodeId() }.toSet(),
    )
    assertEquals(2, requests.count { request -> request.getNodeId() == LoopNode.NODE_MODEL }, "the failed Loop send is retried")
  }

  @Test
  fun `the ready event returns at once even when every send fails, and shutdown stops the retries`() {
    val streamBridge = mock<StreamBridge>()
    whenever(methodCall = streamBridge.send(any<String>(), any<Any>())).thenThrow(IllegalStateException("broker down"))
    val scheduler = VirtualTimeScheduler()
    val publisher = publisherOn(streamBridge = streamBridge, scheduler = scheduler)

    publisher.publishBuiltinNodeRegistrations()

    verify(mock = streamBridge, mode = times(numInvocations = 0)).send(any<String>(), any<Any>())
    assertEquals(1, scheduler.pendingCount, "the first attempt runs on the background scheduler")
    scheduler.advanceBy(duration = java.time.Duration.ofSeconds(1))
    publisher.stopRegistrations()
    scheduler.runAll()
    verify(mock = streamBridge, mode = times(numInvocations = 1)).send(any<String>(), any<Any>())
  }

  @Test
  fun `a send the binder refuses does not throw and is retried`() {
    val streamBridge = mock<StreamBridge>()
    whenever(methodCall = streamBridge.send(any<String>(), any<Any>())).thenReturn(false)
    val scheduler = VirtualTimeScheduler()
    val publisher = publisherOn(streamBridge = streamBridge, scheduler = scheduler)

    publisher.publishBuiltinNodeRegistrations()
    scheduler.runAll()

    capturedMessages(streamBridge = streamBridge, expectedSends = 5)
  }

  @Test
  fun `the production publisher sends on its own background thread`() {
    val streamBridge = mock<StreamBridge>()
    val sentOnThread = java.util.concurrent.CompletableFuture<String>()
    whenever(methodCall = streamBridge.send(any<String>(), any<Any>())).thenAnswer {
      sentOnThread.complete(Thread.currentThread().name)
      true
    }
    val publisher = BuiltinNodeRegistrationPublisher(
      streamBridge = streamBridge,
      properties = BuiltinRegistrationProperties(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 10),
    )

    publisher.publishBuiltinNodeRegistrations()

    assertEquals("builtin-node-registration", sentOnThread.get(5, java.util.concurrent.TimeUnit.SECONDS))
    publisher.stopRegistrations()
  }
}
