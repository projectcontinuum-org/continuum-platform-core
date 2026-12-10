package org.projectcontinuum.core.credentials.controller

import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.verifyNoInteractions
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.credentials.model.CredentialTypeResponse
import org.projectcontinuum.core.credentials.service.CredentialService
import org.projectcontinuum.core.credentials.service.CredentialTypeService
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.http.MediaType
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant

/**
 * The web layer of both controllers refuses a JSON body with a NUL character before the service is called, with the
 * credentials server's problem shape (`detail`, the legacy `error`, plus `pointer`). Runs without Docker; the real
 * database effect is pinned by [NulCharacterRequestBodyPostgresTest].
 */
@Suppress("LargeClass")
@WebMvcTest(controllers = [CredentialController::class, CredentialTypeController::class])
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class NulCharacterRequestBodyAdviceTest(
  private val mockMvc: MockMvc,
  @MockitoBean private val credentialService: CredentialService,
  @MockitoBean private val credentialTypeService: CredentialTypeService,
) {

  /** The message the client gets for a NUL at [pointer]. */
  private fun expectedDetail(pointer: String): String = "The request body contains a NUL character (\\u0000) at '$pointer'. " +
    "NUL cannot be stored; remove it from every string value and object key."

  @Test
  fun `a NUL in a credential value on create is a 400 problem and the service is never called`() {
    // Given a create body whose secret value carries a NUL
    val body = """{"name":"aws","type":"GENERIC","typeVersion":"1.0.0","data":{"secret":"S3CRET\u0000VALUE"}}"""

    // When it is posted, then it is a 400 problem with the place in detail, error and pointer
    mockMvc.perform(
      post("/api/v1/credentials")
        .header("x-continuum-user-id", "alice")
        .contentType(MediaType.APPLICATION_JSON)
        .content(body),
    )
      .andExpect(status().isBadRequest)
      .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
      .andExpect(jsonPath("$.status").value(400))
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.detail").value(expectedDetail(pointer = "/data/secret")))
      .andExpect(jsonPath("$.error").value(expectedDetail(pointer = "/data/secret")))
      .andExpect(jsonPath("$.pointer").value("/data/secret"))
      // The secret value is never echoed back, neither raw nor escaped
      .andExpect(content().string(not(containsString("S3CRET"))))
      .andExpect(content().string(not(containsString("\u0000"))))

    // And nothing reached the service
    verifyNoInteractions(credentialService)
  }

  @Test
  fun `a NUL in the name on update is a 400 problem and the service is never called`() {
    // Given an update that renames the credential to a name with a NUL
    mockMvc.perform(
      put("/api/v1/credentials/aws")
        .header("x-continuum-user-id", "alice")
        .contentType(MediaType.APPLICATION_JSON)
        .content("""{"name":"aws\u0000"}"""),
    )
      // Then the body check answers before bean validation or the service
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.pointer").value("/name"))
      .andExpect(jsonPath("$.fieldErrors").doesNotExist())

    verify(mock = credentialService, mode = never()).updateCredential(userId = any(), name = any(), request = any())
  }

  @Test
  fun `a NUL in a credential type UI schema is a 400 problem and no type is created`() {
    // Given a type whose UI schema label carries a NUL
    val body = """{"type":"pg","uiSchema":{"type":"VerticalLayout","elements":[{"type":"Label","text":"x\u0000"}]}}"""

    // When it is registered, then the pointer names the label
    mockMvc.perform(post("/api/v1/credential-types").contentType(MediaType.APPLICATION_JSON).content(body))
      .andExpect(status().isBadRequest)
      .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
      .andExpect(jsonPath("$.pointer").value("/uiSchema/elements/0/text"))

    verifyNoInteractions(credentialTypeService)
  }

  @Test
  fun `a credential type without NUL still reaches the service`() {
    // Given a clean body, then the buffered body still binds and the type is created
    val now = Instant.parse("2026-01-01T00:00:00Z")
    whenever(methodCall = credentialTypeService.createType(request = any())).thenReturn(
      CredentialTypeResponse(
        type = "pg",
        schema = mapOf("type" to "object"),
        uiSchema = emptyMap(),
        version = "1.0.0",
        createdAt = now,
        updatedAt = now,
      ),
    )

    mockMvc.perform(
      post("/api/v1/credential-types")
        .contentType(MediaType.APPLICATION_JSON)
        .content("""{"type":"pg","schema":{"type":"object","description":"line\nbreak\ttab"}}"""),
    )
      .andExpect(status().isCreated)
      .andExpect(jsonPath("$.type").value("pg"))
  }

  @Test
  fun `malformed JSON with a NUL keeps the usual malformed-body problem`() {
    // Given a body cut off after a NUL escape, then the normal parse error answers, not the NUL check
    mockMvc.perform(
      post("/api/v1/credentials")
        .contentType(MediaType.APPLICATION_JSON)
        .content("""{"name":"a\u0000"""),
    )
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.pointer").doesNotExist())
      .andExpect(jsonPath("$.error").value("Failed to read request"))
  }

  /** The JSON fields of a valid credential type registration, with [description] inside its schema. */
  private fun credentialTypeBody(description: String): String = """{"type":"pg","schema":{"type":"object","description":"$description"}}"""

  /** A clean type registration, so the service answers 201 when a body reaches it. */
  private fun stubTypeCreation() {
    val now = Instant.parse("2026-01-01T00:00:00Z")
    whenever(methodCall = credentialTypeService.createType(request = any())).thenReturn(
      CredentialTypeResponse(
        type = "pg",
        schema = mapOf("type" to "object"),
        uiSchema = emptyMap(),
        version = "1.0.0",
        createdAt = now,
        updatedAt = now,
      ),
    )
  }

  @Test
  fun `a Latin-1 credential with a NUL is 400 although it is not valid UTF-8`() {
    // Given a create body declared as ISO-8859-1 with an e-acute in the description (byte 0xE9, broken UTF-8) and
    // the escape of a NUL in the secret, which the converter would decode as Latin-1 and bind
    val body = (
      """{"name":"aws","type":"GENERIC","typeVersion":"1.0.0","description":"café",""" +
        """"data":{"secret":"S3CRET\u0000VALUE"}}"""
      ).toByteArray(charset = Charsets.ISO_8859_1)

    // When it is posted with that charset, then the NUL check reads it in its declared charset and refuses it
    mockMvc.perform(
      post("/api/v1/credentials")
        .header("x-continuum-user-id", "alice")
        .contentType("application/json;charset=ISO-8859-1")
        .content(body),
    )
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.pointer").value("/data/secret"))
      .andExpect(content().string(not(containsString("S3CRET"))))

    // And nothing reached the service
    verifyNoInteractions(credentialService)
  }

  @Test
  fun `a valid Latin-1 credential type without NUL still reaches the service`() {
    // Given a type registration declared as ISO-8859-1 with an e-acute and no NUL
    stubTypeCreation()
    val body = credentialTypeBody(description = "café").toByteArray(charset = Charsets.ISO_8859_1)

    // When it is registered with that charset, then the body check lets it through and the type is created
    mockMvc.perform(post("/api/v1/credential-types").contentType("application/json;charset=ISO-8859-1").content(body))
      .andExpect(status().isCreated)
      .andExpect(jsonPath("$.type").value("pg"))
  }

  @Test
  fun `a body its declared charset cannot decode is 400 without echoing any content`() {
    // Given a create body declared as windows-1252 holding byte 0x81, which windows-1252 does not define, next to a
    // secret value
    val text = """{"name":"aws","type":"GENERIC","typeVersion":"1.0.0","data":{"secret":"XS3CRET"}}"""
    val body = text.toByteArray(charset = Charsets.UTF_8).also { bytes ->
      bytes[text.indexOf(string = "XS3CRET")] = 0x81.toByte()
    }

    // When it is posted, then it is the refused-body 400 without a pointer and without any of the secret
    mockMvc.perform(
      post("/api/v1/credentials")
        .header("x-continuum-user-id", "alice")
        .contentType("application/json;charset=windows-1252")
        .content(body),
    )
      .andExpect(status().isBadRequest)
      .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.detail", containsString("windows-1252")))
      .andExpect(jsonPath("$.error", containsString("windows-1252")))
      .andExpect(jsonPath("$.pointer").doesNotExist())
      .andExpect(content().string(not(containsString("S3CRET"))))

    verifyNoInteractions(credentialService)
  }

  @Test
  fun `a body that names an unknown charset is 400 with the refused-body problem, not 415`() {
    // Given a type registration whose Content-Type names a charset that does not exist
    mockMvc.perform(
      post("/api/v1/credential-types")
        .contentType("application/json;charset=klingon")
        .content(credentialTypeBody(description = "x")),
    )
      // Then it is the same 400 as an undecodable body, with the legacy error, and the made-up name is not echoed
      .andExpect(status().isBadRequest)
      .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.error").exists())
      .andExpect(content().string(not(containsString("klingon"))))

    verifyNoInteractions(credentialTypeService)
  }

  @Test
  fun `an unsupported media type is still 415`() {
    // Given a type registration sent as plain text, then Spring's 415 is unchanged by the charset handling
    mockMvc.perform(post("/api/v1/credential-types").contentType(MediaType.TEXT_PLAIN).content("x"))
      .andExpect(status().isUnsupportedMediaType)
  }

  @Test
  fun `a non-JSON media type with an unknown charset keeps its 415`() {
    // Given a type registration sent as plain text whose charset parameter names a charset that does not exist
    mockMvc.perform(post("/api/v1/credential-types").contentType("text/plain;charset=klingon").content("x"))
      // Then the media type itself is refused, as for any plain-text body
      .andExpect(status().isUnsupportedMediaType)

    verifyNoInteractions(credentialTypeService)
  }
}
