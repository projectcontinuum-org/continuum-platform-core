package org.projectcontinuum.core.credentials.controller

import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.context.TestConstructor
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/**
 * The whole credentials server against a real PostgreSQL server, for the one thing H2 cannot show: PostgreSQL `jsonb`
 * and `text` cannot store a NUL character (`\u0000`). A credential or a credential type whose JSON body carries one
 * used to pass validation and then fail the insert with a 500. Now it is a 400 problem detail before anything is
 * parsed or stored, and the database stays untouched.
 *
 * Skipped when no Docker is available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
@AutoConfigureMockMvc
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
class NulCharacterRequestBodyPostgresTest(
  private val mockMvc: MockMvc,
  private val jdbc: JdbcTemplate,
) {

  companion object {
    /** The user every request in this test acts for. */
    private const val USER_ID = "alice"

    @Container
    @JvmField
    val postgreSql = PostgreSQLContainer<Nothing>("postgres:16-alpine")

    /** Points the application at the container and runs the production `schema.sql` instead of the H2 one. */
    @JvmStatic
    @DynamicPropertySource
    fun postgresProperties(registry: DynamicPropertyRegistry) {
      registry.add("spring.datasource.url") { postgreSql.jdbcUrl }
      registry.add("spring.datasource.username") { postgreSql.username }
      registry.add("spring.datasource.password") { postgreSql.password }
      registry.add("spring.datasource.driver-class-name") { "org.postgresql.Driver" }
      registry.add("spring.sql.init.schema-locations") { "classpath:schema.sql" }
    }
  }

  /** Number of stored credentials of [USER_ID]. */
  private fun storedCredentialCount(): Int = jdbc.queryForObject(
    "SELECT COUNT(*) FROM credentials WHERE user_id = ?",
    Int::class.java,
    USER_ID,
  )!!

  /** Number of stored versions of the credential type [type]. */
  private fun storedTypeCount(type: String): Int = jdbc.queryForObject(
    "SELECT COUNT(*) FROM credential_types WHERE type = ?",
    Int::class.java,
    type,
  )!!

  /** Sends [json] as a create-credential body for [USER_ID]. */
  private fun postCredential(json: String) = mockMvc.perform(
    post("/api/v1/credentials")
      .header("x-continuum-user-id", USER_ID)
      .contentType(MediaType.APPLICATION_JSON)
      .content(json),
  )

  @Test
  fun `a NUL in a credential value is a 400 problem and nothing is stored`() {
    // Given a GENERIC credential whose secret value carries a NUL (the JSON escape a client sends)
    val before = storedCredentialCount()
    val body = """{"name":"nul-value","type":"GENERIC","typeVersion":"1.0.0","data":{"password":"pa\u0000ss"}}"""

    // When it is created, then the answer is a 400 problem naming the value's place, never echoing the NUL
    postCredential(json = body)
      .andExpect(status().isBadRequest)
      .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
      .andExpect(jsonPath("$.title").value("Invalid request body"))
      .andExpect(jsonPath("$.pointer").value("/data/password"))
      .andExpect(jsonPath("$.error").value(containsString("'/data/password'")))
      // Neither the raw NUL nor the secret value itself is echoed back
      .andExpect(content().string(not(containsString("\u0000"))))
      .andExpect(content().string(not(containsString("pa\\u0000ss"))))

    // And no credential row was written
    assertEquals(before, storedCredentialCount())
  }

  @Test
  fun `a NUL in a credential key is a 400 problem and nothing is stored`() {
    // Given a credential whose data key carries a NUL: keys are stored in plain text next to the ciphertext
    val before = storedCredentialCount()
    val body = """{"name":"nul-key","type":"GENERIC","typeVersion":"1.0.0","data":{"pass\u0000word":"secret"}}"""

    // When it is created, then the pointer shows the NUL as a visible escape
    postCredential(json = body)
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.pointer").value("/data/pass\\u0000word"))

    // And no credential row was written
    assertEquals(before, storedCredentialCount())
  }

  @Test
  fun `a NUL in an update is a 400 problem and the stored credential keeps its values`() {
    // Given a stored credential
    postCredential(json = """{"name":"to-update","type":"GENERIC","typeVersion":"1.0.0","data":{"k":"v"}}""")
      .andExpect(status().isCreated)

    // When its description is changed to a text with a NUL, then the update is refused
    mockMvc.perform(
      put("/api/v1/credentials/to-update")
        .header("x-continuum-user-id", USER_ID)
        .contentType(MediaType.APPLICATION_JSON)
        .content("""{"description":"line\u0000"}"""),
    )
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.pointer").value("/description"))

    // And the stored description is unchanged (it never had one)
    val description = jdbc.queryForObject(
      "SELECT description FROM credentials WHERE user_id = ? AND name = ?",
      String::class.java,
      USER_ID,
      "to-update",
    )
    assertEquals(null, description)
  }

  @Test
  fun `a NUL in a credential type schema is a 400 problem and no type is stored`() {
    // Given a credential type whose JSON Schema carries a NUL deep inside a property title
    val body = """{"type":"nul-schema","schema":{"type":"object","properties":{"host":{"type":"string","title":"Ho\u0000st"}}}}"""

    // When it is registered, then the answer is a 400 problem naming the place inside the schema
    mockMvc.perform(post("/api/v1/credential-types").contentType(MediaType.APPLICATION_JSON).content(body))
      .andExpect(status().isBadRequest)
      .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
      .andExpect(jsonPath("$.pointer").value("/schema/properties/host/title"))

    // And no type row was written
    assertEquals(0, storedTypeCount(type = "nul-schema"))
  }

  @Test
  fun `a NUL in a credential type UI schema is a 400 problem and no type is stored`() {
    // Given a credential type whose UI schema carries a NUL in a control's scope
    val body = """{"type":"nul-ui","uiSchema":{"type":"VerticalLayout","elements":[{"type":"Control","scope":"#/\u0000"}]}}"""

    // When it is registered, then the pointer names the element inside the UI schema
    mockMvc.perform(post("/api/v1/credential-types").contentType(MediaType.APPLICATION_JSON).content(body))
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.pointer").value("/uiSchema/elements/0/scope"))

    // And no type row was written
    assertEquals(0, storedTypeCount(type = "nul-ui"))
  }

  @Test
  fun `tab and line breaks in a credential value are still stored`() {
    // Given a value with other control characters that PostgreSQL can store
    val body = """{"name":"multi-line","type":"GENERIC","typeVersion":"1.0.0","data":{"key":"-----BEGIN-----\n\tabc\r\n"}}"""

    // When it is created, then it is accepted as before
    postCredential(json = body)
      .andExpect(status().isCreated)
      .andExpect(jsonPath("$.data.key").value("-----BEGIN-----\n\tabc\r\n"))
  }
}
