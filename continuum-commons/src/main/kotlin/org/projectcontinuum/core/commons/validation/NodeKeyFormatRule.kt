package org.projectcontinuum.core.commons.validation

/**
 * The workflow-validation side of [NodeIdRule]: turns a node key that breaks the rule into one [WorkflowIssue].
 *
 * It runs for every node with a non-blank key, in both validation modes, so a workflow with such a key is never
 * started (the api-server answers 400) and an AI agent building one is told while it is still writing it. A key that
 * starts with the reserved `$` prefix already gets the more specific reserved-prefix error and is not reported again
 * here (see [NodeChecks]).
 */
internal object NodeKeyFormatRule {

  /**
   * The issue for a node key that is not a valid node id, or null when it is valid.
   *
   * The message names the key in printable form (control characters escaped, a long key cut) and states the rule, so
   * the caller can fix it without looking anything up. [WorkflowIssue.node] keeps the key as it was sent, so a
   * client can still find the node it refers to.
   *
   * @param key the node's key, already known to be non-blank
   */
  fun issue(key: String): WorkflowIssue? {
    if (NodeIdRule.isValid(nodeId = key)) return null
    val printableKey = NodeIdRule.printable(nodeId = key)
    return WorkflowIssue(
      message = "Node key '$printableKey' is not a valid node id: ${NodeIdRule.RULE_DESCRIPTION}. " +
        "Rename the node and update the edges that use it.",
      node = key,
    )
  }
}
