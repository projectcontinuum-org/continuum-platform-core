package org.projectcontinuum.core.worker.starter.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Answers
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.commons.node.ContinuumNodeModel
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import org.projectcontinuum.core.worker.starter.registration.fixture.node.DocumentedSampleNodeModel
import org.projectcontinuum.core.worker.starter.registration.fixture.node.UndocumentedSampleNodeModel
import org.projectcontinuum.core.worker.starter.registration.fixture.plain.PlainPackageNodeModel
import org.springframework.beans.factory.ObjectProvider
import java.time.Duration
import java.time.Instant
import java.util.stream.Stream

@Suppress("LargeClass") // many test cases covering the registration heartbeat lifecycle
class FeatureRegistrationPublisherTest {

  private val start = Instant.parse("2026-01-02T03:00:00Z")
  private val scheduler = VirtualTimeScheduler()
  private val sent = mutableListOf<FeatureRegistrationRequest>()
  private var sendBehaviour: (FeatureRegistrationRequest) -> FeatureRegistrationSendResult = {
    FeatureRegistrationSendResult.Sent
  }
  private var providerReads = 0

  private val sender = FeatureRegistrationSender { request ->
    val result = sendBehaviour(request)
    if (result == FeatureRegistrationSendResult.Sent) {
      sent.add(element = request)
    }
    result
  }

  private fun providerOf(vararg nodes: ContinuumNodeModel): ObjectProvider<ContinuumNodeModel> {
    val provider = mock<ObjectProvider<ContinuumNodeModel>>(defaultAnswer = Answers.CALLS_REAL_METHODS)
    doAnswer {
      providerReads++
      Stream.of(*nodes)
    }.whenever(mock = provider).stream()
    return provider
  }

  private fun publisher(
    nodes: ObjectProvider<ContinuumNodeModel> = providerOf(
      DocumentedSampleNodeModel(),
      UndocumentedSampleNodeModel(),
      PlainPackageNodeModel(),
    ),
    intervalSeconds: Int = 60,
    ttlSeconds: Int = 180,
    jitterPercent: Int = 0,
  ) = FeatureRegistrationPublisher(
    snapshots = NodeRegistrationSnapshots(nodeModels = nodes),
    sender = sender,
    timingProperties = RegistrationTimingProperties(
      intervalSeconds = intervalSeconds,
      ttlSeconds = ttlSeconds,
      jitterPercent = jitterPercent,
    ),
    scheduler = scheduler,
    taskQueue = "TEST_QUEUE",
    clock = scheduler.clock(start = start),
  )

  private fun advanceSeconds(seconds: Long) {
    scheduler.advanceBy(duration = Duration.ofSeconds(seconds))
  }

  @Test
  fun `the first round sends every node at once with the default time to live`() {
    // Given a worker with three nodes and the default timing; when the application becomes ready; then all three
    // nodes are announced immediately, each with a 180 s time to live and the worker's task queue.
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)

