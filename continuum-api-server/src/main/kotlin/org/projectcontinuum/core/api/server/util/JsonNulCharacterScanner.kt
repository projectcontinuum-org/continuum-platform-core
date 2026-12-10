package org.projectcontinuum.core.api.server.util

import tools.jackson.core.JacksonException
import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.ObjectReadContext
import tools.jackson.core.json.JsonFactory
import java.util.Locale

/**
 * Finds the first NUL character (`U+0000`) in a JSON document, in any string value or object key at any depth.
 *
 * Why: the api-server stores request bodies (a started workflow, a schedule's workflow) in PostgreSQL `jsonb`
 * columns, and `jsonb` cannot hold `\u0000` (SQLState 22P05). Without this check such a body passes every other
 * validation and then fails the insert with a 500. JSON can only carry a NUL as the escape `\u0000` (a raw NUL byte
 * is not valid JSON and is already rejected by the parser), so the document is tokenized and every decoded string
 * and key is looked at, not the raw bytes.
 *
 * Pure and stateless: safe to share between threads.
 */
object JsonNulCharacterScanner {

  /** The NUL character PostgreSQL text and `jsonb` cannot store. */
  private const val NUL = '\u0000'

  /** The longest location echoed back, so a deeply nested or huge key cannot flood a response. */
  private const val MAX_LOCATION_LENGTH = 200

  /** One factory for every scan: creating parsers from it is thread-safe. */
  private val jsonFactory = JsonFactory()

  /**
   * The location of the first NUL in [json], or null when there is none.
   *
   * The location is a JSON pointer (RFC 6901, e.g. `/nodes/0/data/properties/text`; the empty pointer is the
   * document itself). Any control character in it, including the NUL of a key, is written as a `\uXXXX` escape, so
   * the location can be put into a response or a log line as is. A document that is not valid JSON returns null:
   * the normal body parsing reports that one with its own error.
   *
   * The bytes are read with Jackson's own encoding detection (UTF-8, UTF-16 or UTF-32), as the body converter reads
   * a body whose `Content-Type` declares no charset or a Unicode one.
   *
   * @param json the raw request body
   * @return the printable JSON pointer of the first string or key containing NUL, or null
   */
  fun findFirstNul(json: ByteArray): String? = scan(openParser = { jsonFactory.createParser(ObjectReadContext.empty(), json) })

  /**
   * The location of the first NUL in [json], text that was already decoded from the body's declared charset, or null
   * when there is none. The same rules as for the raw-bytes variant apply (see the other `findFirstNul`).
   *
   * @param json the request body as text
   * @return the printable JSON pointer of the first string or key containing NUL, or null
   */
  fun findFirstNul(json: String): String? = scan(openParser = { jsonFactory.createParser(ObjectReadContext.empty(), json) })

  /**
   * Walks every token of the parser [openParser] creates and returns the printable pointer of the first key or string
   * value holding NUL. Malformed JSON gives null.
   */
  private fun scan(openParser: () -> JsonParser): String? = try {
    openParser().use { parser -> scanTokens(parser = parser) }
  } catch (@Suppress("SwallowedException") malformed: JacksonException) {
    // Not valid JSON: leave it to the body converter, which answers with its usual 400. The scan is a
    // pre-check only, so the malformed-JSON path is intentionally silent here.
    null
  }

  /**
   * Walks every token of [parser] and returns the printable pointer of the first key or string value holding NUL,
   * or null if none is found.
   */
  private fun scanTokens(parser: JsonParser): String? {
    // Walk every token; only keys and string values can carry text
    var token = parser.nextToken()
    while (token != null) {
      val text = when (token) {
        JsonToken.PROPERTY_NAME -> parser.currentName()
        JsonToken.VALUE_STRING -> parser.getString()
        else -> null
      }
      if (text != null && text.indexOf(char = NUL) >= 0) {
        // The pointer of the current token names the key itself, or the value's place
        return printable(location = parser.streamReadContext().pathAsPointer().toString())
      }
      token = parser.nextToken()
    }
    return null
  }

  /** [location] with control characters escaped and cut to [MAX_LOCATION_LENGTH] characters. */
  private fun printable(location: String): String {
    // Cut first, so the escapes never push the text far beyond the limit
    val isTooLong = location.length > MAX_LOCATION_LENGTH
    val shortened = if (isTooLong) location.take(n = MAX_LOCATION_LENGTH) + "…" else location
    // Make every control character visible
    return buildString {
      shortened.forEach { character ->
        if (character.isISOControl()) {
          append("\\u").append(String.format(Locale.ROOT, "%04X", character.code))
        } else {
          append(character)
        }
      }
    }
  }
}
