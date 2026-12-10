package org.projectcontinuum.core.credentials.exception

import java.nio.charset.Charset

/**
 * A JSON request body that cannot be read as text in the charset its `Content-Type` declares, or whose
 * `Content-Type` names a charset this server does not know.
 *
 * Why it is refused: the NUL check has to read the body exactly as the converter will bind it. When the declared
 * charset cannot decode the bytes, the check cannot see what the body says, so the body is refused instead of being
 * guessed at. [GlobalExceptionHandler] maps it to the same 400 problem as a NUL in the body (title "Invalid request
 * body"), without `pointer`. The message never contains any part of the body, which may hold a secret.
 *
 * @param charset the declared charset, or null when the declared name is not a charset this server supports (the
 *   client-supplied name is then not echoed)
 */
class UndecodableRequestBodyException(val charset: Charset?) :
  RuntimeException(
    if (charset != null) {
      "The request body is not valid text in its declared charset '${charset.name()}'. " +
        "Send the body in the charset named in Content-Type, preferably UTF-8."
    } else {
      "The Content-Type of the request names a charset this server does not support. Send the body as UTF-8."
    },
  )
