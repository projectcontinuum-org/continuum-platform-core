package org.projectcontinuum.core.commons.validation

import java.util.Locale

/**
 * The one rule for a node id (the node's key in a workflow, `nodes[].id`): 1 to 64 ASCII letters, digits or
 * underscores, `^[A-Za-z0-9_]{1,64}$`. A leading digit is allowed, so the workbench's numeric ids (`1`, `2`, ...)
 * and the workflows saved with them stay valid.
 *
 * Why so strict: a node id is chosen by whoever writes the workflow, and it ends up in places that each reject a
 * different set of characters. The worker uses it as a folder name and as an object-storage key segment, so `/`,
 * `\`, `.` and `..` could leave the run's folder; PostgreSQL `jsonb` (the run record) cannot store a NUL; and the id
 * is part of the default flow variable names and of URLs. An allow-list closes all of these at once instead of
 * chasing each bad character.
 *
 * Both sides use this object: the api-server's workflow validation rejects a workflow with such an id (HTTP 400,
 * before anything is saved or started), and the worker refuses to run a node with such an id (a second layer for runs
 * that reach it some other way, such as a schedule created before the rule existed).
 */
object NodeIdRule {

  /** The longest node id allowed. */
  const val MAX_LENGTH = 64

  /** The pattern a node id must match, as text for messages and documentation. */
  const val PATTERN_TEXT = "^[A-Za-z0-9_]{1,$MAX_LENGTH}$"

  /** The rule in words, used in every error message about a node id so they all read the same. */
  const val RULE_DESCRIPTION = "a node id must be 1 to $MAX_LENGTH letters (A-Z, a-z), digits or underscores " +
    "(pattern $PATTERN_TEXT)"

  /** The longest part of a rejected id that is echoed back in a message, so a huge id cannot flood a response. */
  private const val MAX_ECHOED_LENGTH = 80

  private val NODE_ID_PATTERN = Regex(pattern = PATTERN_TEXT)

  /**
   * Whether [nodeId] follows the rule.
   *
   * @param nodeId the node id to check; null never follows it
   * @return true when [nodeId] matches [PATTERN_TEXT]
   */
  fun isValid(nodeId: String?): Boolean = nodeId != null && NODE_ID_PATTERN.matches(input = nodeId)

  /**
   * [nodeId] made safe to put into an error message: every control character (such as NUL, a tab or a line break) is
   * written as a `\uXXXX` escape, so the message shows where it is instead of breaking the line or the log, and an id
   * longer than [MAX_ECHOED_LENGTH] is cut with an ellipsis.
   *
   * @param nodeId the rejected id, as it was sent
   * @return the printable form of [nodeId]
   */
  fun printable(nodeId: String): String {
    // Cut first, so the escapes never push the text far beyond the limit
    val shortened = if (nodeId.length > MAX_ECHOED_LENGTH) nodeId.take(n = MAX_ECHOED_LENGTH) + "…" else nodeId
    // Make every control character visible as an escape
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
