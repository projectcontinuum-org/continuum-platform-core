package org.projectcontinuum.core.commons.workflow.partial

/**
 * What a partial run does with every node, decided before anything is dispatched. All lists are in the workflow's
 * `nodes` order and every node of the workflow is in exactly one of [executeNodeIds], [cachedRequiredNodeIds] or
 * [notRequestedNodeIds].
 *
 * @property requiredNodeIds the target and every ancestor it needs; a loop that is needed counts with all its members
 * @property executeNodeIds the required nodes that run: the required nodes without a reusable cached output
 * @property cachedRequiredNodeIds the required nodes outside any loop whose cached output is reused, not re-run
 * @property notRequestedNodeIds every other node: downstream of the target, unrelated, or part of an unrelated loop
 * @property preservedOutputIds cached outputs of nodes that are not required; they stay in the result untouched
 * @property droppedLoopSeedIds cached outputs of nodes inside a required loop; the loop re-runs fully, so these
 *   stale entries are dropped and replaced by fresh outputs
 */
data class PartialRunPlan(
  val requiredNodeIds: List<String>,
  val executeNodeIds: List<String>,
  val cachedRequiredNodeIds: List<String>,
  val notRequestedNodeIds: List<String>,
  val preservedOutputIds: List<String>,
  val droppedLoopSeedIds: List<String>
)
