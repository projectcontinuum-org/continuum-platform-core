package org.projectcontinuum.core.commons.workflow.partial

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus

/**
 * Decides which nodes a partial run executes, reuses and leaves out (the backtracking from the target). Pure and
 * deterministic: the plan depends only on the model, the cached outputs (which nodes and which ports, with their status) and the target, so it is safe
 * inside Temporal workflow code.
 *
 * The rules, on the graph where every outermost loop is collapsed into one unit (see [PartialRunGraph]):
 * - The required nodes are the target's unit plus all units it transitively receives data from. A target inside a
 *   loop makes the whole enclosing loop its unit, and a required loop is required with all its members.
 * - A required node outside any loop with a cached output is reused (not re-run); every other required node runs.
 * - A required loop is reused whole when every non-loop node inside it (nested loops included) has a reusable cached
 *   result (an entry for a loop node is optional, but a present one must be reusable), and everything it reads from is cached on the exact port and does not run. Otherwise it
 *   runs fully and the cached outputs inside it are dropped. A loop that holds the target always runs. A loop is
 *   all-or-nothing: one running member (for example one re-run for a port a later node reads) makes the whole loop run.
 * - A cached ancestor is only reused when it still provides every source port that a node which runs reads from it
 *   (a port that is missing or FAILED does not count). Otherwise it runs too, in dependency order, so the target can
 *   always run. This can cascade upwards, so it is resolved until nothing changes.
 * - Every node that is not required is not requested. A cached output it has is preserved untouched.
 *
 * [PartialRunRequestValidator] also uses this plan to refuse a cached node whose provider runs again, so a request that
 * reaches the planner never reuses a node on top of an ancestor that re-runs. The re-run cascade across several levels
 * therefore only happens for direct planner use; validated input needs one pass.
 *
 * The planner trusts that the request is valid ([PartialRunRequestValidator] checks that first) and fails fast with
 * an [IllegalArgumentException] for a target that is not a node of the workflow.
 */
class PartialRunPlanner {

  /**
   * Plans a partial run.
   *
   * @param workflow the whole workflow model
   * @param cachedOutputs the outputs that already exist, keyed by node id and output port id
   * @param targetNodeId the node whose result is wanted; must be a node of [workflow]
   */
  fun plan(
    workflow: ContinuumWorkflowModel,
    cachedOutputs: Map<String, Map<String, PortData>>,
    targetNodeId: String,
  ): PartialRunPlan {
    // Collapse the loops and walk back from the target
    val graph = PartialRunGraph(workflow = workflow)
    require(graph.isNode(nodeId = targetNodeId)) { "Target '$targetNodeId' is not a node of the workflow" }
    val requiredUnitIds = graph.unitWithAncestors(unitId = graph.unitIdOf(nodeId = targetNodeId))
    val requiredNodeIds = graph.nodeIdsOf(unitIds = requiredUnitIds)
    val requiredNodeIdSet = requiredNodeIds.toSet()

    // Decide which required nodes run: uncached ones, loops that cannot be reused whole, and cached nodes that cannot
    // serve the ports a running node reads
    val cachedNodeIds = cachedOutputs.keys
    val running = nodesToRun(
      workflow = workflow,
      graph = graph,
      requiredNodeIdSet = requiredNodeIdSet,
      cachedOutputs = cachedOutputs,
      targetUnitId = graph.unitIdOf(nodeId = targetNodeId),
    )
    val unusableNodeIds = running.rerunNodeIds
    val cachedRequiredNodeIds = requiredNodeIds.filter { nodeId -> nodeId !in running.nodeIds }
    val droppedLoopSeedIds = requiredNodeIds.filter { nodeId ->
      nodeId in cachedNodeIds && nodeId in running.nodeIds && nodeId !in unusableNodeIds &&
        graph.isLoopUnit(unitId = graph.unitIdOf(nodeId = nodeId))
    }
    val executeNodeIds = requiredNodeIds - cachedRequiredNodeIds.toSet()

    // Everything else is not requested; its cached outputs are carried through
    val allNodeIds = workflow.nodes.map { node -> node.id }
    val notRequestedNodeIds = allNodeIds.filter { nodeId -> nodeId !in requiredNodeIdSet }
    val preservedOutputIds = notRequestedNodeIds.filter { nodeId -> nodeId in cachedNodeIds }

    return PartialRunPlan(
      requiredNodeIds = requiredNodeIds,
      executeNodeIds = executeNodeIds,
      cachedRequiredNodeIds = cachedRequiredNodeIds,
      notRequestedNodeIds = notRequestedNodeIds,
      preservedOutputIds = preservedOutputIds,
      droppedLoopSeedIds = droppedLoopSeedIds,
      droppedStaleOutputIds = requiredNodeIds.filter { nodeId -> nodeId in unusableNodeIds },
    )
  }

