package org.projectcontinuum.core.orchestration.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.springframework.test.util.ReflectionTestUtils

class RestClientConfigTest {

  private val config = RestClientConfig()

  @Test
  fun `the request factory carries a 30 second connect and read timeout`() {
    // given the config, when its request factory is built
    val factory = config.createRequestFactory()

    // then both timeouts are 30 seconds (they are private fields, so read them reflectively)
    assertEquals(30_000, ReflectionTestUtils.getField(factory, "connectTimeout"))
    assertEquals(30_000, ReflectionTestUtils.getField(factory, "readTimeout"))
  }

  @Test
  fun `the orchestration HTTP client bean is built`() {
    assertNotNull(config.orchestrationRestClient())
  }
}
