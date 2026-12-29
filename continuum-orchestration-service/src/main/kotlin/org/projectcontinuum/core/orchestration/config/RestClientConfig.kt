package org.projectcontinuum.core.orchestration.config

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.client.RestClient

/**
 * Configuration of the HTTP client the orchestrator uses to call the API server.
 *
 * The client has a 30 second connect timeout and a 30 second read timeout, so a hung API server fails the activity
 * (which Temporal retries) instead of blocking it for ever.
 */
@Configuration
class RestClientConfig {

  companion object {
    /** Connect and read timeout of the orchestrator's HTTP client, in milliseconds. */
    const val TIMEOUT_MILLIS = 30_000
  }

  /** Creates the [RestClient] bean (named `orchestrationRestClient`) with the configured timeouts. */
  @Bean
  fun orchestrationRestClient(): RestClient = RestClient.builder()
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
