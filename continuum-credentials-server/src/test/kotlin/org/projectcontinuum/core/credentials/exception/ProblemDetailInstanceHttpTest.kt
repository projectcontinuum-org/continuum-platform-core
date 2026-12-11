package org.projectcontinuum.core.credentials.exception

import org.junit.jupiter.api.Test
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.credentials.controller.CredentialController
import org.projectcontinuum.core.credentials.service.CredentialService
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.http.MediaType
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.bean.override.mockito.MockitoBean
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
@WebMvcTest(CredentialController::class)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class ProblemDetailInstanceHttpTest(
  private val mockMvc: MockMvc,
  @MockitoBean private val credentialService: CredentialService,
) {

  @Test
  fun `a credential that does not exist reports its request path as the instance`() {
    // Given the service reports the credential as missing
    whenever(credentialService.getCredential(eq("alice"), eq("missing")))
      .thenThrow(CredentialNotFoundException("Credential 'missing' not found for user 'alice'"))

    // When it is requested, then the 404 carries the request path as instance
    mockMvc.perform(get("/api/v1/credentials/missing").header("x-continuum-user-id", "alice"))
      .andExpect(status().isNotFound)
      .andExpect(jsonPath("$.instance").value("/api/v1/credentials/missing"))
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
    mockMvc.perform(patch("/api/v1/credentials").header("x-continuum-user-id", "alice"))
      .andExpect(status().isMethodNotAllowed)
      .andExpect(jsonPath("$.instance").value("/api/v1/credentials"))
  }

  @Test
  fun `an unsupported content type reports its request path as the instance`() {
    // Given a create request sent as text/plain, then the 415 carries the path
    mockMvc.perform(
      post("/api/v1/credentials")
        .header("x-continuum-user-id", "alice")
        .contentType(MediaType.TEXT_PLAIN)
        .content("name=x"),
    )
      .andExpect(status().isUnsupportedMediaType)
      .andExpect(jsonPath("$.instance").value("/api/v1/credentials"))
  }
}
