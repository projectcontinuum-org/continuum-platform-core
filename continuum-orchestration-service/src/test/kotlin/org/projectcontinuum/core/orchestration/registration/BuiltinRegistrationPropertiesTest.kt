package org.projectcontinuum.core.orchestration.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.SystemEnvironmentPropertySource

class BuiltinRegistrationPropertiesTest {

  private val runner = ApplicationContextRunner()
    .withUserConfiguration(BuiltinRegistrationProperties::class.java)

  @Test
  fun `defaults are 60 seconds interval, 180 seconds time to live and 10 percent jitter`() {
    // Given a context with no settings; when the properties bean is created; then the timing is 60 s / 180 s / 10 percent.
    runner.run { context ->
      val timing = context.getBean(BuiltinRegistrationProperties::class.java).timing

      assertEquals(60, timing.intervalSeconds)
      assertEquals(180, timing.ttlSeconds)
      assertEquals(10, timing.jitterPercent)
    }
  }

  @Test
  fun `property values override the defaults`() {
    // Given the three settings given as properties; when the bean is created; then the given values are used.
    runner.withPropertyValues(
      "continuum.core.orchestration.registration.interval-seconds=5",
      "continuum.core.orchestration.registration.ttl-seconds=15",
      "continuum.core.orchestration.registration.jitter-percent=0",
    ).run { context ->
      val timing = context.getBean(BuiltinRegistrationProperties::class.java).timing

      assertEquals(5, timing.intervalSeconds)
      assertEquals(15, timing.ttlSeconds)
      assertEquals(0, timing.jitterPercent)
    }
  }

  @Test
  fun `environment variable names bind the same properties`() {
    // Given the settings supplied as upper-case environment variables; when the bean is created; then Spring's
    // relaxed binding picks them up.
    runner.withInitializer { context ->
      val environmentVariables = SystemEnvironmentPropertySource(
        "testEnvironmentVariables",
        mapOf(
          "CONTINUUM_CORE_ORCHESTRATION_REGISTRATION_INTERVAL_SECONDS" to "7",
          "CONTINUUM_CORE_ORCHESTRATION_REGISTRATION_TTL_SECONDS" to "21",
        ),
      )
      context.environment.propertySources.addFirst(environmentVariables)
    }.run { context ->
      val timing = context.getBean(BuiltinRegistrationProperties::class.java).timing

      assertEquals(7, timing.intervalSeconds)
      assertEquals(21, timing.ttlSeconds)
    }
  }

  @Test
  fun `a time to live that is not greater than the interval stops the service from starting`() {
    // Given a time to live (20 s) below the interval (30 s); when the context starts; then startup fails and the
    // message names the time-to-live property.
    runner.withPropertyValues(
      "continuum.core.orchestration.registration.interval-seconds=30",
      "continuum.core.orchestration.registration.ttl-seconds=20",
    ).run { context ->
      assertFailureNames(failure = context.startupFailure, propertyName = "continuum.core.orchestration.registration.ttl-seconds")
    }
  }

  @Test
  fun `a negative interval stops the service from starting`() {
    // Given an interval of -1; when the context starts; then startup fails and the message names the interval property.
    runner.withPropertyValues(
      "continuum.core.orchestration.registration.interval-seconds=-1",
    ).run { context ->
      assertFailureNames(failure = context.startupFailure, propertyName = "continuum.core.orchestration.registration.interval-seconds")
    }
  }

  @Test
  fun `a jitter outside 0 to 50 percent stops the service from starting`() {
    // Given a jitter of -1; when the context starts; then startup fails and the message names the jitter property.
    runner.withPropertyValues(
      "continuum.core.orchestration.registration.jitter-percent=-1",
    ).run { context ->
      assertFailureNames(failure = context.startupFailure, propertyName = "continuum.core.orchestration.registration.jitter-percent")
    }
  }

  private fun assertFailureNames(failure: Throwable?, propertyName: String) {
    assertNotNull(failure, "the context must fail to start")
    val messages = generateSequence(seed = failure) { it.cause }.mapNotNull { it.message }.toList()
    assertTrue(messages.any { it.contains(other = propertyName) }, "no message in the failure chain names $propertyName: $messages")
  }
}
