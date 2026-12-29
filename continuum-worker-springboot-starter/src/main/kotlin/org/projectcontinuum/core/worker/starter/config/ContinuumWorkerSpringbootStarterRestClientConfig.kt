package org.projectcontinuum.core.worker.starter.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient

/**
 * Configuration of the HTTP client the worker uses to call other Continuum services (for example the Credentials
 * Server).
 *
 * Provides a [RestClient] with a 30 second connect timeout and a 30 second read timeout, so a hung server cannot block
 * a node run for ever. The bean is always registered under the name `continuumWorkerSpringbootStarterRestClient` (the
 * name of the bean method below); consumers inject it by that qualifier, which keeps it apart from any client a
 * feature module defines itself.
 */
@Configuration
class ContinuumWorkerSpringbootStarterRestClientConfig {

  companion object {
    /** Connect and read timeout of the worker's HTTP client, in milliseconds. */
    const val TIMEOUT_MILLIS = 30_000
  }

  /**
   * Creates the [RestClient] bean with the configured timeouts.
   *
   * @return Configured RestClient instance
   */
  @Bean
  fun continuumWorkerSpringbootStarterRestClient(): RestClient = RestClient.builder()
    .requestFactory(createRequestFactory())
    .build()

  /** Builds the request factory with the connect and read timeouts; separate so a test can inspect it. */
  internal fun createRequestFactory(): SimpleClientHttpRequestFactory {
    // Both timeouts come from the same constant so they can never drift apart.
    return SimpleClientHttpRequestFactory().apply {
      setConnectTimeout(TIMEOUT_MILLIS)
      setReadTimeout(TIMEOUT_MILLIS)
    }
  }
}
