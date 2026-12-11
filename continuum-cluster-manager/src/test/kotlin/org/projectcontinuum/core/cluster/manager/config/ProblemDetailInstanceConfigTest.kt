package org.projectcontinuum.core.cluster.manager.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.http.server.ServletServerHttpRequest
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.ErrorResponse
import org.springframework.web.ErrorResponseException
import java.net.URI

class ProblemDetailInstanceConfigTest {

  private val interceptor = ProblemDetailInstanceInterceptor()

  private fun requestFor(path: String, query: String? = null): ServletServerHttpRequest {
    val servletRequest = MockHttpServletRequest("GET", path)
    servletRequest.queryString = query
    return ServletServerHttpRequest(servletRequest)
  }

  private fun errorResponse(detail: ProblemDetail): ErrorResponse = ErrorResponseException(HttpStatus.NOT_FOUND, detail, null)

  @Test
  fun `the request path becomes the instance when the handler set none`() {
    // Given a problem detail without an instance
    val detail = ProblemDetail.forStatus(HttpStatus.NOT_FOUND)

    // When the interceptor handles it for a request
    interceptor.handleError(detail, errorResponse(detail = detail), requestFor(path = "/api/v1/node-explorer/nodes/org.test.Missing"))

    // Then the instance is the request path
    assertEquals(URI.create("/api/v1/node-explorer/nodes/org.test.Missing"), detail.instance)
  }

  @Test
  fun `an instance chosen by the handler is not overwritten`() {
    // Given a problem detail that already names its instance
    val detail = ProblemDetail.forStatus(HttpStatus.NOT_FOUND)
    detail.instance = URI.create("/custom/instance")

    // When the interceptor handles it
    interceptor.handleError(detail, errorResponse(detail = detail), requestFor(path = "/api/v1/other"))

    // Then the handler's instance is kept
    assertEquals(URI.create("/custom/instance"), detail.instance)
  }

  @Test
  fun `the query string is not part of the instance`() {
    // Given a request with a query string
    val detail = ProblemDetail.forStatus(HttpStatus.BAD_REQUEST)

    // When the interceptor handles it
    interceptor.handleError(detail, errorResponse(detail = detail), requestFor(path = "/api/v1/workflow", query = "filter=secret"))

    // Then only the path is reported
    assertEquals(URI.create("/api/v1/workflow"), detail.instance)
  }

  @Test
  fun `without a request the problem detail is left untouched`() {
    // Given a problem detail and no request
    val detail = ProblemDetail.forStatus(HttpStatus.NOT_FOUND)

    // When the interceptor handles it
    interceptor.handleError(detail, errorResponse(detail = detail))

    // Then no instance is invented
    assertNull(detail.instance)
  }

  @Test
  fun `the configurer registers the interceptor`() {
    // Given an empty interceptor list
    val interceptors = mutableListOf<ErrorResponse.Interceptor>()

    // When the configurer contributes to it
    ProblemDetailInstanceConfig().addErrorResponseInterceptors(interceptors = interceptors)

    // Then the instance interceptor is registered
    assertTrue(interceptors.single() is ProblemDetailInstanceInterceptor)
  }
}
