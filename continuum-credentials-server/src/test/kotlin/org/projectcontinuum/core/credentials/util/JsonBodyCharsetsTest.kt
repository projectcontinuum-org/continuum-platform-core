package org.projectcontinuum.core.credentials.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.http.MediaType
import java.nio.charset.Charset

/**
 * How a JSON body is turned into text for the NUL check: which charsets are read from the raw bytes (as the converter
 * does), strict decoding of the others, and recognising a `charset` parameter that names no usable charset.
 */
class JsonBodyCharsetsTest {

  @ParameterizedTest
  @ValueSource(strings = ["UTF-8", "UTF-16", "UTF-16BE", "UTF-16LE", "UTF-32", "UTF-32BE", "UTF-32LE", "US-ASCII"])
  fun `Unicode charsets and US-ASCII are read from the raw bytes, like the converter does`(charsetName: String) {
    // Given a charset the converter hands to Jackson's own encoding detection, then the check reads raw bytes too
    assertTrue(JsonBodyCharsets.isReadAsRawBytes(charset = Charset.forName(charsetName)))
  }

  @ParameterizedTest
  @ValueSource(strings = ["ISO-8859-1", "windows-1252", "ISO-8859-15", "Shift_JIS"])
  fun `other charsets are decoded first, like the converter does`(charsetName: String) {
    // Given a charset the converter decodes with a reader, then the check decodes with it as well
    assertFalse(JsonBodyCharsets.isReadAsRawBytes(charset = Charset.forName(charsetName)))
  }

  @Test
  fun `the default charset is UTF-8, as for a Content-Type without charset`() {
    assertEquals(Charsets.UTF_8, JsonBodyCharsets.DEFAULT_CHARSET)
  }

  @Test
  fun `a Latin-1 body is decoded to the text it stands for`() {
    // Given the Latin-1 bytes of a JSON string with an e-acute (byte 0xE9, which is not valid UTF-8)
    val body = "{\"text\":\"café\"}".toByteArray(charset = Charsets.ISO_8859_1)

    // When it is decoded with its declared charset, then the e-acute is read back
    assertEquals("{\"text\":\"café\"}", JsonBodyCharsets.decodeStrictly(body = body, charset = Charsets.ISO_8859_1))
  }

  @Test
  fun `bytes the declared charset does not define make the body undecodable`() {
    // Given byte 0x81, which windows-1252 leaves undefined, then decoding fails instead of guessing a character
    val body = byteArrayOf('"'.code.toByte(), 0x81.toByte(), '"'.code.toByte())
    assertNull(JsonBodyCharsets.decodeStrictly(body = body, charset = Charset.forName("windows-1252")))
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "application/json;charset=klingon",
      "application/json; charset=\"no-such-charset\"",
      "application/json;charset=",
      "application/json;CHARSET=bad name",
    ],
  )
  fun `a charset parameter that names no usable charset is recognised`(contentType: String) {
    assertTrue(JsonBodyCharsets.namesUnsupportedCharset(contentType = contentType))
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "application/json",
      "application/json;charset=UTF-8",
      "application/json; charset=\"ISO-8859-1\"",
      "application/json;charset=utf8",
      "application/json;charset=latin1",
      "text/plain",
    ],
  )
  fun `a missing or known charset is not treated as unsupported`(contentType: String) {
    // Given a JSON type without a charset or with a canonical or alias name, then the body is readable
    assertFalse(JsonBodyCharsets.namesUnsupportedCharset(contentType = contentType))
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "text/plain;charset=klingon",
      "application/xml;charset=klingon",
      "multipart/form-data; boundary=x; charset=klingon",
      "application/jsonx;charset=klingon",
    ],
  )
  fun `a bad charset on a non-JSON media type is left to the unsupported media type answer`(contentType: String) {
    // Given a media type the endpoints do not consume, then it is not taken for an unreadable JSON body
    assertFalse(JsonBodyCharsets.namesUnsupportedCharset(contentType = contentType))
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "APPLICATION/JSON;charset=klingon",
      " application/json ;charset=klingon",
      "application/problem+json;charset=klingon",
      "application/vnd.continuum+json; charset=klingon",
    ],
  )
  fun `a bad charset on any JSON media type is recognised, whatever the case and spacing`(contentType: String) {
    // Given application/json in any case or any +json type, then the bad charset is recognised
    assertTrue(JsonBodyCharsets.namesUnsupportedCharset(contentType = contentType))
  }

  @ParameterizedTest
  @CsvSource("utf8, UTF-8", "UTF8, UTF-8", "ascii, US-ASCII", "646, US-ASCII", "UTF_32, UTF-32", "UnicodeBig, UTF-16")
  fun `a Unicode charset alias is read from the raw bytes like its canonical name`(alias: String, canonical: String) {
    // Given an alias as it reaches the check (resolved the way a Content-Type parameter is resolved)
    val aliased = Charset.forName(alias)

    // Then it is the canonical charset, and it takes the raw-bytes path just like the canonical name
    assertEquals(canonical, aliased.name())
    assertTrue(JsonBodyCharsets.isReadAsRawBytes(charset = aliased))
    assertEquals(
      JsonBodyCharsets.isReadAsRawBytes(charset = Charset.forName(canonical)),
      JsonBodyCharsets.isReadAsRawBytes(charset = aliased),
    )
  }

  @ParameterizedTest
  @CsvSource("latin1, ISO-8859-1", "ISO8859_1, ISO-8859-1", "cp1252, windows-1252")
  fun `a non-Unicode charset alias is decoded like its canonical name`(alias: String, canonical: String) {
    // Given a non-Unicode alias as it reaches the check
    val aliased = Charset.forName(alias)

    // Then it is the canonical charset, it is decoded first, and it decodes a Latin-1 e-acute the same way
    assertEquals(canonical, aliased.name())
    assertFalse(JsonBodyCharsets.isReadAsRawBytes(charset = aliased))
    val body = byteArrayOf('"'.code.toByte(), 0xE9.toByte(), '"'.code.toByte())
    assertEquals(
      JsonBodyCharsets.decodeStrictly(body = body, charset = Charset.forName(canonical)),
      JsonBodyCharsets.decodeStrictly(body = body, charset = aliased),
    )
  }

  @Test
  fun `a charset alias in a Content-Type header resolves to the canonical charset`() {
    // Given the header parsing the advice relies on, then an alias parameter yields the canonical charset
    assertEquals(Charsets.UTF_8, MediaType.parseMediaType("application/json;charset=utf8").charset)
    assertEquals(Charsets.ISO_8859_1, MediaType.parseMediaType("application/json;charset=latin1").charset)
  }

  @Test
  fun `no Content-Type at all is not treated as an unsupported charset`() {
    assertFalse(JsonBodyCharsets.namesUnsupportedCharset(contentType = null))
  }
}
