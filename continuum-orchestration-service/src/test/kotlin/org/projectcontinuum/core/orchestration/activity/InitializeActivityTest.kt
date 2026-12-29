package org.projectcontinuum.core.orchestration.activity

import io.temporal.failure.ApplicationFailure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.test.web.client.MockRestServiceServer
import org.springframework.test.web.client.match.MockRestRequestMatchers.content
import org.springframework.test.web.client.match.MockRestRequestMatchers.header
import org.springframework.test.web.client.match.MockRestRequestMatchers.method
import org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo
import org.springframework.test.web.client.response.MockRestResponseCreators.withStatus
import org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess
import org.springframework.web.client.RestClient
import java.io.IOException

/**
 * Runs [InitializeActivity] against a real [RestClient] whose HTTP layer is a mock server, so the request shape, the
 * JSON conversion and the mapping of HTTP errors to Temporal failures are all exercised.
 */
class InitializeActivityTest {

  private val endpoint = "http://api-server:8080/api/v1/node-explorer/nodes/task-queues"
  private lateinit var server: MockRestServiceServer
  private lateinit var activity: InitializeActivity

  @BeforeEach
  fun setUp() {
    // Bind the mock server to the builder before the client is built, so every request goes to the mock.
    val builder = RestClient.builder()
    server = MockRestServiceServer.bindTo(builder).build()
    activity = InitializeActivity(restClient = builder.build(), apiServerBaseUrl = "http://api-server:8080")
  }

  @Test
  fun `posts the node ids as JSON and maps the response`() {
    // Given an API server that answers with one task queue
    server.expect(requestTo(endpoint))
      .andExpect(method(HttpMethod.POST))
      .andExpect(header("Content-Type", MediaType.APPLICATION_JSON_VALUE))
      .andExpect(content().json("""["node-a"]"""))
      .andRespond(withSuccess("""{"node-a":"queue-a"}""", MediaType.APPLICATION_JSON))

    // When the task queues are requested
    val result = activity.getNodeTaskQueue(nodeIds = setOf("node-a"))

    // Then the response is decoded into a map and the request was a JSON POST
    assertEquals(mapOf("node-a" to "queue-a"), result)
    server.verify()
  }

  @Test
  fun `an empty node set does not call the server`() {
    assertEquals(emptyMap<String, String>(), activity.getNodeTaskQueue(nodeIds = emptySet()))
    server.verify()
  }

  @Test
  fun `an empty response body is treated as no task queues and asks for a retry`() {
    server.expect(requestTo(endpoint)).andRespond(withSuccess())

    val failure = assertThrows<ApplicationFailure> { activity.getNodeTaskQueue(nodeIds = setOf("node-a")) }

    assertEquals("MissingTaskQueues", failure.type)
  }

  @Test
  fun `a 404 response becomes an ApiServerFailure`() {
    server.expect(requestTo(endpoint)).andRespond(withStatus(HttpStatus.NOT_FOUND))

    val failure = assertThrows<ApplicationFailure> { activity.getNodeTaskQueue(nodeIds = setOf("node-a")) }

    assertEquals("ApiServerFailure", failure.type)
  }

  @Test
  fun `a 500 response becomes an ApiServerFailure`() {
    server.expect(requestTo(endpoint)).andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR))

    val failure = assertThrows<ApplicationFailure> { activity.getNodeTaskQueue(nodeIds = setOf("node-a")) }

    assertEquals("ApiServerFailure", failure.type)
  }

  @Test
  fun `a connection error becomes an ApiServerFailure`() {
    server.expect(requestTo(endpoint)).andRespond { throw IOException("connection refused") }

    val failure = assertThrows<ApplicationFailure> { activity.getNodeTaskQueue(nodeIds = setOf("node-a")) }

    assertEquals("ApiServerFailure", failure.type)
  }
}
