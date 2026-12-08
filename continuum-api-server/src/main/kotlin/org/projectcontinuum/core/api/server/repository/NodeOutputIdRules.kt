package org.projectcontinuum.core.api.server.repository

import org.projectcontinuum.core.api.server.exception.InvalidRequestException

/**
 * The id rules of a node output address (`/api/v1/data/{workflowId}/nodes/{nodeId}/outputs/{outputId}`).
 *
 * Each id becomes a path segment of both the local cache file and the S3 key of the output, so the rules are an
 * allow-list: path separators, quotes, whitespace and shell or SQL metacharacters are rejected, and so are `.` and
 * anything containing `..`, which a file system would read as "this folder" or "the parent folder". The caller
 * still checks the resolved cache path canonically; these rules are the first line of defence, not the only one.
 */
object NodeOutputIdRules {

  /**
   * Allowed workflow ids. Besides letters, digits, `.`, `_` and `-` it allows `:`, because Temporal names a run
   * started by a schedule `<scheduleId>-<RFC 3339 time>` (for example `...-2026-11-22T01:00:00Z`), and that id is
   * the folder the run's outputs are stored under. A `:` is a plain character in S3 keys and Linux paths.
   */
  val WORKFLOW_ID_PATTERN = Regex(pattern = "^[A-Za-z0-9._:-]{1,255}$")

  /**
   * Allowed node ids (React Flow or MCP node keys) and output port ids. These never contain `:`.
   *
   * New runs only have node ids that follow the stricter platform rule
   * ([org.projectcontinuum.core.commons.validation.NodeIdRule]: letters, digits and `_`), because a workflow start
   * rejects any other. This read-side pattern stays wider on purpose: outputs of runs started before that rule
   * existed may sit under node ids with `.` or `-`, and they must stay readable. It is still an allow-list with no
   * separators and no `..`, so it cannot leave the cache folder.
   */
  val PATH_ID_PATTERN = Regex(pattern = "^[A-Za-z0-9._-]{1,255}$")

  /**
   * Throws [InvalidRequestException] (HTTP 400) unless [value] is an allowed workflow id.
   *
   * @param value the workflow id from the request path
   */
  fun validateWorkflowId(value: String) {
    validate(name = "workflowId", value = value, pattern = WORKFLOW_ID_PATTERN)
  }

  /**
   * True when [value] is an allowed workflow id: the same rule as [validateWorkflowId], for callers that must refuse
   * a value without turning it into a 400 (a workflow id read out of a cached output location in a request body).
   *
   * @param value the workflow id to check
   */
  fun isValidWorkflowId(value: String): Boolean = isAllowed(value = value, pattern = WORKFLOW_ID_PATTERN)

  /**
   * Throws [InvalidRequestException] (HTTP 400) unless [value] is an allowed node or output id.
   *
   * @param name the parameter name used in the error message (`nodeId` or `outputId`)
   * @param value the id from the request path
   */
  fun validatePathId(name: String, value: String) {
    validate(name = name, value = value, pattern = PATH_ID_PATTERN)
  }

  /**
   * True when [value] is an allowed node id, output id or execution folder name: the same rule as [validatePathId],
   * for callers that must refuse a value without turning it into a 400 (a stored reference read from a run record).
   *
   * @param value the id or folder name to check
   */
  fun isValidPathId(value: String): Boolean = isAllowed(value = value, pattern = PATH_ID_PATTERN)

  /**
   * Shared check: the value must match [pattern], must not be `.` alone and must not contain `..`. The dot rules
   * are separate from the pattern because the pattern allows single dots inside an id (`reactflow_node.12`).
   */
  private fun validate(name: String, value: String, pattern: Regex) {
    if (!isAllowed(value = value, pattern = pattern)) {
      throw InvalidRequestException(message = "Invalid $name: must match ${pattern.pattern} and must not contain '..'")
    }
  }

  /** The rule behind [validate] and [isValidPathId]: matches [pattern], is not `.` and contains no `..`. */
  private fun isAllowed(value: String, pattern: Regex): Boolean {
    val isCurrentOrParentFolder = value == "." || value.contains(other = "..")
    return pattern.matches(input = value) && !isCurrentOrParentFolder
  }
}
