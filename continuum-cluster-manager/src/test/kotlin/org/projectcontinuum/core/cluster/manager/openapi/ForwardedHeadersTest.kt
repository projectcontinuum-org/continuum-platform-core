package org.projectcontinuum.core.cluster.manager.openapi

import io.fabric8.kubernetes.client.KubernetesClient
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.cluster.manager.service.WorkbenchService
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * Forwarded headers through the real filter chain: honoured for redirects (`X-Forwarded-Prefix`), but passed through
 * untouched to the Traefik ForwardAuth endpoint, which reads `X-Forwarded-Host` itself.
 */
@SpringBootTest(
  properties = [
    OpenApiSpecTest.MAIN_APPLICATION_YML,
    "spring.datasource.url=jdbc:h2:mem:testdb;DB_CLOSE_DELAY=-1;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
    "spring.datasource.driver-class-name=org.h2.Driver",
    "spring.datasource.username=sa",
    "spring.datasource.password=",
    "spring.sql.init.schema-locations=classpath:schema-h2.sql",
  ],
)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ForwardedHeadersTest(
  private val mockMvc: MockMvc,
  // Mocked so the real WorkbenchService (which needs Kubernetes and Postgres) is not instantiated.
  @Suppress("UnusedPrivateProperty")
  @MockitoBean
  private val kubernetesClient: KubernetesClient,
  @MockitoBean
  private val workbenchService: WorkbenchService,
) {

  @Test
  fun `authorize still receives X-Forwarded-Host and allows the owner`() {
    whenever(workbenchService.authorizeAccess(eq("alice"), eq("wb-1.continuum.example.com"))).thenReturn(true)

    mockMvc.perform(
      get("/api/v1/workbench/authorize")
        .header("x-continuum-user-id", "alice")
        .header("X-Forwarded-Host", "wb-1.continuum.example.com")
        .header("X-Forwarded-Prefix", "/cluster-manager")
        .header("X-Forwarded-Proto", "https"),
    ).andExpect(status().isOk)

    verify(workbenchService).authorizeAccess(eq("alice"), eq("wb-1.continuum.example.com"))
  }

  @Test
  fun `authorize answers whatever Accept the browser sent through ForwardAuth`() {
    // Traefik ForwardAuth forwards the original request's headers, so a page load arrives with Accept: text/html.
    whenever(workbenchService.authorizeAccess(eq("alice"), eq("wb-1.continuum.example.com"))).thenReturn(true)

    mockMvc.perform(
      get("/api/v1/workbench/authorize")
        .header("x-continuum-user-id", "alice")
        .header("X-Forwarded-Host", "wb-1.continuum.example.com")
        .accept(MediaType.TEXT_HTML),
    ).andExpect(status().isOk)
  }

  @Test
  fun `authorize denies another user with 403`() {
    whenever(workbenchService.authorizeAccess(eq("mallory"), eq("wb-1.continuum.example.com"))).thenReturn(false)

    mockMvc.perform(
      get("/api/v1/workbench/authorize")
        .header("x-continuum-user-id", "mallory")
        .header("X-Forwarded-Host", "wb-1.continuum.example.com"),
    ).andExpect(status().isForbidden)
  }

  @Test
  fun `authorize without X-Forwarded-Host is a 400 problem naming the header`() {
    mockMvc.perform(get("/api/v1/workbench/authorize").header("x-continuum-user-id", "alice"))
      .andExpect(status().isBadRequest)
      .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
      .andExpect(jsonPath("$.error").value(containsString("X-Forwarded-Host")))
  }

  @Test
  fun `the root redirect keeps the external prefix`() {
    mockMvc.perform(get("/").header("X-Forwarded-Prefix", "/cluster-manager"))
      .andExpect(status().is3xxRedirection)
      .andExpect(header().string("Location", containsString("/cluster-manager/ui/")))
  }

  @Test
  fun `X-Forwarded host proto and prefix are honoured outside authorize`() {
    // given a request that carries the X-Forwarded-* headers set by the reverse proxy
    // when the root redirect is built
    // then the Location header uses the external scheme, host and prefix
    mockMvc.perform(
      get("/")
        .header("X-Forwarded-Host", "continuum.example.com")
        .header("X-Forwarded-Proto", "https")
        .header("X-Forwarded-Prefix", "/cluster-manager"),
    )
      .andExpect(status().is3xxRedirection)
      .andExpect(header().string("Location", containsString("https://continuum.example.com/cluster-manager/ui/")))
  }

  @Test
  fun `the standard Forwarded header is ignored`() {
    // given a request that carries only the standard Forwarded header
    // when the root redirect is built
    // then the host and scheme from that header are not used
    mockMvc.perform(get("/").header("Forwarded", "host=evil.example.com;proto=https"))
      .andExpect(status().is3xxRedirection)
      .andExpect(header().string("Location", not(containsString("evil.example.com"))))
  }
}
