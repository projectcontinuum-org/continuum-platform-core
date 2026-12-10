package org.projectcontinuum.core.commons.workflow.partial

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus

/**
 * Finds every required node that runs in a partial run, extracted from [PartialRunPlanner] so the planner
 * stays a thin entry point. The resolver holds the shared state (the running set, the rerun set, and the
 * graph and cache it reads) and runs the fixed-point loop in three phases until nothing changes:
 *
 * 1. A loop runs as a whole: one running member takes all members along.
 * 2. A reused loop is consistent only while nothing it reads from runs again or lacks the port it reads.
 * 3. A cached source that lacks the port a running node reads must run again.
 *
 * Each phase is a private method with no parameter list, which keeps the collaborator self-contained and
 * avoids threading mutable state through function parameters.
 *
 * @property graph the unit graph of the workflow (loops collapsed)
 * @property cachedOutputs cached outputs keyed by node id and output port id
 * @property requiredNodeIdSet the set of all required node ids
 * @property requiredLoopUnitIds the set of loop unit ids among the required nodes
 * @property targetUnitId the unit id of the target node
 * @property edges the workflow's edges (used by phases 2 and 3)
 */
internal class RunningNodeResolver(
  private val graph: PartialRunGraph,
  private val cachedOutputs: Map<String, Map<String, PortData>>,
  private val requiredNodeIdSet: Set<String>,
  private val requiredLoopUnitIds: Set<String>,
  private val targetUnitId: String,
  private val edges: List<ContinuumWorkflowModel.Edge>,
) {
  /** The set of nodes that run. */
  private val running = mutableSetOf<String>()

  /** The subset of running nodes that are cached nodes re-run only because a port they lack is read. */
  private val rerun = mutableSetOf<String>()

  /** Whether the last iteration of the fixed-point loop changed the running set. */
  private var changed = false

  /**
   * Resolves which nodes run, starting from uncached required nodes and loops that are not fully cached or
   * hold the target, then repeating the three propagation phases until stable.
   */
  fun resolve(): PartialRunPlanner.RunningNodes {
    // Nodes that run for sure: required and uncached (a loop node is left out: its entry is optional and the loop is
    // decided as a unit), and every loop that is not fully cached or holds the target.
    running += requiredNodeIdSet
      .filter { nodeId -> nodeId !in cachedOutputs && !graph.isLoopUnit(unitId = nodeId) }
    requiredLoopUnitIds
      .filter { unitId -> unitId == targetUnitId || !isFullyCached(unitId = unitId) }
      .forEach { unitId -> running += graph.membersOf(unitId = unitId) }

    // Repeat the three propagation phases until nothing changes.
    do {
      changed = false
      propagateRunningMembers()
      propagateProviderReruns()
      propagateMissingPorts()
    } while (changed)

    return PartialRunPlanner.RunningNodes(nodeIds = running, rerunNodeIds = rerun)
  }

  /** Phase 1: a loop runs as a whole — one running member takes all members along. */
  private fun propagateRunningMembers() {
    for (unitId in requiredLoopUnitIds) {
      val members = graph.membersOf(unitId = unitId)
      if (members.any { nodeId -> nodeId in running }) changed = running.addAll(elements = members) || changed
    }
  }

  /** Phase 2: a reused loop is consistent only while nothing it reads from runs again or lacks the port it reads. */
  private fun propagateProviderReruns() {
    for (edge in edges) {
      val unitId = graph.unitIdOf(nodeId = edge.target)
      if (unitId !in requiredLoopUnitIds || graph.unitIdOf(nodeId = edge.source) == unitId) continue
      if (!providerStaysCached(edge = edge)) {
        changed = running.addAll(elements = graph.membersOf(unitId = unitId)) || changed
      }
    }
  }

  /** Phase 3: a cached source that lacks the port a running node reads must run again. */
  private fun propagateMissingPorts() {
    for (edge in edges) {
      // Only edges between required nodes where the receiving side runs matter.
      if (edge.target !in running || edge.source !in requiredNodeIdSet || edge.source in running) continue
      // The cached source must still offer the port that the running node reads.
      val port = cachedOutputs[edge.source]?.get(key = edge.sourceHandle)
      if (port == null || port.status == PortDataStatus.FAILED) {
        running += edge.source
        rerun += edge.source
        changed = true
      }
    }
  }

  /**
   * True when the loop unit can be reused whole: it has at least one non-loop member, every non-loop member (nested
   * loops included) has a reusable cached result, and any entry present for a loop node (the unit's own or a nested
   * one) is itself reusable. A loop node's entry is optional because a loop without carried variables produces no
   * output, so the editor has nothing to cache for it; a present but failed one means the loop did not end well.
   */
  private fun isFullyCached(unitId: String): Boolean {
    val (loopNodeIds, workNodeIds) = graph.membersOf(unitId = unitId).partition { nodeId -> graph.isLoopUnit(unitId = nodeId) }
    val workNodesCached = workNodeIds.isNotEmpty() && workNodeIds.all { nodeId -> cachedOutputs[nodeId]?.hasReusableResult() == true }
    val loopEntriesUsable = loopNodeIds.all { nodeId -> cachedOutputs[nodeId]?.hasReusableResult() ?: true }
    return workNodesCached && loopEntriesUsable
  }

  /** True when the edge's source is not running and offers the port this edge reads. */
  private fun providerStaysCached(edge: ContinuumWorkflowModel.Edge): Boolean {
    if (edge.source in running) return false
    val port = cachedOutputs[edge.source]?.get(key = edge.sourceHandle)
    return port != null && port.status != PortDataStatus.FAILED
  }
}
