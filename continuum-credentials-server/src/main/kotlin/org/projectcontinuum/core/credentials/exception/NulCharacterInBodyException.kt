package org.projectcontinuum.core.credentials.exception

/**
 * A JSON request body contains a NUL character (`\u0000`) in a string value or an object key. PostgreSQL text and
 * `jsonb` cannot store it, so the body is refused before it is bound, validated, encrypted or saved.
 * [GlobalExceptionHandler] maps it to a 400 problem detail titled "Invalid request body".
 *
 * The message names only the place, never the value, because the value may be a secret.
 *
 * @param location the printable JSON pointer of the first offending string or key (never the raw NUL)
 */
class NulCharacterInBodyException(val location: String) :
  RuntimeException(
    "The request body contains a NUL character (\\u0000) at '${location.ifEmpty { "/" }}'. " +
      "NUL cannot be stored; remove it from every string value and object key.",
  )
