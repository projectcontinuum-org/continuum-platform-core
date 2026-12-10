package org.projectcontinuum.core.commons.registration

import java.time.Duration

/**
 * How often a node registrant re-announces its nodes and how long an announcement stays valid.
 *
 * The node registry hides a node once its announcement has expired, so a registrant must send again well before
 * that: the time to live has to be longer than the interval, otherwise the node would flicker out of the palette
 * between two announcements. Every wait is shortened by a random share of at most [jitterPercent] percent of the
 * interval, so a wait is never longer than the interval and replicas that start together drift apart instead of
 * sending in one burst.
 *
 * Invalid values fail at construction with a message naming the offending property, so a misconfigured service
 * refuses to start instead of silently hiding its own nodes.
 *
 * @property intervalSeconds seconds between two announcements; must be greater than 0.
 * @property ttlSeconds seconds an announcement stays valid; must be greater than [intervalSeconds].
 * @property jitterPercent largest share (0 to 50) of the interval that a wait may be shortened by.
 * @property propertyPrefix configuration key prefix of the three values (for example
 *   `continuum.core.worker.registration`), used only in error messages.
 */
data class RegistrationTiming(
  val intervalSeconds: Int,
  val ttlSeconds: Int,
  val jitterPercent: Int,
  val propertyPrefix: String = DEFAULT_PROPERTY_PREFIX,
) {

  init {
    // Reject values that would make the registry flicker or the timing meaningless, naming the property so an
    // operator can find the setting. These checks run in every construction path (properties, tests, copies).
    // The interval is the wait between announcements, so it has to be positive.
    require(value = intervalSeconds > 0) {
      "$propertyPrefix.interval-seconds must be greater than 0 but was $intervalSeconds"
    }
    // The time to live must outlast one interval, or the node expires before its next announcement arrives.
    require(value = ttlSeconds > intervalSeconds) {
      "$propertyPrefix.ttl-seconds must be greater than $propertyPrefix.interval-seconds " +
        "($ttlSeconds is not greater than $intervalSeconds); a node would expire between two announcements"
    }
    // Jitter above 50 percent could shrink a wait to almost nothing and defeat the purpose of an interval.
    require(value = jitterPercent in MIN_JITTER_PERCENT..MAX_JITTER_PERCENT) {
      "$propertyPrefix.jitter-percent must be between $MIN_JITTER_PERCENT and $MAX_JITTER_PERCENT but was $jitterPercent"
    }
  }

  /**
   * The wait before the next announcement: the interval minus up to [jitterPercent] percent of it.
   *
   * @param randomFraction a value from 0.0 (no shortening) to 1.0 (the largest shortening); values outside the
   *   range are clamped.
   * @return a duration between `interval - jitter` and `interval`, never longer than the interval, so the time to
   *   live (which is greater than the interval) always covers one wait.
   */
  fun nextDelay(randomFraction: Double): Duration {
    // Work in milliseconds so a percentage of a whole number of seconds does not lose precision.
    val intervalMillis = Duration.ofSeconds(intervalSeconds.toLong()).toMillis()
    // The largest amount a wait may be shortened by (jitter percent of the interval).
    val largestShorteningMillis = intervalMillis * jitterPercent / PERCENT_DIVISOR
    // Scale it by the random fraction; a fraction outside 0..1 is clamped so a wait can never grow or go negative.
    val shorteningMillis = (largestShorteningMillis * randomFraction.coerceIn(minimumValue = 0.0, maximumValue = 1.0)).toLong()
    return Duration.ofMillis(intervalMillis - shorteningMillis)
  }

  companion object {
    /** Prefix used in messages when the caller does not say which configuration key a value came from. */
    const val DEFAULT_PROPERTY_PREFIX = "registration"

    /** Default seconds between two announcements. */
    const val DEFAULT_INTERVAL_SECONDS = 60

    /** Default seconds an announcement stays valid: three intervals, so one lost announcement does not hide a node. */
    const val DEFAULT_TTL_SECONDS = 180

    /** Default largest share of the interval that a wait may be shortened by. */
    const val DEFAULT_JITTER_PERCENT = 10

    /** Smallest accepted jitter (no shortening at all). */
    const val MIN_JITTER_PERCENT = 0

    /** Largest accepted jitter: a wait is at least half the interval. */
    const val MAX_JITTER_PERCENT = 50
    private const val PERCENT_DIVISOR = 100.0
  }
}
