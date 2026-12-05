package org.projectcontinuum.core.commons.model

import tools.jackson.core.JsonParser
import tools.jackson.databind.exc.MismatchedInputException

/**
 * Raised while a workflow is read from JSON when its `version` is not a JSON integer: a decimal number (even `1.0` or
 * `1e0`), a string, a boolean, `null`, an array, an object, or an integer too large for an `Int`.
 *
 * It is a Jackson [MismatchedInputException], so the reader treats it like any other body that cannot be read (the
 * api-server answers 400), and it carries a fixed [MESSAGE] that never contains any part of the body, so a caller can
 * show that text to the client as it is. The api-server looks for this type in the cause chain of the unreadable body
 * to give the client a detail that names `version`, instead of the generic one.
 *
 * @param parser the parser positioned on the offending value, or null when it is not at hand
 */
class WorkflowVersionNotIntegerException(parser: JsonParser?) : MismatchedInputException(parser, MESSAGE) {

  companion object {
    /**
     * The text for the client: it names the `version` field, states the rule (a JSON integer that fits in 32 bits) and
     * lists what is refused, so the client knows what to change. It describes the kind of value only (whether the
     * version is a supported one is a separate check with its own message) and repeats none of the input.
     */
    const val MESSAGE = "The workflow \"version\" must be a JSON integer (a whole number such as 1 that fits in 32 " +
      "bits). A decimal number (even 1.0 or 1e0), a string, a boolean, null, an array or an object is refused."
  }
}
