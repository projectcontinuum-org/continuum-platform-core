package org.projectcontinuum.core.bridge.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.SystemEnvironmentPropertySource

class RegistrationExpiryPropertiesTest {

  private val runner = ApplicationContextRunner()
    .withUserConfiguration(RegistrationExpiryProperties::class.java)

  @Test
  fun `defaults are 30 seconds minimum and 3600 seconds maximum`() {
    // Given a context with no settings; when the properties bean is created; then the range is 30 s to 3600 s.
    runner.run { context ->
      val properties = context.getBean(RegistrationExpiryProperties::class.java)

      assertEquals(30, properties.minTtlSeconds)
      assertEquals(3600, properties.maxTtlSeconds)
    }
  }

  @Test
  fun `property values override the defaults`() {
    // Given both settings given as properties; when the bean is created; then the given values are used.
    runner.withPropertyValues(
      "continuum.core.bridge.registration.min-ttl-seconds=5",
      "continuum.core.bridge.registration.max-ttl-seconds=600",
    ).run { context ->
      val properties = context.getBean(RegistrationExpiryProperties::class.java)

      assertEquals(5, properties.minTtlSeconds)
      assertEquals(600, properties.maxTtlSeconds)
    }
  }

  @Test
  fun `environment variable names bind the same properties`() {
    // Given the settings supplied as upper-case environment variables; when the bean is created; then Spring's
    // relaxed binding picks them up like the dotted property names.
    runner.withInitializer { context ->
      val environmentVariables = SystemEnvironmentPropertySource(
        "testEnvironmentVariables",
        mapOf(
          "CONTINUUM_CORE_BRIDGE_REGISTRATION_MIN_TTL_SECONDS" to "5",
          "CONTINUUM_CORE_BRIDGE_REGISTRATION_MAX_TTL_SECONDS" to "900",
        ),
      )
      context.environment.propertySources.addFirst(environmentVariables)
    }.run { context ->
      val properties = context.getBean(RegistrationExpiryProperties::class.java)

      assertEquals(5, properties.minTtlSeconds)
      assertEquals(900, properties.maxTtlSeconds)
    }
  }

  @Test
  fun `a minimum above the maximum stops the bridge from starting`() {
    // Given a minimum (100) above the maximum (50); when the context starts; then startup fails with a message that
    // names the maximum property.
    runner.withPropertyValues(
      "continuum.core.bridge.registration.min-ttl-seconds=100",
      "continuum.core.bridge.registration.max-ttl-seconds=50",
    ).run { context ->
      assertFailureNames(failure = context.startupFailure, propertyName = "continuum.core.bridge.registration.max-ttl-seconds")
    }
  }

  @Test
  fun `a minimum below one second stops the bridge from starting`() {
    // Given a minimum of 0; when the context starts; then startup fails with a message that names the minimum property.
    runner.withPropertyValues(
      "continuum.core.bridge.registration.min-ttl-seconds=0",
    ).run { context ->
      assertFailureNames(failure = context.startupFailure, propertyName = "continuum.core.bridge.registration.min-ttl-seconds")
    }
  }

  @Test
  fun `equal minimum and maximum are allowed`() {
    // Given a minimum equal to the maximum (every time to live becomes that value); when the properties are built;
    // then it is accepted.
    val properties = RegistrationExpiryProperties(minTtlSeconds = 60, maxTtlSeconds = 60)

    assertEquals(60, properties.minTtlSeconds)
  }

  @Test
  fun `invalid values fail with a message that names the property`() {
    // Given a negative minimum; when the properties are built directly; then it throws and the message names the
    // minimum property.
    val failure = assertThrows(IllegalArgumentException::class.java) {
      RegistrationExpiryProperties(minTtlSeconds = -1, maxTtlSeconds = 10)
    }

    assertTrue(failure.message!!.contains(other = "min-ttl-seconds"), failure.message)
  }

  private fun assertFailureNames(failure: Throwable?, propertyName: String) {
    assertNotNull(failure, "the context must fail to start")
    val messages = generateSequence(seed = failure) { it.cause }.mapNotNull { it.message }.toList()
    assertTrue(messages.any { it.contains(other = propertyName) }, "no message in the failure chain names $propertyName: $messages")
  }
}
