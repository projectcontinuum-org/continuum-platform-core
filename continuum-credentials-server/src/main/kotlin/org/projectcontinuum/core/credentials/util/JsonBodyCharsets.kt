package org.projectcontinuum.core.credentials.util

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.IllegalCharsetNameException

/**
 * Decides how a JSON request body is turned into text, exactly the way Spring's Jackson message converter does it, so
 * the NUL check reads the same document the converter later binds.
 *
 * Why this exists: Spring's converter (`AbstractJacksonHttpMessageConverter.readJavaType`) honours the `charset`
 * parameter of `Content-Type`. For a Unicode charset (UTF-8, UTF-16, UTF-32 in any byte order, and US-ASCII, which it
 * reads as UTF-8) it hands the raw bytes to Jackson, which detects the encoding itself. For any other charset (for
 * example `ISO-8859-1` or `windows-1252`) it decodes the bytes with that charset first. A check that only looked at the
 * raw bytes would treat such a body as broken UTF-8 and let it pass, while the converter then decodes it and binds a
 * NUL. Without a `charset` parameter the converter uses UTF-8, so the default here is UTF-8 too.
 *
 * The api-server has the same helper; it is kept as a copy here so the two services can be released independently.
 *
 * Pure and stateless: safe to share between threads.
 */
object JsonBodyCharsets {

  /** The charset the converter assumes when `Content-Type` names none. */
  val DEFAULT_CHARSET: Charset = Charsets.UTF_8

  /**
   * Charset names for which the converter passes the raw bytes to Jackson's own encoding detection. The same list as
   * Spring's: the Java names of Jackson's encodings, plus `US-ASCII`, `UTF-16` and `UTF-32`.
   */
  private val BYTE_DETECTED_CHARSET_NAMES = setOf(
    "UTF-8",
    "UTF-16BE",
    "UTF-16LE",
    "UTF-32BE",
    "UTF-32LE",
    "US-ASCII",
    "UTF-16",
    "UTF-32",
  )

  /**
   * Whether a body declared with [charset] is read from its raw bytes (Jackson detects UTF-8, UTF-16 or UTF-32
   * itself), as opposed to being decoded with [charset] first.
   */
  fun isReadAsRawBytes(charset: Charset): Boolean = charset.name() in BYTE_DETECTED_CHARSET_NAMES

  /**
   * Whether the raw `Content-Type` header value [contentType] is a JSON media type (`application/json` or any
   * `+json` type) whose `charset` parameter names no charset this JVM supports (an unknown name such as
   * `charset=klingon`, or an illegal one).
   *
   * Spring cannot parse such a header, so it answers 415 before any body check runs; the exception handler uses this
   * to tell that case apart from other unparsable content types. Only a JSON type counts: the body would be readable
   * JSON if the charset were usable, so the client gets the refused-body 400. A non-JSON type (for example
   * `text/plain;charset=klingon`) would be refused as an unsupported media type anyway, so it keeps its 415.
   *
   * The header is split on `;` without honouring quotes. A `;` inside a quoted value of another parameter can only
   * make this miss a charset or see one that is not there, and either way the request is refused: Spring could not
   * parse the header in the first place.
   *
   * @param contentType the `Content-Type` header as sent, or null when there is none
   * @return true only when the media type is JSON and a charset parameter is present and unusable
   */
  fun namesUnsupportedCharset(contentType: String?): Boolean {
    // Split the header into the media type and its parameters, e.g. `application/json; charset="ISO-8859-1"`
    val parts = contentType?.split(';') ?: return false
    // Only a JSON media type turns a bad charset into the refused-body 400; any other type keeps its 415
    if (!isJsonMediaType(mediaType = parts.first())) {
      return false
    }
    // Find the charset parameter, if any
    val charsetName = parts
      .drop(n = 1)
      .map { parameter -> parameter.trim() }
      .firstOrNull { parameter -> parameter.startsWith(prefix = "charset=", ignoreCase = true) }
      ?.substringAfter(delimiter = '=')
      ?.trim()
      ?.trim('"')
      ?: return false
    // An empty, illegal or unknown name cannot be used to read the body
    return try {
      charsetName.isEmpty() || !Charset.isSupported(charsetName)
    } catch (_: IllegalCharsetNameException) {
      // An illegal charset name (for example one with spaces) is treated the same as an unsupported one.
      true
    }
  }

  /**
   * Whether the bare media type [mediaType] (the part of `Content-Type` before the first `;`) is
   * `application/json` or a `+json` type such as `application/problem+json`, ignoring case and surrounding spaces.
   * This is the same set of types the NUL check treats as JSON.
   */
  private fun isJsonMediaType(mediaType: String): Boolean {
    val normalized = mediaType.trim().lowercase()
    val isPlainJson = normalized == "application/json"
    val isJsonSuffixType = normalized.contains(char = '/') && normalized.endsWith(suffix = "+json")
    return isPlainJson || isJsonSuffixType
  }

  /**
   * [body] decoded with [charset], or null when the bytes are not valid in that charset.
   *
   * The decoding is strict: a byte sequence the charset does not define (for example `0x81` in `windows-1252`) makes
   * the whole body undecodable instead of being replaced by `U+FFFD`, as Spring's converter would do. Such a body is
   * refused, because what it means is unclear and the client must fix its charset.
   *
   * @param body the raw request body
   * @param charset the charset declared in `Content-Type`
   * @return the decoded text, or null when [body] cannot be decoded with [charset]
   */
  fun decodeStrictly(body: ByteArray, charset: Charset): String? {
    // Report malformed and unmappable input instead of silently replacing it
    val decoder = charset.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
      decoder.decode(ByteBuffer.wrap(body)).toString()
    } catch (_: CharacterCodingException) {
      // The bytes do not form text in the declared charset
      null
    }
  }
}
