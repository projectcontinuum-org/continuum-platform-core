package org.projectcontinuum.core.commons.workflow.partial

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.workflow.loop.LoopTopology

/**
 * The workflow seen as a graph of *units* for partial-run planning. Pure and immutable; every answer depends only on
 * the model, and lists keep `nodes` order, so it is safe in Temporal workflow code.
 *
 * A unit is either a plain node that sits outside every loop, or a whole outermost loop (the loop node plus every
 * node inside it, nested loops included). A loop is collapsed because it always runs as a whole: its members are
 * never run, cached or skipped one by one. Edges between nodes of the same unit disappear; every other edge
 * connects the units of its two ends. A unit is identified by the id of its plain node or of its outermost loop.
 *
 * @param workflow the workflow model to analyse
 */
class PartialRunGraph(workflow: ContinuumWorkflowModel) {

  private val topology: LoopTopology = LoopTopology.of(workflow = workflow)
  private val nodeIdsInOrder: List<String> = workflow.nodes.map { node -> node.id }
  private val nodeIds: Set<String> = nodeIdsInOrder.toSet()

  /** unit id -> every node id of the unit, in `nodes` order. */
  private val membersByUnitId: Map<String, List<String>>

  /** unit id -> the units it directly receives data from. */
  private val parentUnitsByUnitId: Map<String, Set<String>>

  /** unit id -> the units that directly receive data from it. */
  private val childUnitsByUnitId: Map<String, Set<String>>

  init {
    // Group every node under its unit
    val unitIdByNodeId = nodeIdsInOrder.associateWith { nodeId -> unitIdOf(nodeId = nodeId) }
    membersByUnitId = nodeIdsInOrder.groupBy { nodeId -> unitIdByNodeId.getValue(nodeId) }

    // Collapse the edges onto units, dropping the ones that stay inside one unit and the ones with unknown ends
    val unitEdges = workflow.edges
      .filter { edge -> edge.source in nodeIds && edge.target in nodeIds }
      .map { edge -> unitIdByNodeId.getValue(edge.source) to unitIdByNodeId.getValue(edge.target) }
      .filter { (sourceUnit, targetUnit) -> sourceUnit != targetUnit }
    parentUnitsByUnitId = unitEdges.groupBy({ (_, targetUnit) -> targetUnit }, { (sourceUnit, _) -> sourceUnit })
      .mapValues { (_, units) -> units.toSet() }
    childUnitsByUnitId = unitEdges.groupBy({ (sourceUnit, _) -> sourceUnit }, { (_, targetUnit) -> targetUnit })
      .mapValues { (_, units) -> units.toSet() }
  }

  /** True when [nodeId] is a node of the workflow. */
  fun isNode(nodeId: String): Boolean = nodeId in nodeIds

  /** The unit [nodeId] belongs to: its outermost enclosing loop, or the node itself outside every loop. */
  fun unitIdOf(nodeId: String): String = topology.enclosingLoops(nodeId = nodeId).firstOrNull() ?: nodeId

  /** True when the unit [unitId] is a loop, i.e. it has members that only run as part of it. */
  fun isLoopUnit(unitId: String): Boolean = topology.isLoop(nodeId = unitId)

  /** Every node id of the unit [unitId] (the loop node and all nodes inside it for a loop), in `nodes` order. */
  fun membersOf(unitId: String): List<String> = membersByUnitId[unitId].orEmpty()

  /** The ids of all units, in `nodes` order. */
  fun allUnitIds(): Set<String> = membersByUnitId.keys

  /** The unit [unitId] and every unit it transitively receives data from. */
  fun unitWithAncestors(unitId: String): Set<String> =
    reachable(startUnitId = unitId, neighbours = parentUnitsByUnitId)

  /** Every unit that transitively receives data from [unitId], not including [unitId] itself. */
  fun descendantUnits(unitId: String): Set<String> =
    reachable(startUnitId = unitId, neighbours = childUnitsByUnitId) - unitId

  /** All node ids of the given units, in `nodes` order. */
  fun nodeIdsOf(unitIds: Set<String>): List<String> =
    nodeIdsInOrder.filter { nodeId -> unitIdOf(nodeId = nodeId) in unitIds }

  /** Breadth-first walk from [startUnitId] along [neighbours]; the visited set also stops on a cyclic model. */
  private fun reachable(startUnitId: String, neighbours: Map<String, Set<String>>): Set<String> {
    val visited = linkedSetOf(startUnitId)
    val queue = ArrayDeque(listOf(startUnitId))
    while (queue.isNotEmpty()) {
      val current = queue.removeFirst()
      neighbours[current].orEmpty().filter { unitId -> visited.add(unitId) }.forEach { unitId -> queue.addLast(unitId) }
    }
    return visited
  }
}