  /** The nodes that run, and which of them are cached nodes that only run because a port they lack is read. */
  private class RunningNodes(val nodeIds: Set<String>, val rerunNodeIds: Set<String>)

  /**
   * Finds every required node that runs. Starts from the nodes without a cache entry and the loops that cannot be
   * reused whole, then repeats until stable: a loop with one running node or a re-running/uncached provider runs
   * fully, and a cached source that lacks a port a running node reads runs too (which makes its own inputs needed).
   */
  private fun nodesToRun(
    workflow: ContinuumWorkflowModel,
    graph: PartialRunGraph,
    requiredNodeIdSet: Set<String>,
    cachedOutputs: Map<String, Map<String, PortData>>,
    targetUnitId: String,
  ): RunningNodes {
    // Nodes that run for sure: required and uncached (a loop node is left out: its entry is optional and the loop is
    // decided as a unit), and every loop that is not fully cached or holds the target
    val running = requiredNodeIdSet
      .filter { nodeId -> nodeId !in cachedOutputs && !graph.isLoopUnit(unitId = nodeId) }
      .toMutableSet()
    val requiredLoopUnitIds = requiredNodeIdSet.map { nodeId -> graph.unitIdOf(nodeId = nodeId) }
      .filter { unitId -> graph.isLoopUnit(unitId = unitId) }.toSet()
    requiredLoopUnitIds
      .filter { unitId -> unitId == targetUnitId || !isFullyCached(graph = graph, unitId = unitId, cachedOutputs = cachedOutputs) }
      .forEach { unitId -> running += graph.membersOf(unitId = unitId) }
    val rerun = mutableSetOf<String>()

    var changed = true
    while (changed) {
      changed = false
      // A loop runs as a whole: one running member (for example a member re-run for a missing port) takes all along
      for (unitId in requiredLoopUnitIds) {
        val members = graph.membersOf(unitId = unitId)
        if (members.any { nodeId -> nodeId in running }) changed = running.addAll(elements = members) || changed
      }
      // A reused loop is consistent only while nothing it reads from runs again or lacks the port it reads
      for (edge in workflow.edges) {
        val unitId = graph.unitIdOf(nodeId = edge.target)
        if (unitId !in requiredLoopUnitIds || graph.unitIdOf(nodeId = edge.source) == unitId) continue
        if (!providerStaysCached(edge = edge, running = running, cachedOutputs = cachedOutputs)) {
          changed = running.addAll(elements = graph.membersOf(unitId = unitId)) || changed
        }
      }
      for (edge in workflow.edges) {
        // Only edges between required nodes where the receiving side runs matter
        if (edge.target !in running || edge.source !in requiredNodeIdSet || edge.source in running) continue
        // The cached source must still offer the port that the running node reads
        val port = cachedOutputs[edge.source]?.get(key = edge.sourceHandle)
        if (port == null || port.status == PortDataStatus.FAILED) {
          running += edge.source
          rerun += edge.source
          changed = true
        }
      }
    }
    return RunningNodes(nodeIds = running, rerunNodeIds = rerun)
  }

  /**
   * True when the loop unit can be reused whole: it has at least one non-loop member, every non-loop member (nested
   * loops included) has a reusable cached result, and any entry present for a loop node (the unit's own or a nested
   * one) is itself reusable. A loop node's entry is optional because a loop without carried variables produces no
   * output, so the editor has nothing to cache for it; a present but failed one means the loop did not end well.
   */
  private fun isFullyCached(graph: PartialRunGraph, unitId: String, cachedOutputs: Map<String, Map<String, PortData>>): Boolean {
    val (loopNodeIds, workNodeIds) = graph.membersOf(unitId = unitId).partition { nodeId -> graph.isLoopUnit(unitId = nodeId) }
    val workNodesCached = workNodeIds.isNotEmpty() && workNodeIds.all { nodeId -> cachedOutputs[nodeId]?.hasReusableResult() == true }
    val loopEntriesUsable = loopNodeIds.all { nodeId -> cachedOutputs[nodeId]?.hasReusableResult() ?: true }
    return workNodesCached && loopEntriesUsable
  }

  /** True when the edge's source is not running and offers the port this edge reads. */
  private fun providerStaysCached(
    edge: ContinuumWorkflowModel.Edge,
    running: Set<String>,
    cachedOutputs: Map<String, Map<String, PortData>>,
  ): Boolean {
    if (edge.source in running) return false
    val port = cachedOutputs[edge.source]?.get(key = edge.sourceHandle)
    return port != null && port.status != PortDataStatus.FAILED
  }
}
