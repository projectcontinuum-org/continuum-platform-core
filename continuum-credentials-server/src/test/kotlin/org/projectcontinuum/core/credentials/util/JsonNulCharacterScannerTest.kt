package org.projectcontinuum.core.credentials.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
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
  fun `a credential without NUL has no finding`() {
    // Given ordinary values, including a PEM-style key with tab and line breaks, then nothing is reported
    val json = """{"name":"aws","data":{"key":"-----BEGIN-----\n\tabc\r\n","region":"eu \u00e9"}}"""
    assertNull(scan(json = json))
  }

  @Test
  fun `a NUL in a credential value is reported with its pointer`() {
    assertEquals("/data/password", scan(json = """{"data": {"user": "a", "password": "pa\u0000ss"}}"""))
  }

  @Test
  fun `a NUL in a credential data key is reported, escaped, never as the raw character`() {
    // Given a data key that contains a NUL
    val location = scan(json = """{"data": {"pass\u0000word": "x"}}""")

    // Then the pointer names the key with the NUL written as an escape
    assertEquals("/data/pass\\u0000word", location)
  }

  @Test
  fun `a NUL deep inside a credential type schema is reported`() {
    val json = """{"schema": {"properties": {"host": {"type": "string", "title": "Ho\u0000st"}}}}"""
    assertEquals("/schema/properties/host/title", scan(json = json))
  }

  @Test
  fun `a NUL in a UI schema array element is reported`() {
    val json = """{"uiSchema": {"elements": [{"scope": "#/a"}, {"scope": "#/\u0000"}]}}"""
    assertEquals("/uiSchema/elements/1/scope", scan(json = json))
  }

  @Test
  fun `a NUL in a string of a schema enum array is reported`() {
    assertEquals("/schema/enum/1", scan(json = """{"schema": {"enum": ["a", "b\u0000"]}}"""))
  }

  @Test
  fun `a body that is only a string with NUL is reported at the document root`() {
    assertEquals("", scan(json = "\"\\u0000\""))
  }

  @Test
  fun `a very long key is cut so the location stays short`() {
    // Given a key of 500 characters that ends in a NUL
    val longKey = "k".repeat(n = 500)
    val location = scan(json = """{"$longKey\u0000": 1}""")!!

    // Then the reported pointer is cut at the limit and marked as cut
    assertTrue(location.length <= 202, "location has ${location.length} characters")
    assertTrue(location.endsWith(suffix = "…"))
  }

  @Test
  fun `malformed JSON has no finding, so the normal parse error answers it`() {
    assertNull(scan(json = """{"data": {"password": "a\u0000"""))
  }

  @Test
  fun `already decoded text is scanned the same way as raw bytes`() {
    // Given a document that was decoded from its declared charset (here with an e-acute) and holds a NUL escape
    val text = """{"data": {"password": "café a\u0000b"}}"""

    // When the decoded text is scanned, then the NUL is found at the same pointer
    assertEquals("/data/password", JsonNulCharacterScanner.findFirstNul(json = text))
  }

  @Test
  fun `already decoded text without NUL has no finding`() {
    assertNull(JsonNulCharacterScanner.findFirstNul(json = """{"text": "café"}"""))
  }
}
