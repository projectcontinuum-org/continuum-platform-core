package org.projectcontinuum.core.orchestration.registration

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.registration.RegistrationTiming
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/** The built-in Loop is announced again every interval, so it does not expire while the orchestration service runs. */
class BuiltinNodeRegistrationHeartbeatTest {

  private class RecordingSender(private val failOnCall: (Int) -> Boolean = { false }) : RegistrationSender {
    val workerIds = mutableListOf<String>()
    val ttls = mutableListOf<Int>()
    val registeredAts = mutableListOf<Instant>()
    val nodeIds = mutableListOf<String>()

    override fun send(
      definition: BuiltinNodeDefinition,
      workerId: String,
      registeredAt: Instant,
      ttlSeconds: Int,
    ): RegistrationSendResult {
      val callNumber = workerIds.size + 1
      workerIds += workerId
      ttls += ttlSeconds
      registeredAts += registeredAt
      nodeIds += definition.nodeId
      return if (failOnCall(callNumber)) {
        RegistrationSendResult.Failed(exception = IllegalStateException("schema registry unreachable"))
      } else {
        RegistrationSendResult.Sent
      }
    }
  }

  private val start = Instant.parse("2026-11-25T10:00:00Z")
  private val timing = RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 0)
  private val scheduler = VirtualTimeScheduler()
  private val logAppender = ListAppender<ILoggingEvent>().apply { start() }
  private val logger = (LoggerFactory.getLogger("builtin-heartbeat-test-${System.nanoTime()}") as Logger).apply {
    level = Level.DEBUG
    addAppender(logAppender)
  }

  private fun heartbeat(sender: RegistrationSender) = BuiltinNodeRegistrationHeartbeat(
    sender = sender,
    timing = timing,
    scheduler = scheduler,
    clock = scheduler.clock(start = start),
    logger = logger,
  )

  private fun advanceSeconds(seconds: Long) {
    scheduler.advanceBy(duration = Duration.ofSeconds(seconds))
  }

  @Test
  fun `nothing is sent before the first interval because the start-up registration is the first announcement`() {
    // Given a heartbeat that has just been started; when 59 s pass (less than one interval); then nothing is sent
    // yet (the start-up registration, not the heartbeat, is the first announcement).
    val sender = RecordingSender()

    heartbeat(sender = sender).start(definitions = listOf(BuiltinNodes.loop), workerId = "orchestration-fixed")
    advanceSeconds(seconds = 59)

    assertEquals(0, sender.workerIds.size)
  }

  @Test
  fun `the Loop is sent once per interval over many intervals with one worker id and an advancing time`() {
    // Given a started heartbeat for the Loop; when ten minutes pass; then the Loop was sent ten times, always with
    // the same worker id and the 180 s time to live, and each announcement time is the time of its beat.
    val sender = RecordingSender()

    heartbeat(sender = sender).start(definitions = listOf(BuiltinNodes.loop), workerId = "orchestration-fixed")
    advanceSeconds(seconds = 60 * 10)

    assertEquals(10, sender.workerIds.size)
    assertEquals(setOf("orchestration-fixed"), sender.workerIds.toSet())
    assertEquals(setOf("org.projectcontinuum.core.builtin.Loop"), sender.nodeIds.toSet())
    assertEquals(setOf(180), sender.ttls.toSet(), "every message carries the time to live")
    assertEquals(
      (1..10).map { beat -> start.plusSeconds(60L * beat) },
      sender.registeredAts,
      "the announcement time is the time of each beat",
    )
  }

  @Test
  fun `every built-in definition is sent in each beat`() {
    // Given two built-in definitions; when two beats run; then each beat sends both (four sends, two per node).
    val sender = RecordingSender()
    val other = BuiltinNodes.loop.copy(nodeId = "org.projectcontinuum.core.builtin.Other")

    heartbeat(sender = sender).start(definitions = listOf(BuiltinNodes.loop, other), workerId = "orchestration-fixed")
    advanceSeconds(seconds = 60 * 2)

    assertEquals(4, sender.nodeIds.size)
    assertEquals(2, sender.nodeIds.count { it == other.nodeId })
  }

  @Test
  fun `a failed beat is logged as a warning and the next interval sends again`() {
    // Given a sender whose second send fails; when three intervals pass; then one warning names the Loop and the
    // third beat still sends.
    val sender = RecordingSender(failOnCall = { callNumber -> callNumber == 2 })

    heartbeat(sender = sender).start(definitions = listOf(BuiltinNodes.loop), workerId = "orchestration-fixed")
    advanceSeconds(seconds = 60 * 3)

    assertEquals(3, sender.workerIds.size, "the beat after the failed one still sends")
    val warnings = logAppender.list.filter { event -> event.level == Level.WARN }
    assertEquals(1, warnings.size)
    assertTrue(warnings.single().formattedMessage.contains(other = "org.projectcontinuum.core.builtin.Loop"), warnings.single().formattedMessage)
  }

  @Test
  fun `a sender that throws does not stop the following beats`() {
    // Given a sender that throws on its first call (against its contract); when three intervals pass; then the
    // failure is logged once as an error and the later beats still run.
    var calls = 0
    val throwingOnce = RegistrationSender { _, _, _, _ ->
      calls++
      if (calls == 1) throw IllegalStateException("unexpected")
      RegistrationSendResult.Sent
    }

    heartbeat(sender = throwingOnce).start(definitions = listOf(BuiltinNodes.loop), workerId = "orchestration-fixed")
    advanceSeconds(seconds = 60 * 3)

    assertEquals(3, calls)
    assertEquals(1, logAppender.list.count { event -> event.level == Level.ERROR })
  }

  @Test
  fun `stopping prevents further beats`() {
    // Given a heartbeat that has sent twice; when it is stopped and ten more minutes pass; then no further send happens.
    val sender = RecordingSender()
    val heartbeat = heartbeat(sender = sender)
    heartbeat.start(definitions = listOf(BuiltinNodes.loop), workerId = "orchestration-fixed")
    advanceSeconds(seconds = 60 * 2)

    heartbeat.stop()
    advanceSeconds(seconds = 60 * 10)

    assertEquals(2, sender.workerIds.size)
  }

  @Test
  fun `starting twice does not double the beats`() {
    // Given a heartbeat that is started twice; when three intervals pass; then there are three sends, not six.
    val sender = RecordingSender()
    val heartbeat = heartbeat(sender = sender)

    heartbeat.start(definitions = listOf(BuiltinNodes.loop), workerId = "orchestration-fixed")
    heartbeat.start(definitions = listOf(BuiltinNodes.loop), workerId = "orchestration-fixed")
    advanceSeconds(seconds = 60 * 3)

    assertEquals(3, sender.workerIds.size)
  }
}
