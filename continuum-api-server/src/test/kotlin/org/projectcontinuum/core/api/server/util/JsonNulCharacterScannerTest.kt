package org.projectcontinuum.core.api.server.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * Finding a NUL character anywhere in a JSON body: string values and object keys at any depth, reported as a
 * printable JSON pointer, and nothing reported for clean or malformed documents.
 */
class JsonNulCharacterScannerTest {

  /** The scanner works on raw bytes; the JSON texts below use the JSON escape `\u0000`, as a client sends it. */
  private fun scan(json: String): String? =
    JsonNulCharacterScanner.findFirstNul(json = json.toByteArray(charset = Charsets.UTF_8))

  @Test
  fun `a document without NUL has no finding`() {
    // Given ordinary text, including other escapes and a tab, then nothing is reported
    assertNull(scan(json = """{"version": 1, "name": "wf-1", "nodes": [{"id": "1", "data": {"text": "a\tb \u00e9"}}]}"""))
  }

  @Test
  fun `a NUL in a nested property value is reported with its pointer`() {
    // Given a NUL inside a node property, deep in the workflow
    val location = scan(json = """{"nodes": [{"id": "1", "data": {"properties": {"text": "a\u0000b"}}}]}""")

    // Then the pointer names that property
    assertEquals("/nodes/0/data/properties/text", location)
  }

  @Test
  fun `a NUL in the top-level workflow name is reported`() {
    assertEquals("/name", scan(json = """{"name": "wf\u0000", "nodes": []}"""))
  }

  @Test
  fun `a NUL in an edge id inside an array is reported`() {
    assertEquals("/edges/1/id", scan(json = """{"edges": [{"id": "ok"}, {"id": "e\u00001"}]}"""))
  }

  @Test
  fun `a NUL in a string inside a nested array is reported`() {
    assertEquals("/a/0/1", scan(json = """{"a": [["x", "y\u0000"]]}"""))
  }

  @Test
  fun `a NUL in an object key is reported, escaped, never as the raw character`() {
    // Given a property name that contains a NUL
    val location = scan(json = """{"properties": {"k\u0000ey": 1}}""")

    // Then the pointer names the key with the NUL written as an escape
    assertEquals("/properties/k\\u0000ey", location)
  }

  @Test
  fun `a body that is only a string with NUL is reported at the document root`() {
    assertEquals("", scan(json = "\"\\u0000\""))
  }

  @Test
  fun `malformed JSON has no finding, so the normal parse error answers it`() {
    assertNull(scan(json = """{"id": "a\u0000"""))
  }

  @Test
  fun `already decoded text is scanned the same way as raw bytes`() {
    // Given a document that was decoded from its declared charset (here with an e-acute) and holds a NUL escape
    val text = """{"nodes": [{"data": {"properties": {"text": "café a\u0000b"}}}]}"""

    // When the decoded text is scanned, then the NUL is found at the same pointer
    assertEquals("/nodes/0/data/properties/text", JsonNulCharacterScanner.findFirstNul(json = text))
  }

  @Test
  fun `already decoded text without NUL has no finding`() {
    assertNull(JsonNulCharacterScanner.findFirstNul(json = """{"text": "café"}"""))
  }
}
