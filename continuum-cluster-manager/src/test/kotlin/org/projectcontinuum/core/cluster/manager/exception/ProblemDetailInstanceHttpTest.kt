package org.projectcontinuum.core.cluster.manager.exception

import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * The documented `instance` of an error body is the request path. These tests go through the real MVC stack, so they
 * prove the interceptor is wired for errors raised by a controller and for errors raised before any handler runs.
 */
@SpringBootTest
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ProblemDetailInstanceHttpTest(
  private val mockMvc: MockMvc,
) {

  @Test
  fun `a workbench that does not exist reports its request path as the instance`() {
    // Given no workbench named "missing" for this user, when it is requested
    // Then the 404 carries the request path as instance
    mockMvc.perform(get("/api/v1/workbench/missing").header("x-continuum-user-id", "alice"))
      .andExpect(status().isNotFound)
      .andExpect(jsonPath("$.instance").value("/api/v1/workbench/missing"))
  }

  @Test
  fun `an unknown path reports its request path as the instance`() {
    // Given a path no handler serves, then the 404 raised before any handler still carries the path
    mockMvc.perform(get("/api/v1/no-such-endpoint"))
      .andExpect(status().isNotFound)
      .andExpect(jsonPath("$.instance").value("/api/v1/no-such-endpoint"))
  }

  @Test
  fun `an unsupported method reports its request path as the instance`() {
    // Given a path that does not accept PATCH, then the 405 carries the path
    mockMvc.perform(patch("/api/v1/workbench/analysis").header("x-continuum-user-id", "alice"))
      .andExpect(status().isMethodNotAllowed)
      .andExpect(jsonPath("$.instance").value("/api/v1/workbench/analysis"))
  }

  @Test
  fun `an unsupported content type reports its request path as the instance`() {
    // Given a create request sent as text/plain, then the 415 carries the path
    mockMvc.perform(
      post("/api/v1/workbench")
        .header("x-continuum-user-id", "alice")
        .contentType(MediaType.TEXT_PLAIN)
        .content("instanceName=analysis"),
    )
      .andExpect(status().isUnsupportedMediaType)
      .andExpect(jsonPath("$.instance").value("/api/v1/workbench"))
  }
}
