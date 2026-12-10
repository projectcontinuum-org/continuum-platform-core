package org.projectcontinuum.core.commons.workflow.partial

/**
 * What a partial run does with every node, decided before anything is dispatched. All lists are in the workflow's
 * `nodes` order and every node of the workflow is in exactly one of [executeNodeIds], [cachedRequiredNodeIds] or
 * [notRequestedNodeIds].
 *
 * @property requiredNodeIds the target and every ancestor it needs; a loop that is needed counts with all its members
 * @property executeNodeIds the required nodes that run: those without a cached output, every node of a required loop
 *   that cannot be reused whole, and those whose cached entry lacks a source port that a running node reads
 * @property cachedRequiredNodeIds the required nodes whose cached output is reused, not re-run: plain nodes, and the
 *   loop node with all its members for a required loop that is fully cached
 * @property notRequestedNodeIds every other node: downstream of the target, unrelated, or part of an unrelated loop
 * @property preservedOutputIds cached outputs of nodes that are not required; they stay in the result untouched
 * @property droppedLoopSeedIds cached outputs of nodes inside a required loop that runs; the loop re-runs fully, so
 *   these stale entries are dropped and replaced by fresh outputs
 * @property droppedStaleOutputIds cached outputs of required nodes outside loops that lack a source port a running
 *   node needs; the node runs again, so the incomplete cached entry is dropped and replaced
 */
data class PartialRunPlan(
  val requiredNodeIds: List<String>,
  val executeNodeIds: List<String>,
  val cachedRequiredNodeIds: List<String>,
  val notRequestedNodeIds: List<String>,
  val preservedOutputIds: List<String>,
  val droppedLoopSeedIds: List<String>,
  val droppedStaleOutputIds: List<String>,
)
