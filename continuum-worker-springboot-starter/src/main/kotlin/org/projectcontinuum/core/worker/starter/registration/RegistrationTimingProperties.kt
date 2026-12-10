package org.projectcontinuum.core.worker.starter.registration

import org.projectcontinuum.core.commons.registration.RegistrationTiming
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * The worker's registration timing, read from configuration:
 *
 * - `continuum.core.worker.registration.interval-seconds` (default 60): seconds between two announcements of all nodes.
 * - `continuum.core.worker.registration.ttl-seconds` (default 180): seconds an announcement stays valid; must be
 *   greater than the interval.
 * - `continuum.core.worker.registration.jitter-percent` (default 10, allowed 0 to 50): largest share of the interval
 *   that a wait is shortened by.
 *
 * Every key can also be set through its environment variable (for example
 * `CONTINUUM_CORE_WORKER_REGISTRATION_INTERVAL_SECONDS`). An invalid combination makes the bean fail to be created, so
 * the worker refuses to start with a message naming the property instead of silently dropping out of the palette.
 */
@Component
class RegistrationTimingProperties(
  @Value("\${$PROPERTY_PREFIX.interval-seconds:${RegistrationTiming.DEFAULT_INTERVAL_SECONDS}}")
  intervalSeconds: Int,
  @Value("\${$PROPERTY_PREFIX.ttl-seconds:${RegistrationTiming.DEFAULT_TTL_SECONDS}}")
  ttlSeconds: Int,
  @Value("\${$PROPERTY_PREFIX.jitter-percent:${RegistrationTiming.DEFAULT_JITTER_PERCENT}}")
  jitterPercent: Int,
) {

  /** The validated timing; building it here makes an invalid configuration fail when the bean is created. */
  val timing: RegistrationTiming = RegistrationTiming(
    intervalSeconds = intervalSeconds,
    ttlSeconds = ttlSeconds,
    jitterPercent = jitterPercent,
    propertyPrefix = PROPERTY_PREFIX,
  )

  companion object {
    const val PROPERTY_PREFIX = "continuum.core.worker.registration"
  }
}
