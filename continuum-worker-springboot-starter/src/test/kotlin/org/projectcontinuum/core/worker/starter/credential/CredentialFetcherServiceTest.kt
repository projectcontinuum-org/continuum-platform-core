package org.projectcontinuum.core.worker.starter.credential

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import java.io.IOException
import java.net.URI
import java.net.URLDecoder

/**
 * Runs [CredentialFetcherService] against a real [RestClient] whose HTTP layer is replaced by a mock server, so the
 * request line, the headers and the error handling are exercised exactly as in production.
 */
class CredentialFetcherServiceTest {

  private lateinit var server: MockRestServiceServer
  private lateinit var service: CredentialFetcherService

  @BeforeEach
  fun setUp() {
    // Bind the mock server to the builder before the client is built, so every request goes to the mock.
    val builder = RestClient.builder()
    server = MockRestServiceServer.bindTo(builder).build()
    service = CredentialFetcherService(restClient = builder.build(), credentialsServerBaseUrl = "http://localhost:8083")
  }

  @Test
  fun `fetches a credential's data by name`() {
    // Given a server that knows the credential and expects the owner header
    server.expect(requestTo("http://localhost:8083/api/v1/credentials/my-aws-credential"))
      .andExpect(method(HttpMethod.GET))
      .andExpect(header("x-continuum-user-id", "owner-1"))
      .andRespond(
        withSuccess(
          """{"data":{"accessKeyId":"AKIA","secretAccessKey":"shh"}}""",
          MediaType.APPLICATION_JSON,
        ),
      )

    // When the credential is fetched
    val result = service.fetch(name = "my-aws-credential", ownerId = "owner-1")

    // Then the data map is returned and the expected request was sent
    assertEquals(mapOf("accessKeyId" to "AKIA", "secretAccessKey" to "shh"), result)
    server.verify()
  }

  @Test
  fun `returns null when the credential name is not found`() {
    server.expect(requestTo("http://localhost:8083/api/v1/credentials/does-not-exist"))
      .andRespond(withStatus(HttpStatus.NOT_FOUND))

    assertNull(service.fetch(name = "does-not-exist", ownerId = "owner-1"))
    server.verify()
  }

  @Test
  fun `returns null when the server fails`() {
    server.expect(requestTo("http://localhost:8083/api/v1/credentials/anything"))
      .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR))

    assertNull(service.fetch(name = "anything", ownerId = "owner-1"))
    server.verify()
  }

  @Test
  fun `returns null when the connection fails`() {
    // Given a server that drops the connection
    server.expect(requestTo("http://localhost:8083/api/v1/credentials/anything"))
      .andRespond { throw IOException("connection refused") }

    assertNull(service.fetch(name = "anything", ownerId = "owner-1"))
    server.verify()
  }

  @Test
  fun `returns null when the server returns an empty body`() {
    server.expect(requestTo("http://localhost:8083/api/v1/credentials/anything"))
      .andRespond(withSuccess())

    assertNull(service.fetch(name = "anything", ownerId = "owner-1"))
    server.verify()
  }

  @Test
  fun `returns null when the response body is malformed`() {
    server.expect(requestTo("http://localhost:8083/api/v1/credentials/anything"))
      .andRespond(withSuccess("not-json", MediaType.APPLICATION_JSON))

    assertNull(service.fetch(name = "anything", ownerId = "owner-1"))
    server.verify()
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "../admin",
      "../../api/v1/users",
      "a/b",
      "a?owner=other#f",
      "a b",
      "a\nb",
      "100%",
      "\$(id)",
      "x'); SELECT 1; --",
      "{name}",
    ],
  )
  fun `hostile names stay inside a single encoded path segment`(hostile: String) {
    // Given a server that records the URI it receives and answers with a credential
    var requestedUri: URI? = null
    server.expect { request -> requestedUri = request.uri }
      .andRespond(withSuccess("""{"data":{"k":"v"}}""", MediaType.APPLICATION_JSON))

    // When the credential with the hostile name is fetched
    val result = service.fetch(name = hostile, ownerId = "owner-1")

    // Then the name is one encoded path segment: host, port, query and fragment are untouched
    val uri = checkNotNull(requestedUri)
    assertEquals("localhost", uri.host)
    assertEquals(8083, uri.port)
    assertNull(uri.rawQuery)
    assertNull(uri.rawFragment)
    assertTrue(uri.rawPath.startsWith("/api/v1/credentials/"))
    val segment = uri.rawPath.removePrefix("/api/v1/credentials/")
    assertFalse(segment.contains("/"), "name must be a single segment: ${uri.rawPath}")
    assertEquals(hostile, URLDecoder.decode(segment.replace("+", "%2B"), Charsets.UTF_8))
    assertEquals(mapOf("k" to "v"), result)
  }

  @Test
  fun `traversal name is percent-encoded`() {
    assertEquals("/api/v1/credentials/..%2Fadmin", service.credentialUri(name = "../admin").rawPath)
  }

  @ParameterizedTest
  @ValueSource(strings = ["", " ", ".", ".."])
  fun `dot-segment and blank names are refused without a request`(name: String) {
    // When a refused name is fetched, then no request is sent (the mock has no expectation, so any request fails)
    assertNull(service.fetch(name = name, ownerId = "owner-1"))
    server.verify()
  }
}
