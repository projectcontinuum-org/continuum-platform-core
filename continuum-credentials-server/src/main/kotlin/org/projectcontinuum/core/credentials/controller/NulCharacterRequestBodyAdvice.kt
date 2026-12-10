package org.projectcontinuum.core.credentials.controller

import org.projectcontinuum.core.credentials.exception.NulCharacterInBodyException
import org.projectcontinuum.core.credentials.exception.UndecodableRequestBodyException
import org.projectcontinuum.core.credentials.util.JsonBodyCharsets
import org.projectcontinuum.core.credentials.util.JsonNulCharacterScanner
import org.springframework.core.MethodParameter
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpInputMessage
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.web.bind.annotation.ControllerAdvice
import org.springframework.web.servlet.mvc.method.annotation.RequestBodyAdviceAdapter
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.reflect.Type

/**
 * Refuses every JSON `@RequestBody` of the credentials server that contains a NUL character (`\u0000`) anywhere: in a
 * credential data key or value, the name, the description, or anywhere inside a credential type's schema or UI schema.
 *
 * Why one central check: PostgreSQL `jsonb` and `varchar` cannot hold a NUL, so such a body used to pass validation
 * and then fail the insert with a 500; a NUL in a credential value was even stored (encrypted) and handed back to the
 * node that uses it. Checking before Jackson binds the body covers every field, also ones added later. The answer is
 * a 400 problem detail naming where the NUL is (see [NulCharacterInBodyException]); nothing is bound, encrypted or
 * saved.
 *
 * The body is read the way the converter reads it (see [JsonBodyCharsets]): without a charset or with a Unicode one,
 * from the raw bytes; with any other declared charset (for example `ISO-8859-1`), decoded with that charset first.
 * Otherwise a body sent as Latin-1 would look like broken UTF-8 to the check and slip past it, while the converter
 * decodes it and binds the NUL. A body the declared charset cannot decode is refused with
 * [UndecodableRequestBodyException].
 *
 * Only JSON bodies (`application/json` or `+json`) are read; others pass through unchanged. The body is read into
 * memory once and handed on as a fresh stream, so the converter still sees it exactly as sent.
 *
 * The api-server has the same advice; see [JsonNulCharacterScanner] for why it is a copy.
 */
@ControllerAdvice
class NulCharacterRequestBodyAdvice : RequestBodyAdviceAdapter() {

  /** Applies to every `@RequestBody`; the content type decides in [beforeBodyRead]. */
  override fun supports(
    methodParameter: MethodParameter,
    targetType: Type,
    converterType: Class<out HttpMessageConverter<*>>,
  ): Boolean = true

  /**
   * Reads the JSON body, throws [NulCharacterInBodyException] when it holds a NUL or
   * [UndecodableRequestBodyException] when its declared charset cannot decode it, and otherwise returns the same
   * bytes for the converter.
   */
  override fun beforeBodyRead(
    inputMessage: HttpInputMessage,
    parameter: MethodParameter,
    targetType: Type,
    converterType: Class<out HttpMessageConverter<*>>,
  ): HttpInputMessage {
    // Leave non-JSON bodies alone: only JSON is bound into what this service stores
    val contentType = inputMessage.headers.contentType
    if (!isJson(contentType = contentType)) {
      return inputMessage
    }
    // Buffer the body once; the scanner and the converter both need it
    val body = inputMessage.body.readAllBytes()
    // Refuse a NUL anywhere before the body is bound, reading the body in its declared charset
    findFirstNul(body = body, contentType = contentType)?.let { location ->
      throw NulCharacterInBodyException(location = location)
    }
    return BufferedInputMessage(headers = inputMessage.headers, bytes = body)
  }

  /**
   * The printable pointer of the first NUL in [body], read with the charset of [contentType] the same way the
   * converter reads it, or null when there is none.
   *
   * @throws UndecodableRequestBodyException when the declared charset cannot decode [body]
   */
  private fun findFirstNul(body: ByteArray, contentType: MediaType?): String? {
    // No charset parameter: the converter reads UTF-8 (with Jackson's detection of UTF-16/32)
    val charset = contentType?.charset ?: JsonBodyCharsets.DEFAULT_CHARSET
    // Unicode charsets: the converter hands the raw bytes to Jackson, so scan the same bytes
    if (JsonBodyCharsets.isReadAsRawBytes(charset = charset)) {
      return JsonNulCharacterScanner.findFirstNul(json = body)
    }
    // Any other charset: the converter decodes first, so scan the decoded text; refuse bytes it cannot decode
    val text = JsonBodyCharsets.decodeStrictly(body = body, charset = charset)
      ?: throw UndecodableRequestBodyException(charset = charset)
    return JsonNulCharacterScanner.findFirstNul(json = text)
  }

  /** Whether [contentType] is JSON (`application/json` or any `+json` type). A missing type is treated as JSON. */
  private fun isJson(contentType: MediaType?): Boolean {
    if (contentType == null) return true
    return MediaType.APPLICATION_JSON.isCompatibleWith(contentType) || contentType.subtype.endsWith(suffix = "+json")
  }

  /** The already-read body, handed to the converter with the original headers. */
  private class BufferedInputMessage(
    private val headers: HttpHeaders,
    private val bytes: ByteArray,
  ) : HttpInputMessage {
    override fun getHeaders(): HttpHeaders = headers
    override fun getBody(): InputStream = ByteArrayInputStream(bytes)
  }
}
