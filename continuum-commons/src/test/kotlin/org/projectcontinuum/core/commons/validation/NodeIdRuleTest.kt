package org.projectcontinuum.core.commons.validation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * The shared node id rule (letters, digits and underscores, 1 to 64 characters) and how a rejected id is shown in a
 * message, plus the workflow-validation issue built from it.
 */
class NodeIdRuleTest {

  @ParameterizedTest
  @ValueSource(strings = ["1", "2", "42", "n1", "Node_3", "_", "create_table", "A1b2C3", "0leading_digit"])
  fun `ids of letters, digits and underscores are valid, including the workbench's numeric ids`(nodeId: String) {
    // Given an id inside the allow-list, when it is checked, then it is valid
    assertTrue(NodeIdRule.isValid(nodeId = nodeId), nodeId)
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "", ".", "..", "a/b", "../escape", "a\\b", "a\u0000b", "a\u0001b", "a\tb", "a\nb", "node-2", "a.b", "trigger:1",
      "a b", " a", "ä", "\$error", "5f2c9a1e-0d4b-4a7e-9c3f-1b2a3c4d5e6f",
    ],
  )
  fun `ids with any other character, or empty, are invalid`(nodeId: String) {
    // Given an id with a separator, dot, control character, hyphen, colon, space or non-ASCII letter
    // When it is checked, then it is invalid
    assertFalse(NodeIdRule.isValid(nodeId = nodeId), nodeId)
  }

  @Test
  fun `the length limit is 64 characters`() {
    // Given ids of exactly the limit and one over it, then only the first is valid
    assertTrue(NodeIdRule.isValid(nodeId = "a".repeat(n = NodeIdRule.MAX_LENGTH)))
    assertFalse(NodeIdRule.isValid(nodeId = "a".repeat(n = NodeIdRule.MAX_LENGTH + 1)))
  }

  @Test
  fun `a null id is invalid`() {
    assertFalse(NodeIdRule.isValid(nodeId = null))
  }

  @Test
  fun `control characters are escaped when an id is shown in a message`() {
    // Given an id with a NUL and a line break, when it is made printable, then both are visible escapes
    assertEquals("a\\u0000b\\u000Ac", NodeIdRule.printable(nodeId = "a\u0000b\nc"))
  }

  @Test
  fun `a very long id is cut when it is shown in a message`() {
    // Given an id of 500 characters, when it is made printable, then at most 80 characters and an ellipsis remain
    val printed = NodeIdRule.printable(nodeId = "x".repeat(n = 500))
    assertEquals("x".repeat(n = 80) + "…", printed)
  }

  @Test
  fun `the key issue names the printable key, keeps the raw key as its node and states the rule`() {
    // Given a node key with a NUL character
    val issue = NodeKeyFormatRule.issue(key = "a\u0000b")

    // Then the message shows the escaped key and the pattern, and the issue points at the key as sent
    assertEquals("a\u0000b", issue?.node)
    assertTrue(issue!!.message.startsWith(prefix = "Node key 'a\\u0000b' is not a valid node id"), issue.message)
    assertTrue(issue.message.contains(other = NodeIdRule.PATTERN_TEXT), issue.message)
  }

  @Test
  fun `a valid key has no issue`() {
    assertNull(NodeKeyFormatRule.issue(key = "1"))
  }
}
