package org.projectcontinuum.core.api.server.repository

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.projectcontinuum.core.api.server.exception.InvalidRequestException
import kotlin.test.assertTrue

/**
 * The id rules of the node output address. Every id ends up as a path segment of a cache file and an S3 key, so
 * anything that could leave its folder or break out of a path is a 400; the workflow id also accepts the `:` of a
 * scheduled run's id.
 */
class NodeOutputIdRulesTest {

  @ParameterizedTest
  @ValueSource(
    strings = [
      "a/b",
      "../etc",
      "a..b",
      "..",
      ".",
      "a b",
      "'",
      "x\"y",
      "a\\b",
      "",
    ],
  )
  fun `a workflow id that could leave its folder or break a path is rejected`(hostile: String) {
    // Given a hostile workflow id, when it is validated, then it is a client error
    assertThrows<InvalidRequestException> { NodeOutputIdRules.validateWorkflowId(value = hostile) }
  }

  @Test
  fun `a workflow id longer than 255 characters is rejected`() {
    // Given an id of 256 allowed characters
    val tooLong = "a".repeat(n = 256)

    // Then it is rejected, while 255 characters are still fine
    assertThrows<InvalidRequestException> { NodeOutputIdRules.validateWorkflowId(value = tooLong) }
    assertDoesNotThrow { NodeOutputIdRules.validateWorkflowId(value = "a".repeat(n = 255)) }
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10",
      "1d0f3c52-7a3b-4c8e-9d4f-2b6a8e1f0c3d-2026-11-22T01:00:00Z",
      "wf_1.v2",
    ],
  )
  fun `a UUID or a scheduled run's id with colons is an accepted workflow id`(workflowId: String) {
    // Given the id shapes the platform creates (a UUID, or a schedule id plus an RFC 3339 time), they pass
    assertDoesNotThrow { NodeOutputIdRules.validateWorkflowId(value = workflowId) }
  }

  @Test
  fun `node and output ids still reject a colon`() {
    // Given an id with a colon in the node or output position, then it is rejected: only the workflow id needs it
    assertThrows<InvalidRequestException> { NodeOutputIdRules.validatePathId(name = "nodeId", value = "node:1") }
    assertThrows<InvalidRequestException> { NodeOutputIdRules.validatePathId(name = "outputId", value = "data:x") }
  }

  @ParameterizedTest
  @ValueSource(strings = ["a/b", "..", ".", "a b", "'", "", "a..b"])
  fun `node and output ids that could leave their folder are rejected`(hostile: String) {
    assertThrows<InvalidRequestException> { NodeOutputIdRules.validatePathId(name = "nodeId", value = hostile) }
  }

  @Test
  fun `the error names the parameter and the rule`() {
    // When a bad workflow id is rejected, then the message tells the client which id and which rule
    val failure = assertThrows<InvalidRequestException> { NodeOutputIdRules.validateWorkflowId(value = "a/b") }

    val message = failure.message.orEmpty()
    assertTrue(actual = message.startsWith(prefix = "Invalid workflowId"), message = message)
    assertTrue(actual = message.contains(other = NodeOutputIdRules.WORKFLOW_ID_PATTERN.pattern), message = message)
  }
}
