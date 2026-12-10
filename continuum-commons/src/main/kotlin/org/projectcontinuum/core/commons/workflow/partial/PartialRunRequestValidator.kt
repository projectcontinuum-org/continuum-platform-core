package org.projectcontinuum.core.commons.workflow.partial

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus

/**
 * Checks a partial run request before anything is dispatched. Pure: it only reads the model, the cached outputs and
 * the target, and returns the problems it finds (empty means the request is valid).
 *
 * A request is invalid when:
 * - the target is not a node of the workflow;
 * - a cached output belongs to an id that is not a node of the workflow (rejecting is safer than silently dropping it);
 * - a cached entry has no reusable result at all (only failed ports or none): such an entry is malformed;
 * - the target already has an output. A node can only be a target when it never ran; for a target inside a loop the
 *   whole enclosing loop re-runs, so an output of any node of that loop counts;
 * - a node downstream of the target already has an output. A loop downstream counts as a whole: an output of the loop
 *   node or any of its members rejects the request;
 * - a cached node (other than the target's unit and downstream nodes, rejected above) reads from a provider that has no
 *   reusable cached result on the port it reads, or that runs again in this request (it is part of a required
 *   loop that runs, or it must re-run because a node that runs reads another port of it that is not
 *   cached). Its cached output was computed from that upstream data, so reusing it while the upstream node runs
 *   again would mix two inconsistent states. A loop is judged as a whole: a cached member requires the loop's
 *   external inputs to be cached (see [CachedUpstreamClosureChecker]; "runs again" comes from [PartialRunPlanner], so
 *   the rule exists once).
 *
 * Ancestors without any cache entry are NOT a problem as long as nothing cached sits below them: they simply execute
 * in the same run (see [PartialRunPlanner]), and an empty cache is always valid. A cached output inside a loop that
 * is only an ancestor of the target is not a problem either: a loop that is not fully cached re-runs fully and the
 * stale outputs are replaced, while a loop whose node and members are all cached is reused whole. Messages name the offending node ids.
 */
class PartialRunRequestValidator(
  private val planner: PartialRunPlanner = PartialRunPlanner(),
  private val closureChecker: CachedUpstreamClosureChecker = CachedUpstreamClosureChecker()
) {

  /**
   * Validates the request.
   *
   * @param workflow the whole workflow model
   * @param nodeToOutputsMap cached outputs keyed by node id and output port id
   * @param targetNodeId the node whose result is wanted
   * @return one message per problem, empty when the request is valid
   */
  fun validate(
    workflow: ContinuumWorkflowModel,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    targetNodeId: String
  ): List<String> {
    val graph = PartialRunGraph(workflow = workflow)
    val cachedNodeIds = nodeToOutputsMap.keys

    // Without a known target nothing else can be judged
    if (!graph.isNode(nodeId = targetNodeId)) {
      return listOf("Target '$targetNodeId' is not a node of the workflow")
    }

    val violations = mutableListOf<String>()

    // Cached outputs must belong to nodes of this workflow, reported in a stable (sorted) order
    val unknownIds = cachedNodeIds.filterNot { nodeId -> graph.isNode(nodeId = nodeId) }.sorted()
    if (unknownIds.isNotEmpty()) {
      violations += "Cached output(s) for $unknownIds do not belong to a node of the workflow"
    }

    val cachedResultNodeIds = nodeToOutputsMap
      .filter { (nodeId, outputs) ->
        graph.isNode(nodeId = nodeId) &&
          outputs.any { (portId, output) -> portId != ERROR_PORT && output.isReusableResult() }
      }
      .keys
    val cachedNodesWithoutResult = cachedNodeIds
      .filter { nodeId -> graph.isNode(nodeId = nodeId) && nodeId !in cachedResultNodeIds }
      .sorted()
    if (cachedNodesWithoutResult.isNotEmpty()) {
      violations += "Cached output(s) of node(s) $cachedNodesWithoutResult contain no reusable result"
    }

    val targetUnitId = graph.unitIdOf(nodeId = targetNodeId)

    // The target's unit (the node, or its whole enclosing loop) must not have run before
    val seededInTargetUnit = graph.membersOf(unitId = targetUnitId).filter { nodeId -> nodeId in cachedNodeIds }
    if (seededInTargetUnit.isNotEmpty()) {
      violations += if (graph.isLoopUnit(unitId = targetUnitId)) {
        "Target '$targetNodeId' cannot run: it is part of loop '$targetUnitId', which runs fully, " +
          "but node(s) $seededInTargetUnit of it already have outputs"
      } else {
        "Target '$targetNodeId' cannot run: it already has an output"
      }
    }

    // Nothing downstream of the target may have run before either
    val downstreamUnitIds = graph.descendantUnits(unitId = targetUnitId)
    val seededDownstream = graph.nodeIdsOf(unitIds = downstreamUnitIds).filter { nodeId -> nodeId in cachedNodeIds }
    if (seededDownstream.isNotEmpty()) {
      violations += "Target '$targetNodeId' cannot run: node(s) $seededDownstream downstream of it already have outputs"
    }

    // A cached node can only be trusted when everything it reads from is cached too (target/downstream excluded:
    // they are already rejected above)
    violations += closureChecker.check(
      workflow = workflow,
      graph = graph,
      cachedOutputs = nodeToOutputsMap,
      plan = planner.plan(workflow = workflow, cachedOutputs = nodeToOutputsMap, targetNodeId = targetNodeId),
      excludedNodeIds = (graph.membersOf(unitId = targetUnitId) + graph.nodeIdsOf(unitIds = downstreamUnitIds)).toSet()
    )

    return violations
  }

  /** A failed or error port is not a reusable result. */
  private fun PortData.isReusableResult(): Boolean =
    status != PortDataStatus.FAILED

  private companion object {
    const val ERROR_PORT = "\$error"
  }
}
