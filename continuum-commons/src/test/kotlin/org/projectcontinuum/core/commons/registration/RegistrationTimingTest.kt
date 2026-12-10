package org.projectcontinuum.core.commons.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Duration

class RegistrationTimingTest {

  private val prefix = "continuum.core.worker.registration"

  @Test
  fun `the defaults are one announcement a minute that stays valid for three minutes`() {
    // Given the default interval, time to live and jitter constants; when a timing is built from them;
    // then it holds 60 s, 180 s and 10 percent.
    val timing = RegistrationTiming(
      intervalSeconds = RegistrationTiming.DEFAULT_INTERVAL_SECONDS,
      ttlSeconds = RegistrationTiming.DEFAULT_TTL_SECONDS,
      jitterPercent = RegistrationTiming.DEFAULT_JITTER_PERCENT,
    )

    assertEquals(60, timing.intervalSeconds)
    assertEquals(180, timing.ttlSeconds)
    assertEquals(10, timing.jitterPercent)
  }

  @Test
  fun `an interval of zero is rejected and the message names the property`() {
    // Given an interval of zero; when the timing is built; then it fails and the message names the interval property.
    val failure = assertThrows(IllegalArgumentException::class.java) {
      RegistrationTiming(intervalSeconds = 0, ttlSeconds = 180, jitterPercent = 10, propertyPrefix = prefix)
    }

    assertTrue(failure.message!!.contains(other = "$prefix.interval-seconds"), failure.message)
  }

  @Test
  fun `a negative interval is rejected`() {
    // Given a negative interval; when the timing is built; then it fails and names the interval property.
    val failure = assertThrows(IllegalArgumentException::class.java) {
      RegistrationTiming(intervalSeconds = -5, ttlSeconds = 180, jitterPercent = 10, propertyPrefix = prefix)
    }

    assertTrue(failure.message!!.contains(other = "$prefix.interval-seconds"), failure.message)
  }

  @Test
  fun `a time to live equal to the interval is rejected and the message names the property`() {
    // Given a time to live equal to the interval (the node would expire exactly when the next announcement is due);
    // when the timing is built; then it fails and names the time-to-live property.
    val failure = assertThrows(IllegalArgumentException::class.java) {
      RegistrationTiming(intervalSeconds = 60, ttlSeconds = 60, jitterPercent = 10, propertyPrefix = prefix)
    }

    assertTrue(failure.message!!.contains(other = "$prefix.ttl-seconds"), failure.message)
  }

  @Test
  fun `a time to live shorter than the interval is rejected`() {
    // Given a time to live shorter than the interval; when the timing is built; then it fails and names the
    // time-to-live property.
    val failure = assertThrows(IllegalArgumentException::class.java) {
      RegistrationTiming(intervalSeconds = 60, ttlSeconds = 30, jitterPercent = 10, propertyPrefix = prefix)
    }

    assertTrue(failure.message!!.contains(other = "$prefix.ttl-seconds"), failure.message)
  }

  @Test
  fun `a negative jitter is rejected and the message names the property`() {
    // Given a jitter below zero; when the timing is built; then it fails and names the jitter property.
    val failure = assertThrows(IllegalArgumentException::class.java) {
      RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = -1, propertyPrefix = prefix)
    }

    assertTrue(failure.message!!.contains(other = "$prefix.jitter-percent"), failure.message)
  }

  @Test
  fun `a jitter above fifty percent is rejected`() {
    // Given a jitter of 51 percent (just above the allowed maximum); when the timing is built; then it fails and
    // names the jitter property.
    val failure = assertThrows(IllegalArgumentException::class.java) {
      RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 51, propertyPrefix = prefix)
    }

    assertTrue(failure.message!!.contains(other = "$prefix.jitter-percent"), failure.message)
  }

  @Test
  fun `jitter of zero and of fifty percent are accepted`() {
    // Given the two boundary jitter values; when a timing is built with each; then neither is rejected (the test
    // fails only if a construction throws).
    RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 0)
    RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 50)
  }

  @Test
  fun `the shortest wait is the interval and the longest shortening is the jitter share of it`() {
    // Given a 60 s interval with 10 percent jitter; when asking for the wait at random fractions 0, 1 and 0.5;
    // then the waits are 60 s (no shortening), 54 s (the full 6 s) and 57 s (half of it).
    val timing = RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 10)

    assertEquals(Duration.ofSeconds(60), timing.nextDelay(randomFraction = 0.0))
    assertEquals(Duration.ofSeconds(54), timing.nextDelay(randomFraction = 1.0))
    assertEquals(Duration.ofSeconds(57), timing.nextDelay(randomFraction = 0.5))
  }

  @Test
  fun `a wait is never longer than the interval and never shorter than the jitter allows`() {
    // Given a 60 s interval with 10 percent jitter and random fractions that include out-of-range values;
    // when asking for the wait at each; then every wait stays between 54 s and 60 s (out-of-range fractions are
    // clamped).
    val timing = RegistrationTiming(intervalSeconds = 60, ttlSeconds = 180, jitterPercent = 10)

    for (fraction in listOf(-3.0, -0.1, 0.0, 0.25, 0.99, 1.0, 1.5, 9.0)) {
      val delay = timing.nextDelay(randomFraction = fraction)

      assertTrue(delay <= Duration.ofSeconds(60), "delay $delay for fraction $fraction")
      assertTrue(delay >= Duration.ofSeconds(54), "delay $delay for fraction $fraction")
    }
  }

  @Test
  fun `without jitter every wait is exactly the interval`() {
    // Given a timing with zero jitter; when asking for the wait at the smallest and the largest random fraction;
    // then both are exactly the interval.
    val timing = RegistrationTiming(intervalSeconds = 5, ttlSeconds = 15, jitterPercent = 0)

    assertEquals(Duration.ofSeconds(5), timing.nextDelay(randomFraction = 0.0))
    assertEquals(Duration.ofSeconds(5), timing.nextDelay(randomFraction = 1.0))
  }
}
