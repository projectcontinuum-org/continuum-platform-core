package org.projectcontinuum.core.bridge.registration

import org.springframework.stereotype.Component
import java.time.Duration
import java.time.Instant

/** What the bridge does with the expiry of one registration message. */
sealed interface ExpiryDecision {

  /** The message carries no time to live (a worker on an older SDK): the node is stored without an expiry. */
  data object NoExpiry : ExpiryDecision

  /**
   * The node stays listed until [instant].
   *
   * @property clampedFrom the time to live the message asked for, when it was outside the allowed range and had to
   *   be clamped; null when it was used as sent.
   */
  data class ExpiresAt(val instant: Instant, val clampedFrom: Int?) : ExpiryDecision

  /** The message's time to live had already run out when it arrived (a replayed old message): do not store it. */
  data class AlreadyExpired(val expiredAt: Instant) : ExpiryDecision
}

/**
 * Decides when a registration expires. Pure: the clock and the Kafka record timestamp are passed in, so every rule can
 * be checked with fixed times.
 *
 * - No time to live: [ExpiryDecision.NoExpiry]. The node is still stored, but it is not listed until a message with a
 *   time to live arrives.
 * - Otherwise the expiry is `base + clamped time to live`, where the time to live is clamped into the configured
 *   range ([RegistrationExpiryProperties]) and `base` is the record timestamp, but never later than now: a worker's
 *   clock that runs ahead cannot keep its node listed longer than the time to live, and a replayed old message
 *   expires at the time the original announcement would have.
 * - A missing record timestamp falls back to now.
 * - An expiry that is not after now is [ExpiryDecision.AlreadyExpired]: replaying a backlog must not resurrect nodes
 *   whose last announcement is long over.
 */
@Component
class RegistrationExpiryPolicy(
  private val properties: RegistrationExpiryProperties,
) {

  /**
   * Decides what to store as the expiry of one registration message.
   *
   * @param ttlSeconds the time to live the message carries, or null when the producer reports none.
   * @param recordTimestamp the broker's record time of the message, or null when the header was missing.
   * @param now the bridge's current time.
   */
  fun decide(ttlSeconds: Int?, recordTimestamp: Instant?, now: Instant): ExpiryDecision {
    // A producer without a time to live (an older SDK): store the node, but with no expiry, so it is not listed.
    if (ttlSeconds == null) {
      return ExpiryDecision.NoExpiry
    }
    // Keep the time to live inside the configured range, so a bad value cannot flicker or pin a node.
    val clampedTtlSeconds = ttlSeconds.coerceIn(
      minimumValue = properties.minTtlSeconds,
      maximumValue = properties.maxTtlSeconds,
    )
    // Count from the record time but never from the future: a producer clock that runs ahead must not extend the
    // listing. A missing record time counts from now.
    val base = minOf(a = recordTimestamp ?: now, b = now)
    val expiresAt = base.plus(Duration.ofSeconds(clampedTtlSeconds.toLong()))
    // Already over on arrival (a replayed old message): do not store it, or a gone worker's node would come back.
    if (!expiresAt.isAfter(now)) {
      return ExpiryDecision.AlreadyExpired(expiredAt = expiresAt)
    }
    // Remember the requested value only if it had to be changed, so the caller can log the clamping.
    val clampedFrom = if (clampedTtlSeconds != ttlSeconds) ttlSeconds else null
    return ExpiryDecision.ExpiresAt(instant = expiresAt, clampedFrom = clampedFrom)
  }
}
