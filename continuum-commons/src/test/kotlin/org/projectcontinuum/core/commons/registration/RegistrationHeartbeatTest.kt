package org.projectcontinuum.core.commons.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Duration

class RegistrationHeartbeatTest {

  private val timing = RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 0)
  private val scheduler = VirtualTimeScheduler()
  private val beatTimes = mutableListOf<Duration>()
  private val failures = mutableListOf<Throwable>()

  private fun advanceSeconds(seconds: Long) {
    scheduler.advanceBy(duration = Duration.ofSeconds(seconds))
  }

  private fun startHeartbeat(
    heartbeat: RegistrationHeartbeat,
    initialDelaySeconds: Long = 0,
  ) {
    heartbeat.start(initialDelay = Duration.ofSeconds(initialDelaySeconds))
  }

  private fun heartbeat(
    beat: () -> Unit = { beatTimes.add(element = scheduler.now) },
    randomFraction: () -> Double = { 0.0 },
  ): RegistrationHeartbeat = RegistrationHeartbeat(
    name = "test",
    timing = timing,
    scheduler = scheduler,
    beat = beat,
    randomFraction = randomFraction,
    onBeatFailure = { failure -> failures.add(element = failure) },
  )

  @Test
  fun `the first beat runs after the initial delay and then one beat per interval`() {
    // Given a heartbeat started with a 5 s initial delay and a 60 s interval; when virtual time advances;
    // then nothing runs before 5 s, the first beat is at 5 s and later beats follow every 60 s.
    val heartbeat = heartbeat()

    startHeartbeat(heartbeat = heartbeat, initialDelaySeconds = 5)
    advanceSeconds(seconds = 4)
    assertEquals(0, beatTimes.size)

    advanceSeconds(seconds = 1)
    assertEquals(listOf(Duration.ofSeconds(5)), beatTimes)

    advanceSeconds(seconds = 60 * 5)
    assertEquals(
      listOf(5L, 65L, 125L, 185L, 245L, 305L).map { Duration.ofSeconds(it) },
      beatTimes,
    )
  }

  @Test
  fun `beats keep coming over many intervals`() {
    // Given a started heartbeat with no jitter; when ten minutes of virtual time pass; then 11 beats have run
    // (one at the start plus one per minute).
    val heartbeat = heartbeat()

    startHeartbeat(heartbeat = heartbeat)
    advanceSeconds(seconds = 60 * 10)

    assertEquals(11, beatTimes.size)
  }

  @Test
  fun `the wait after a beat is shortened by the random fraction`() {
    // Given 10 percent jitter and a random source that always returns the largest shortening; when time advances;
    // then beats come at 0 s, 54 s and 108 s (each wait is 6 s shorter than the interval).
    val jittered = RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 10)
    val heartbeat = RegistrationHeartbeat(
      name = "test",
      timing = jittered,
      scheduler = scheduler,
      beat = { beatTimes.add(element = scheduler.now) },
      randomFraction = { 1.0 },
    )

    startHeartbeat(heartbeat = heartbeat)
    advanceSeconds(seconds = 108)

    assertEquals(listOf(Duration.ZERO, Duration.ofSeconds(54), Duration.ofSeconds(108)), beatTimes)
  }

  @Test
  fun `a failing beat is reported and the next beat still runs`() {
    // Given a beat that throws on its second call; when four more minutes pass; then the failure is reported once
    // to the failure handler and the loop carried on (five calls in total).
    var calls = 0
    val failure = IllegalStateException("kafka is down")
    val heartbeat = heartbeat(beat = {
      calls++
      if (calls == 2) throw failure
    })

    startHeartbeat(heartbeat = heartbeat)
    advanceSeconds(seconds = 60 * 4)

    assertEquals(5, calls)
    assertEquals(listOf<Throwable>(failure), failures)
  }

  @Test
  fun `an error thrown by a beat does not end the loop`() {
    // Given a beat that throws an Error (not an Exception) on its first call; when two minutes pass; then the Error
    // is reported and the loop still ran three times.
    var calls = 0
    val heartbeat = heartbeat(beat = {
      calls++
      if (calls == 1) throw NoClassDefFoundError("optional")
    })

    startHeartbeat(heartbeat = heartbeat)
    advanceSeconds(seconds = 120)

    assertEquals(3, calls)
    assertEquals(1, failures.size)
  }

  @Test
  fun `a failing failure handler does not end the loop either`() {
    // Given a beat that always throws and a failure handler that also throws; when two minutes pass; then the loop
    // still keeps beating (the handler's failure is swallowed).
    var calls = 0
    val heartbeat = RegistrationHeartbeat(
      name = "test",
      timing = timing,
      scheduler = scheduler,
      beat = {
        calls++
        // This is a simulated failure, not a precondition check, so check()/error() do not apply.
        @Suppress("UseCheckOrError")
        throw IllegalStateException("always")
      },
      onBeatFailure = { throw IllegalStateException("handler") },
    )

    startHeartbeat(heartbeat = heartbeat)
    advanceSeconds(seconds = 120)

    assertEquals(3, calls)
  }

  @Test
  fun `stop before the first beat prevents every beat`() {
    // Given a heartbeat started with a 10 s delay and stopped before it fires; when five minutes pass;
    // then no beat ever runs.
    val heartbeat = heartbeat()

    startHeartbeat(heartbeat = heartbeat, initialDelaySeconds = 10)
    heartbeat.stop()
    advanceSeconds(seconds = 60 * 5)

    assertEquals(0, beatTimes.size)
  }

  @Test
  fun `stop between beats prevents the following beats`() {
    // Given a heartbeat that has beaten twice; when it is stopped and five more minutes pass; then no further beat
    // runs.
    val heartbeat = heartbeat()

    startHeartbeat(heartbeat = heartbeat)
    advanceSeconds(seconds = 60)
    assertEquals(2, beatTimes.size)

    heartbeat.stop()
    advanceSeconds(seconds = 60 * 5)

    assertEquals(2, beatTimes.size)
  }

  @Test
  fun `stop during a beat lets it finish and schedules nothing after it`() {
    // Given a beat that stops its own heartbeat; when it runs; then that beat completes, and no next beat is
    // scheduled (nothing is pending).
    lateinit var heartbeat: RegistrationHeartbeat
    heartbeat = heartbeat(beat = {
      beatTimes.add(element = scheduler.now)
      heartbeat.stop()
    })

    startHeartbeat(heartbeat = heartbeat)
    advanceSeconds(seconds = 60 * 5)

    assertEquals(1, beatTimes.size)
    assertEquals(0, scheduler.pendingTaskCount)
  }

  @Test
  fun `starting twice schedules one loop only`() {
    // Given a heartbeat that is started twice; when a minute passes; then only one beat chain exists (two beats so
    // far and one pending beat, not two chains).
    val heartbeat = heartbeat()

    startHeartbeat(heartbeat = heartbeat)
    startHeartbeat(heartbeat = heartbeat)
    advanceSeconds(seconds = 60)

    assertEquals(2, beatTimes.size)
    assertEquals(1, scheduler.pendingTaskCount)
  }
}
