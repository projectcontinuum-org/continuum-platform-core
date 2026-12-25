package org.projectcontinuum.core.worker.starter

import io.temporal.client.WorkflowClientOptions
import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.spring.boot.TemporalOptionsCustomizer
import org.projectcontinuum.core.commons.context.ContinuumContextPropagator
import org.projectcontinuum.core.worker.starter.config.TemporalPayloadMapperFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary
import org.springframework.context.annotation.PropertySource

/**
 * Spring Boot auto-configuration class for the Continuum Worker starter.
 *
 * This configuration class is automatically loaded by Spring Boot's auto-configuration
 * mechanism when the `continuum-worker-springboot-starter` dependency is included.
 * It performs the following setup:
 *
 * ## Component Scanning
 * Enables component scanning for all classes in this package and sub-packages,
 * automatically registering beans for:
 * - [ContinuumNodeActivity] - Temporal activity for node execution
 * - Configuration classes (S3Config, CorsConfig, S3BucketInitializer)
 * - [FeatureRegistrationPublisher] - Publishes node registrations to Kafka
 *
 * Note: Workflow orchestration (ContinuumWorkflow, InitializeActivity, StatusHelper)
 * has been moved to the `continuum-orchestration-service` module for independent scaling.
 *
 * ## Temporal Data Converter Setup
 * Registers an explicitly configured, Kotlin-aware Jackson 2 data converter as Temporal's global
 * payload converter. The mapper is built by [TemporalPayloadMapperFactory], which sets the same
 * features Temporal's own `newDefaultObjectMapper()` does (ISO dates, Java time and JDK 8 modules,
 * field visibility) plus the Kotlin module, so the configuration is owned and visible rather than
 * borrowed from a static factory. The Jackson 2 mapper is separate from Spring's Jackson 3 bean
 * (the two versions coexist on the classpath) so activity payloads do not inherit Spring's settings.
 *
 * @author Continuum Team
 * @since 1.0.0
 */
@Configuration
@ComponentScan
@PropertySource("classpath:continuum-worker-springboot-starter.yaml", factory = YamlPropertySourceFactory::class)
class AutoConfigure {

  /**
   * Registers the explicitly configured, Kotlin-aware Jackson 2 `ObjectMapper` as Temporal's global data converter.
   *
   * Temporal's `JacksonJsonPayloadConverter` uses Jackson 2, while Spring REST and Kafka use Jackson 3
   * (`tools.jackson`). The mapper is built by [TemporalPayloadMapperFactory] so the Jackson 2 configuration
   * is explicit and owned by this starter, not built from `newDefaultObjectMapper()`. Without the Kotlin
   * module, Kotlin data classes would not serialize correctly.
   *
   * ## Thread Safety
   * This bean is thread-safe and will be managed by Spring's singleton scope.
   * It should only be initialized once during application startup.
   */
  @Bean
  @Primary // this overrides Temporal's default
  fun dataConverter(): DataConverter {
    // The Temporal payload mapper is built explicitly and owned by the starter so its Jackson 2 configuration
    // (Temporal's JacksonJsonPayloadConverter uses Jackson 2, distinct from Spring's Jackson 3) is visible.
    val mapper = TemporalPayloadMapperFactory.createPayloadMapper()

    // Create a payload converter using the Kotlin-aware mapper
    val jacksonConverter = JacksonJsonPayloadConverter(mapper)

    // Create a new data converter with the custom Jackson converter
    val dataConverter = DefaultDataConverter.newDefaultInstance()
      .withPayloadConverterOverrides(jacksonConverter)

    return dataConverter
  }

  /**
   * Registers the [ContinuumContextPropagator] with the Temporal workflow client.
   * This enables owner ID propagation from workflow to activity execution,
   * which is required for per-user credential resolution.
   */
  @Bean
  fun workflowClientOptionsCustomizer(): TemporalOptionsCustomizer<WorkflowClientOptions.Builder> = TemporalOptionsCustomizer { builder ->
    builder.setContextPropagators(listOf(ContinuumContextPropagator()))
    builder
  }
}