    assertEquals(3, sent.size)
    assertTrue(sent.all { it.getTtlSeconds() == 180 }, "every message carries the default TTL of 180")
    assertTrue(sent.all { it.getTaskQueue() == "TEST_QUEUE" })
    assertEquals(
      setOf(
        DocumentedSampleNodeModel::class.java.name,
        UndocumentedSampleNodeModel::class.java.name,
        PlainPackageNodeModel::class.java.name,
      ),
      sent.map { it.getNodeId() }.toSet(),
    )
  }

  @Test
  fun `a custom time to live is sent`() {
    // Given a configured interval of 30 s and time to live of 90 s; when the first round runs; then every message
    // carries 90 s.
    val publisher = publisher(intervalSeconds = 30, ttlSeconds = 90)

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)

    assertTrue(sent.all { it.getTtlSeconds() == 90 })
  }

  @Test
  fun `every further interval sends all nodes again`() {
    // Given a ready worker; when five minutes pass; then six rounds have run (the first plus one per minute) and
    // each node was announced once per round.
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 60 * 5)

    assertEquals(3 * 6, sent.size)
    sent.groupBy { it.getNodeId() }.forEach { (nodeId, requests) ->
      assertEquals(6, requests.size, "node $nodeId is announced once per round")
    }
  }

  @Test
  fun `rounds are one interval apart and the announcement time advances`() {
    // Given a ready worker; when two minutes pass; then the announcement times of the rounds are the start time and
    // one and two intervals later.
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 60 * 2)

    val times = sent.map { it.getRegisteredAtTimestampUtc() }.distinct().sorted()
    assertEquals(listOf(start, start.plusSeconds(60), start.plusSeconds(120)), times)
  }

  @Test
  fun `the worker id is the same in every message of the process lifetime`() {
    // Given a ready worker; when ten minutes of announcements pass; then every message carries the same
    // "worker-..." id.
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 60 * 10)

    val workerIds = sent.map { it.getWorkerId() }.toSet()
    assertEquals(1, workerIds.size, "worker ids: $workerIds")
    assertTrue(workerIds.single().startsWith(prefix = "worker-"))
  }

  @Test
  fun `two processes use different worker ids`() {
    // Given two publishers (two process lifetimes); when each announces once; then their worker ids differ.
    val first = publisher()
    first.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)
    val firstWorkerId = sent.map { it.getWorkerId() }.toSet().single()
    sent.clear()

    val second = publisher()
    second.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)
    val secondWorkerId = sent.map { it.getWorkerId() }.toSet().single()

    assertTrue(firstWorkerId != secondWorkerId)
  }

  @Test
  fun `the node models are read once, not every round`() {
    // Given a node provider that counts how often it is read; when ten minutes of rounds pass; then it was read
    // exactly once (the prototype node beans are not rebuilt every round).
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 60 * 10)

    assertEquals(1, providerReads)
  }

  @Test
  fun `a failing node does not stop the other nodes of the round`() {
    // Given a sender that reports a failure for one node; when the first round runs; then the other two nodes are
    // still sent.
    val failingNodeId = UndocumentedSampleNodeModel::class.java.name
    sendBehaviour = { request ->
      if (request.getNodeId() == failingNodeId) {
        FeatureRegistrationSendResult.Failed(exception = IllegalStateException("broker down"))
      } else {
        FeatureRegistrationSendResult.Sent
      }
    }
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)

    assertEquals(2, sent.size)
    assertTrue(sent.none { it.getNodeId() == failingNodeId })
  }

  @Test
  fun `a sender that throws for one node does not stop the other nodes of the round`() {
    // Given a (misbehaving) sender that throws for one node instead of returning a result; when the first round
    // runs; then the other two nodes are still sent.
    val throwingNodeId = DocumentedSampleNodeModel::class.java.name
    sendBehaviour = { request ->
      if (request.getNodeId() == throwingNodeId) {
        error("sender bug")
      }
      FeatureRegistrationSendResult.Sent
    }
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)

    assertEquals(2, sent.size)
  }

  @Test
  fun `a node the binder does not accept is sent again in the next round`() {
    // Given a binder that refuses every message in the first round; when the next round runs after the binder
    // recovers; then all three nodes are sent.
    var refuse = true
    sendBehaviour = { if (refuse) FeatureRegistrationSendResult.NotAccepted else FeatureRegistrationSendResult.Sent }
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)
    assertEquals(0, sent.size)

    refuse = false
    advanceSeconds(seconds = 60)
    assertEquals(3, sent.size)
  }

  @Test
  fun `a failing round does not stop the next round`() {
    // Given a sender that throws for every node in the first round; when the next round runs after it recovers;
    // then all three nodes are sent (the heartbeat survived the failed round).
    var failRound = true
    sendBehaviour = { request ->
      if (failRound) {
        error("kafka unavailable for ${request.getNodeId()}")
      }
      FeatureRegistrationSendResult.Sent
    }
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)
    assertEquals(0, sent.size)

    failRound = false
    advanceSeconds(seconds = 60)
    assertEquals(3, sent.size)
  }

  @Test
  fun `stopping prevents further rounds`() {
    // Given a worker that has announced twice; when it is stopped (shutdown) and ten more minutes pass;
    // then nothing more is sent.
    val publisher = publisher()
    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 60)
    val sentBeforeStop = sent.size

    publisher.stopFeatureRegistrations()
    advanceSeconds(seconds = 60 * 10)

    assertEquals(sentBeforeStop, sent.size)
  }

  @Test
  fun `starting twice does not double the announcements`() {
    // Given a publisher that receives the ready event twice; when the first round runs; then each node is announced
    // once, not twice.
    val publisher = publisher()

    publisher.publishFeatureRegistrations()
    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 0)

    assertEquals(3, sent.size)
  }

  @Test
  fun `nothing is sent before the application is ready`() {
    // Given a publisher that never received the ready event; when five minutes pass; then nothing is sent.
    publisher()

    advanceSeconds(seconds = 60 * 5)

    assertEquals(0, sent.size)
  }

  @Test
  fun `jittered waits are never longer than the interval`() {
    // Given 50 percent jitter; when ten minutes of rounds run; then the gap between rounds always stays between half
    // the interval and the full interval.
    val publisher = publisher(jitterPercent = 50)

    publisher.publishFeatureRegistrations()
    advanceSeconds(seconds = 60 * 10)

    val rounds = sent.map { it.getRegisteredAtTimestampUtc() }.distinct().sorted()
    val gaps = rounds.zipWithNext { earlier, later -> Duration.between(earlier, later) }
    assertTrue(gaps.isNotEmpty())
    assertTrue(gaps.all { it <= Duration.ofSeconds(60) && it >= Duration.ofSeconds(30) }, "gaps: $gaps")
  }
}
