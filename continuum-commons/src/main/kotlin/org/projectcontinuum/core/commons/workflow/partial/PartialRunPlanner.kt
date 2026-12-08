package org.projectcontinuum.core.commons.workflow.partial

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel

/**
 * Decides which nodes a partial run executes, reuses and leaves out (the backtracking from the target). Pure and
 * deterministic: the plan depends only on the model, the ids that have cached outputs and the target, so it is safe
 * inside Temporal workflow code.
 *
 * The rules, on the graph where every outermost loop is collapsed into one unit (see [PartialRunGraph]):
 * - The required nodes are the target's unit plus all units it transitively receives data from. A target inside a
 *   loop makes the whole enclosing loop its unit, and a required loop is required with all its members.
 * - A required node outside any loop with a cached output is reused (not re-run); every other required node runs.
 *   Cached outputs inside a required loop are dropped: the loop re-runs fully.
 * - Every node that is not required is not requested. A cached output it has is preserved untouched.
 *
 * The planner trusts that the request is valid ([PartialRunRequestValidator] checks that first) and fails fast with
 * an [IllegalArgumentException] for a target that is not a node of the workflow.
 */
class PartialRunPlanner {

  /**
   * Plans a partial run.
   *
   * @param workflow the whole workflow model
   * @param cachedNodeIds ids of the nodes that already have an output
   * @param targetNodeId the node whose result is wanted; must be a node of [workflow]
   */
  fun plan(
    workflow: ContinuumWorkflowModel,
    cachedNodeIds: Set<String>,
    targetNodeId: String
  ): PartialRunPlan {
    // Collapse the loops and walk back from the target
    val graph = PartialRunGraph(workflow = workflow)
    require(graph.isNode(nodeId = targetNodeId)) { "Target '$targetNodeId' is not a node of the workflow" }
    val requiredUnitIds = graph.unitWithAncestors(unitId = graph.unitIdOf(nodeId = targetNodeId))
    val requiredNodeIds = graph.nodeIdsOf(unitIds = requiredUnitIds)
    val requiredNodeIdSet = requiredNodeIds.toSet()

    // Split the required nodes into reused and executed; loop members always execute
    val cachedRequiredNodeIds = requiredNodeIds.filter { nodeId ->
      nodeId in cachedNodeIds && !graph.isLoopUnit(unitId = graph.unitIdOf(nodeId = nodeId))
    }
    val droppedLoopSeedIds = requiredNodeIds.filter { nodeId ->
      nodeId in cachedNodeIds && graph.isLoopUnit(unitId = graph.unitIdOf(nodeId = nodeId))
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
      droppedLoopSeedIds = droppedLoopSeedIds
    )
  }
}
