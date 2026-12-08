package org.projectcontinuum.core.orchestration.workflow.partial

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Tests the failure a rejected partial request ends the run with. */
class InvalidPartialRequestTest {

  @Test
  fun `the rejection is a non-retryable failure of the fixed type`() {
    // Given two violations, when the failure is built
    val failure = InvalidPartialRequest.failure(violations = listOf("first problem", "second problem"))

    // Then it has the fixed type, is not retried and joins the violations into its message
    assertEquals(expected = "INVALID_PARTIAL_REQUEST", actual = failure.type)
    assertTrue(actual = failure.isNonRetryable)
    assertEquals(expected = "first problem; second problem", actual = failure.originalMessage)
  }
}
