package org.projectcontinuum.core.orchestration

import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import org.projectcontinuum.core.orchestration.config.TemporalPayloadMapperFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class TestConfig {
  @Bean
  fun testDataConverter(): DataConverter {
    // Same explicitly configured Temporal payload mapper the production DataConverterConfig uses, so tests
    // serialize and deserialize payloads the same way the live service does.
    val mapper = TemporalPayloadMapperFactory.createPayloadMapper()
    val jacksonConverter = JacksonJsonPayloadConverter(mapper)
    return DefaultDataConverter.newDefaultInstance()
      .withPayloadConverterOverrides(jacksonConverter)
  }
}
