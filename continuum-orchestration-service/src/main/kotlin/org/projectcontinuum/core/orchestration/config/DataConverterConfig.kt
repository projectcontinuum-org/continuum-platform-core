package org.projectcontinuum.core.orchestration.config

import io.temporal.client.WorkflowClientOptions
import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.spring.boot.TemporalOptionsCustomizer
import org.projectcontinuum.core.commons.context.ContinuumContextPropagator
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Primary

@Configuration
class DataConverterConfig {

  @Bean
  @Primary
  fun dataConverter(): DataConverter {
    // The Temporal payload mapper is built explicitly and owned by the module so its Jackson 2 configuration
    // (Temporal's JacksonJsonPayloadConverter uses Jackson 2, distinct from Spring's Jackson 3) is visible.
    val mapper = TemporalPayloadMapperFactory.createPayloadMapper()

    val jacksonConverter = JacksonJsonPayloadConverter(mapper)

    val dataConverter = DefaultDataConverter.newDefaultInstance()
      .withPayloadConverterOverrides(jacksonConverter)

    return dataConverter
  }

  /**
   * Registers the [ContinuumContextPropagator] with the Temporal workflow client.
   * This enables owner ID propagation from workflow to activity execution.
   */
  @Bean
  fun workflowClientOptionsCustomizer(): TemporalOptionsCustomizer<WorkflowClientOptions.Builder> = TemporalOptionsCustomizer { builder ->
    builder.setContextPropagators(listOf(ContinuumContextPropagator()))
    builder
  }
}
