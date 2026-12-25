package org.projectcontinuum.core.worker.starter

import io.temporal.common.converter.DataConverter
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import org.projectcontinuum.core.worker.starter.config.TemporalPayloadMapperFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

@Configuration
class TestConfig {
  @Bean
  fun testDataConverter(): DataConverter {
    // Same explicitly configured Temporal payload mapper the production AutoConfigure uses, so tests
    // serialize and deserialize payloads the same way the live worker does.
    val mapper = TemporalPayloadMapperFactory.createPayloadMapper()
    val jacksonConverter = JacksonJsonPayloadConverter(mapper)
    return DefaultDataConverter.newDefaultInstance()
      .withPayloadConverterOverrides(jacksonConverter)
  }
}
