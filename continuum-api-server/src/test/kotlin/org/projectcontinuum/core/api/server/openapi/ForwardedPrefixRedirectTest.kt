package org.projectcontinuum.core.api.server.openapi

import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestConstructor.AutowireMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * Behind the gateway (Traefik strips `/api-server` and sends it as `X-Forwarded-Prefix`) the `/` redirect to Swagger UI
 * must keep that external prefix, otherwise the browser leaves the gateway route.
 */
@SpringBootTest(
  properties = [
    FullContextWithoutExternalSystems.MAIN_APPLICATION_YML,
    FullContextWithoutExternalSystems.H2_DATASOURCE,
    FullContextWithoutExternalSystems.H2_DRIVER,
    FullContextWithoutExternalSystems.H2_USER,
    FullContextWithoutExternalSystems.H2_PASSWORD,
    FullContextWithoutExternalSystems.H2_DIALECT,
    FullContextWithoutExternalSystems.NO_SCHEMA_INIT,
    FullContextWithoutExternalSystems.NO_MINIO_BUCKET_INIT,
    FullContextWithoutExternalSystems.TEMPORAL_TARGET,
  ],
)
@AutoConfigureMockMvc
@TestConstructor(autowireMode = AutowireMode.ALL)
class ForwardedPrefixRedirectTest(
  private val mockMvc: MockMvc,
) : FullContextWithoutExternalSystems() {

  @Test
  fun `the root redirect keeps the external prefix sent by the gateway`() {
    // Given a request to the root that the gateway forwarded with the stripped route prefix
    // When the root is requested
    // Then the redirect to Swagger UI starts with that prefix
    mockMvc.perform(get("/").header("X-Forwarded-Prefix", "/api-server"))
      .andExpect(status().is3xxRedirection)
      .andExpect(header().string("Location", containsString("/api-server/swagger-ui/index.html")))
  }
}
