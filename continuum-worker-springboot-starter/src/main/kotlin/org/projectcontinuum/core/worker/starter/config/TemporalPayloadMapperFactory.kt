package org.projectcontinuum.core.worker.starter.config

import com.fasterxml.jackson.annotation.JsonAutoDetect
import com.fasterxml.jackson.annotation.PropertyAccessor
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.KotlinModule

/**
 * Builds the Jackson 2 `ObjectMapper` that Temporal's payload converter serializes activity inputs and outputs with.
 *
 * Temporal 1.42 ships a Jackson 2 `JacksonJsonPayloadConverter`; Spring REST and Kafka instead use Jackson 3
 * (`tools.jackson`). The two versions coexist on this starter's classpath, so the Temporal mapper must be configured
 * explicitly and owned here rather than borrowed from Spring's (Jackson 3) auto-configured bean. The configuration
 * below reproduces exactly what Temporal's own `JacksonJsonPayloadConverter.newDefaultObjectMapper()` sets, so the
 * wire format of every payload is unchanged, and adds the Kotlin module so Kotlin data classes round-trip.
 *
 * This is a deliberate copy of the orchestration-service's `TemporalPayloadMapperFactory` rather than a shared
 * import: `continuum-commons` does not declare the Jackson 2 Kotlin module as a direct dependency, and adding it
 * there is outside this change's scope. The two factories set identical features; a future task can consolidate
 * them into commons once it adds the dependency.
 */
object TemporalPayloadMapperFactory {

  /**
   * Creates a Jackson 2 `ObjectMapper` configured for Temporal's JSON payload format and Kotlin data classes.
   *
   * Each feature mirrors Temporal's `newDefaultObjectMapper()` defaults, set explicitly and documented so the
   * configuration is owned and visible rather than inherited from a static factory the team cannot read at a glance.
   *
   * @return a fresh, configured Jackson 2 `ObjectMapper`; callers may further wrap it in a
   *   `JacksonJsonPayloadConverter` and a `DefaultDataConverter` for Temporal.
   */
  fun createPayloadMapper(): ObjectMapper {
    val mapper = ObjectMapper()

    // Write dates (Instant, etc.) as ISO-8601 strings instead of numeric timestamps, matching Temporal's
    // payload format so activity payloads stay human-readable and stable across retries.
    mapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    // Keep the original time zone of a deserialized date instead of shifting it to the mapper's context time
    // zone, so a payload's Instant round-trips with the same offset Temporal recorded it with.
    mapper.disable(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE)

    // Support java.time types (Instant, Duration, ...): activity payloads carry timestamps and timeouts that
    // the model classes express as java.time values.
    mapper.registerModule(JavaTimeModule())

    // Support Optional<T> and other JDK 8 wrapper types the model classes may carry.
    mapper.registerModule(Jdk8Module())

    // Support Kotlin data classes: without the Kotlin module, default-constructor-less classes and non-null
    // properties fail to deserialize. The builder uses the module's default settings, matching the previous
    // KotlinModule.Builder().build() call.
    mapper.registerModule(KotlinModule.Builder().build())

    // Serialize fields directly (visibility ANY) rather than through getters, matching Temporal's own mapper
    // and the Jackson 2 annotations the shared commons model classes carry.
    mapper.setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY)

    return mapper
  }
}
