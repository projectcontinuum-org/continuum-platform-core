package org.projectcontinuum.core.commons.model

import tools.jackson.core.JsonParser
import tools.jackson.core.JsonToken
import tools.jackson.core.exc.InputCoercionException
import tools.jackson.databind.DeserializationContext
import tools.jackson.databind.ValueDeserializer

/**
 * Reads [ContinuumWorkflowModel.version] strictly: only a JSON integer token is a version.
 *
 * Jackson's own `Int` reader is lenient. It turns `1.9` into 1, `1.0` and `1e0` into 1, and the string `"1"` into 1,
 * so a client that sent a decimal or a string would be told its workflow is version 1 and nothing would say the
 * request was wrong. The version is a format marker, not a measurement, so a value that is not already an integer is a
 * client mistake and must be refused instead of being rounded or parsed into one.
 *
 * It is attached to the `version` constructor parameter only, so no other `Int` of any model changes behaviour (a node
 * `width` or `height` that a client sends as `100.0` is still read as before). It only applies to the Jackson 3 mapper
 * that reads HTTP bodies. The platform writes the version itself from an already read `Int`, so the Temporal payload
 * and the stored snapshots always hold an integer token and need no such check.
 *
 * Every refusal is a [WorkflowVersionNotIntegerException] with a fixed message: the offending value is never echoed.
 */
class WorkflowVersionDeserializer : ValueDeserializer<Int>() {

  /**
   * Reads the value at the parser's current token.
   *
   * @return the version, when the token is a JSON integer that fits in an `Int`
   * @throws WorkflowVersionNotIntegerException for any other token (a decimal or exponent number, a string, a boolean,
   * an array, an object) and for an integer below `Int.MIN_VALUE` or above `Int.MAX_VALUE`
   */
  override fun deserialize(p: JsonParser, ctxt: DeserializationContext): Int {
    // Only an integer token qualifies; a float token (1.0, 1.9, 1e0) is refused even when it has no fractional part
    if (p.currentToken() != JsonToken.VALUE_NUMBER_INT) {
      throw WorkflowVersionNotIntegerException(parser = p)
    }
    // An integer token that does not fit in an Int (for example 2147483648) is refused too, with the same message.
    // The cause is intentionally dropped: the fixed message never echoes the offending value, which is the whole
    // point of this deserializer.
    @Suppress("SwallowedException")
    try {
      return p.intValue
    } catch (overflow: InputCoercionException) {
      throw WorkflowVersionNotIntegerException(parser = p)
    }
  }

  /**
   * An explicit JSON `null` is not a version: refused here, with the same message, instead of being left to the
   * Kotlin non-null check, which would only report a generic missing value.
   *
   * @throws WorkflowVersionNotIntegerException always
   */
  override fun getNullValue(ctxt: DeserializationContext): Nothing = throw WorkflowVersionNotIntegerException(parser = ctxt.parser)
}
