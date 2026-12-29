package org.projectcontinuum.core.worker.starter.credential

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.springframework.web.client.RestClient
import org.springframework.web.util.UriComponentsBuilder
import tools.jackson.core.type.TypeReference
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI

/**
 * Fetches a single named credential from the Credentials Server on demand.
 *
 * Calls `GET {credentialsServerBaseUrl}/api/v1/credentials/{name}` with the
 * `x-continuum-user-id` header set to the owner ID, and returns the credential's
 * `data` field (a key-value map, e.g. `login`/`password` or `accessKeyId`/`secretAccessKey`).
 */
@Component
class CredentialFetcherService(
  @param:Qualifier("continuumWorkerSpringbootStarterRestClient")
  private val restClient: RestClient,
  @param:Value("\${continuum.core.worker.credentials-server-base-url:http://localhost:8083}")
  private val credentialsServerBaseUrl: String,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(CredentialFetcherService::class.java)
    private val objectMapper = jacksonObjectMapper()
  }

  /**
   * Builds `{credentialsServerBaseUrl}/api/v1/credentials/{name}` with [name] encoded as a single path segment,
   * so `/`, `..`, `?`, `#`, `%` and whitespace in a credential name cannot change the request path or query.
   * Returned as a [URI] so RestClient's `uri(URI)` overload sends it as-is (the String overload would
   * re-expand `{...}` templates and double-encode `%`).
   */
  internal fun credentialUri(name: String): URI = UriComponentsBuilder.fromUriString(credentialsServerBaseUrl)
    .pathSegment("api", "v1", "credentials", name)
    .build()
    .encode()
    .toUri()

  /**
   * Fetches a single credential from the Credentials Server by name.
   *
   * Note: RestClient's `retrieve()` throws on 4xx/5xx responses by default, so we only
   * need to catch exceptions — no manual status code checking is needed.
   *
   * @param name The credential name to fetch
   * @param ownerId The user ID for authentication
   * @return The credential's data map (key-value pairs), or null if the fetch fails
   */
  @Suppress("TooGenericExceptionCaught") // credential fetch can fail for any client/runtime reason; null lets the node continue
  fun fetch(name: String, ownerId: String): Map<String, Any>? {
    // "." and ".." survive path-segment encoding (dots are unreserved) and would be normalized by the server
    // into a different path, so they can never name a credential.
    if (name.isBlank() || name == "." || name == "..") {
      logger.warn("Refusing to fetch credential with invalid name '{}'", name)
      return null
    }
    return try {
      val url = credentialUri(name)

      // Send the owner id so the Credentials Server only returns credentials this user owns.
      val body = restClient.get()
        .uri(url)
        .header("x-continuum-user-id", ownerId)
        .retrieve()
        .body(String::class.java)
      if (body != null) {
        val responseMap: Map<String, Any> = objectMapper.readValue(
          body,
          object : TypeReference<Map<String, Any>>() {},
        )
        @Suppress("UNCHECKED_CAST")
        responseMap["data"] as? Map<String, Any>
      } else {
        logger.warn("Server returned empty body for credential '$name'")
        null
      }
    } catch (e: RuntimeException) {
      // Any runtime error from RestClient (non-2xx response, connection refused, JSON parse failure)
      // is logged and returns null so the node can continue without the credential.
      logger.error("Error fetching credential '$name' from server: ${e.message}", e)
      null
    }
  }
}
