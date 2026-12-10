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
    val running = RunningNodeResolver(
      graph = graph,
      cachedOutputs = cachedOutputs,
      requiredNodeIdSet = requiredNodeIdSet,
      requiredLoopUnitIds = requiredNodeIdSet.map { nodeId -> graph.unitIdOf(nodeId = nodeId) }
        .filter { unitId -> graph.isLoopUnit(unitId = unitId) }.toSet(),
      targetUnitId = graph.unitIdOf(nodeId = targetNodeId),
      edges = workflow.edges,
    ).resolve()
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
  internal class RunningNodes(val nodeIds: Set<String>, val rerunNodeIds: Set<String>)
}
