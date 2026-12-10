package org.projectcontinuum.core.bridge.registration

import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component

/**
 * The range a registration's time to live is clamped into, read from configuration:
 *
 * - `continuum.core.bridge.registration.min-ttl-seconds` (default 30): a shorter time to live is raised to this, so a
 *   misconfigured worker cannot make its nodes flicker out of the palette between two heartbeats.
 * - `continuum.core.bridge.registration.max-ttl-seconds` (default 3600): a longer time to live is cut to this, so a
 *   misconfigured worker cannot keep its nodes listed for days after it is gone.
 *
 * Every key can also be set through its environment variable (for example
 * `CONTINUUM_CORE_BRIDGE_REGISTRATION_MIN_TTL_SECONDS`). Invalid values (a minimum below 1, or a minimum above the
 * maximum) make the bean fail to be created, so the bridge refuses to start with a message naming the property.
 * A time to live outside the range is clamped and logged, never rejected: the registration itself is valid.
 */
@Component
class RegistrationExpiryProperties(
  @param:Value("\${$PROPERTY_PREFIX.min-ttl-seconds:$DEFAULT_MIN_TTL_SECONDS}")
  val minTtlSeconds: Int,
  @param:Value("\${$PROPERTY_PREFIX.max-ttl-seconds:$DEFAULT_MAX_TTL_SECONDS}")
  val maxTtlSeconds: Int,
) {

  init {
    // A minimum below one second would allow a time to live of zero, which expires immediately.
    require(value = minTtlSeconds >= 1) {
      "$PROPERTY_PREFIX.min-ttl-seconds must be at least 1 but was $minTtlSeconds"
    }
    // An inverted range has no valid value to clamp into.
    require(value = maxTtlSeconds >= minTtlSeconds) {
      "$PROPERTY_PREFIX.max-ttl-seconds must not be smaller than $PROPERTY_PREFIX.min-ttl-seconds " +
        "($maxTtlSeconds is smaller than $minTtlSeconds)"
    }
  }

  companion object {
    /** Configuration key prefix of both settings; also used in error messages. */
    const val PROPERTY_PREFIX = "continuum.core.bridge.registration"

    /** Default lowest accepted time to live, in seconds; a shorter one is raised to it. */
    const val DEFAULT_MIN_TTL_SECONDS = 30

    /** Default highest accepted time to live, in seconds (one hour); a longer one is cut to it. */
    const val DEFAULT_MAX_TTL_SECONDS = 3600
  }
}
