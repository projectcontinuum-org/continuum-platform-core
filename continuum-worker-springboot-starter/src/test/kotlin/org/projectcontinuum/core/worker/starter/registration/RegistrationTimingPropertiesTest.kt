package org.projectcontinuum.core.worker.starter.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.SystemEnvironmentPropertySource

class RegistrationTimingPropertiesTest {

  private val runner = ApplicationContextRunner()
    .withUserConfiguration(RegistrationTimingProperties::class.java)

  @Test
  fun `defaults are 60 seconds interval, 180 seconds time to live and 10 percent jitter`() {
    // Given a context with no settings; when the properties bean is created; then the timing is 60 s / 180 s / 10 percent.
    runner.run { context ->
      val timing = context.getBean(RegistrationTimingProperties::class.java).timing

      assertEquals(60, timing.intervalSeconds)
      assertEquals(180, timing.ttlSeconds)
      assertEquals(10, timing.jitterPercent)
    }
  }

  @Test
  fun `property values override the defaults`() {
    // Given all three settings given as properties; when the bean is created; then the given values are used.
    runner.withPropertyValues(
      "continuum.core.worker.registration.interval-seconds=5",
      "continuum.core.worker.registration.ttl-seconds=15",
      "continuum.core.worker.registration.jitter-percent=20",
    ).run { context ->
      val timing = context.getBean(RegistrationTimingProperties::class.java).timing

      assertEquals(5, timing.intervalSeconds)
      assertEquals(15, timing.ttlSeconds)
      assertEquals(20, timing.jitterPercent)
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
          "CONTINUUM_CORE_WORKER_REGISTRATION_INTERVAL_SECONDS" to "7",
          "CONTINUUM_CORE_WORKER_REGISTRATION_TTL_SECONDS" to "21",
          "CONTINUUM_CORE_WORKER_REGISTRATION_JITTER_PERCENT" to "0",
        ),
      )
      context.environment.propertySources.addFirst(environmentVariables)
    }.run { context ->
      val timing = context.getBean(RegistrationTimingProperties::class.java).timing

      assertEquals(7, timing.intervalSeconds)
      assertEquals(21, timing.ttlSeconds)
      assertEquals(0, timing.jitterPercent)
    }
  }

  @Test
  fun `a time to live that is not greater than the interval stops the application from starting`() {
    // Given a time to live equal to the interval; when the context starts; then startup fails and the message names
    // the time-to-live property.
    runner.withPropertyValues(
      "continuum.core.worker.registration.interval-seconds=60",
      "continuum.core.worker.registration.ttl-seconds=60",
    ).run { context ->
      assertFailureNames(failure = context.startupFailure, propertyName = "continuum.core.worker.registration.ttl-seconds")
    }
  }

  @Test
  fun `an interval of zero stops the application from starting`() {
    // Given an interval of 0; when the context starts; then startup fails and the message names the interval property.
    runner.withPropertyValues(
      "continuum.core.worker.registration.interval-seconds=0",
    ).run { context ->
      assertFailureNames(failure = context.startupFailure, propertyName = "continuum.core.worker.registration.interval-seconds")
    }
  }

  @Test
  fun `a jitter above 50 percent stops the application from starting`() {
    // Given a jitter of 51 percent; when the context starts; then startup fails and the message names the jitter property.
    runner.withPropertyValues(
      "continuum.core.worker.registration.jitter-percent=51",
    ).run { context ->
      assertFailureNames(failure = context.startupFailure, propertyName = "continuum.core.worker.registration.jitter-percent")
    }
  }

  private fun assertFailureNames(failure: Throwable?, propertyName: String) {
    assertNotNull(failure, "the context must fail to start")
    val messages = generateSequence(seed = failure) { it.cause }.mapNotNull { it.message }.toList()
    assertEquals(
      true,
      messages.any { it.contains(other = propertyName) },
      "no message in the failure chain names $propertyName: $messages",
    )
  }
}
