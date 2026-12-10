package org.projectcontinuum.core.api.server.exception

/**
 * A JSON request body contains a NUL character (`\u0000`) in a string value or an object key. PostgreSQL text and
 * `jsonb` cannot store it, so the body is refused before it is bound, validated, saved or sent to Temporal.
 * [ApiExceptionHandler] maps it to a 400 `ProblemDetail` titled "Invalid request body".
 *
 * @param location the printable JSON pointer of the first offending string or key (never the raw NUL)
 */
class NulCharacterInBodyException(val location: String) :
  InvalidRequestException(
    message = "The request body contains a NUL character (\\u0000) at '${location.ifEmpty { "/" }}'. " +
      "NUL cannot be stored; remove it from every string value and object key.",
  )
