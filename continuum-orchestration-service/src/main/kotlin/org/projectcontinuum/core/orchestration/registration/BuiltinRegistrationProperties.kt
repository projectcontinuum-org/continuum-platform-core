package org.projectcontinuum.core.orchestration.registration

import org.projectcontinuum.core.commons.registration.RegistrationTiming
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * How often the orchestration service re-announces its built-in nodes (today the Loop) and how long an announcement
 * stays valid, read from configuration:
 *
 * - `continuum.core.orchestration.registration.interval-seconds` (default 60)
 * - `continuum.core.orchestration.registration.ttl-seconds` (default 180; must be greater than the interval)
 * - `continuum.core.orchestration.registration.jitter-percent` (default 10, allowed 0 to 50)
 *
 * Every key can also be set through its environment variable (for example
 * `CONTINUUM_CORE_ORCHESTRATION_REGISTRATION_INTERVAL_SECONDS`). An invalid combination makes the bean fail to be
 * created, so the service refuses to start with a message naming the property instead of letting its own Loop node
 * drop out of the palette. The rules are the same as for a feature worker ([RegistrationTiming]).
 */
@Component
class BuiltinRegistrationProperties(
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
    const val PROPERTY_PREFIX = "continuum.core.orchestration.registration"
  }
}
