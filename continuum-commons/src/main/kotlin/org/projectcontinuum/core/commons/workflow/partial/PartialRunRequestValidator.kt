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
 * - the cached outputs are not upstream-closed: a node with an output whose ancestor has none. Such a state could
 *   never have been produced by a run, so it cannot be trusted. Loops are collapsed first (see [PartialRunGraph]): a
 *   loop counts as having an output when the loop node or any of its members has one, and a loop with outputs needs
 *   every ancestor of the whole loop to have an output. The message names the cached node(s) and the ancestor(s)
 *   that are missing (a loop ancestor is named by its loop id);
 * - every ancestor unit of the target must have a reusable result, and every cached source port on the dependency
 *   paths to the target must be present. Loops that are ancestors re-run as a whole; their external inputs still need
 *   cached source outputs;
 * - the target already has an output. A node can only be a target when it never ran; for a target inside a loop the
 *   whole enclosing loop re-runs, so an output of any node of that loop counts;
 * - a node downstream of the target already has an output. A loop downstream counts as a whole: an output of the loop
 *   node or any of its members rejects the request.
 *
 * A cached output inside a loop that is only an ancestor of the target is not a problem: that loop re-runs fully and
 * the stale outputs are replaced. Messages name the offending node ids.
 */
class PartialRunRequestValidator {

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

    // Every ancestor unit must already have a result; missing results cannot be recomputed in a strict partial run.
    val targetUnitId = graph.unitIdOf(nodeId = targetNodeId)
    val requiredUnitIds = graph.unitWithAncestors(unitId = targetUnitId)
    val cachedUnitIds = cachedResultNodeIds.map { nodeId -> graph.unitIdOf(nodeId = nodeId) }.toSet()
    val targetAlreadyCached = graph.membersOf(unitId = targetUnitId).any { nodeId -> nodeId in cachedNodeIds }
    if (!targetAlreadyCached) {
      val missingTargetAncestors = (requiredUnitIds - targetUnitId)
        .filterNot { unitId -> unitId in cachedUnitIds }
        .sorted()
      if (missingTargetAncestors.isNotEmpty()) {
        violations += "Target '$targetNodeId' cannot run: ancestor unit(s) $missingTargetAncestors have no cached result"
      }
      violations += missingAncestorSourceOutputs(
        workflow = workflow,
        graph = graph,
        requiredUnitIds = requiredUnitIds,
        cachedUnitIds = cachedUnitIds,
        nodeToOutputsMap = nodeToOutputsMap
      )
    }

    // The cached outputs must form an upstream-closed set, otherwise the state is irreproducible. The target's own
    // dependency closure is covered above with a more direct error, so avoid reporting the same missing units twice.
    violations += upstreamClosureViolations(
      graph = graph,
      cachedNodeIds = cachedResultNodeIds,
      ignoredUnitIds = requiredUnitIds
    )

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

    return violations
  }

  /**
   * Finds the cached units that have an ancestor unit without any output. Units are visited in `nodes` order so the
   * messages are stable; one message per offending unit.
   */
  private fun upstreamClosureViolations(
    graph: PartialRunGraph,
    cachedNodeIds: Set<String>,
    ignoredUnitIds: Set<String>
  ): List<String> {
    // A unit "has an output" when any of its nodes is cached (a loop re-runs as a whole)
    val cachedUnitIds = cachedNodeIds
      .filter { nodeId -> graph.isNode(nodeId = nodeId) }
      .map { nodeId -> graph.unitIdOf(nodeId = nodeId) }
      .toSet()

    return graph.allUnitIds()
      .filter { unitId -> unitId in cachedUnitIds && unitId !in ignoredUnitIds }
      .mapNotNull { unitId ->
        // Ancestors of the unit that have no output at all
        val missingAncestors = (graph.unitWithAncestors(unitId = unitId) - unitId)
          .filter { ancestorId -> ancestorId !in cachedUnitIds }
          .sorted()
        if (missingAncestors.isEmpty()) {
          null
        } else {
          val cachedNodes = graph.membersOf(unitId = unitId).filter { nodeId -> nodeId in cachedNodeIds }
          "Cached output(s) of $cachedNodes cannot be trusted: ancestor(s) $missingAncestors have no output"
        }
      }
  }

  /**
   * Finds missing cached source ports on edges inside the target's dependency closure. An ancestor loop executes as
   * one unit, so its outputs are produced again; every non-loop ancestor is reused and must already have each port.
   */
  private fun missingAncestorSourceOutputs(
    workflow: ContinuumWorkflowModel,
    graph: PartialRunGraph,
    requiredUnitIds: Set<String>,
    cachedUnitIds: Set<String>,
    nodeToOutputsMap: Map<String, Map<String, PortData>>
  ): List<String> =
    workflow.edges
      .filter { edge -> graph.isNode(nodeId = edge.source) && graph.isNode(nodeId = edge.target) }
      .filter { edge ->
        val sourceUnitId = graph.unitIdOf(nodeId = edge.source)
        val targetUnitId = graph.unitIdOf(nodeId = edge.target)
        sourceUnitId != targetUnitId &&
          sourceUnitId in requiredUnitIds &&
          targetUnitId in requiredUnitIds &&
          sourceUnitId in cachedUnitIds &&
          !graph.isLoopUnit(unitId = sourceUnitId)
      }
      .filter { edge ->
        nodeToOutputsMap[edge.source]?.get(edge.sourceHandle)?.isReusableResult() != true
      }
      .distinctBy { edge -> "${edge.source}\u0000${edge.sourceHandle}\u0000${edge.target}" }
      .sortedBy { edge -> "${edge.source}\u0000${edge.sourceHandle}\u0000${edge.target}" }
      .map { edge ->
        "Required cached output '${edge.sourceHandle}' of ancestor '${edge.source}' for node '${edge.target}' is missing"
      }

  /** A failed or error port is not a reusable result. */
  private fun PortData.isReusableResult(): Boolean =
    status != PortDataStatus.FAILED

  private companion object {
    const val ERROR_PORT = "\$error"
  }
}
