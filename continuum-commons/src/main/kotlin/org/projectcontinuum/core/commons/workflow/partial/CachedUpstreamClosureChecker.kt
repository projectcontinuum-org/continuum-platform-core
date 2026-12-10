package org.projectcontinuum.core.commons.workflow.partial

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus

/**
 * Finds cached nodes whose cached output cannot be trusted because something they were computed from runs again in the
 * same request, or has no reusable cached result at all. Pure: it only reads the model, the cached outputs and the
 * [PartialRunPlan] that [PartialRunPlanner] made, so what "runs again" means exists once, in the planner.
 *
 * The rule: a node with a reusable cached result may only read from providers (nodes outside its own unit; a plain node
 * is its own unit, a loop is one unit with all its members, see [PartialRunGraph]) that
 * 1. are cached with a reusable (not FAILED) result on the exact source port it reads, and
 * 2. do not run in this request: not because they are part of a required loop that runs (a loop that is not fully
 *    cached, or whose providers run, re-runs fully; a fully cached loop is reused and does not run), and not
 *    because a node that has to run reads another source port of them that is not cached (they then run again).
 *
 * Checking direct providers is enough for the whole ancestry: every cached provider is checked the same way, so a gap
 * anywhere above a cached node is reported at the cached node just below it.
 *
 * Exemptions: nodes without a reusable cached result (they run; the planner resolves what they need), cached members
 * inside a required loop that runs (the loop drops their outputs and re-runs fully, so they are not reused; only rule 1
 * applies to the loop's external inputs; the plan says which loops run, a reused loop is judged like any cached
 * node), and the nodes passed as excluded. A provider that is not required by the target does
 * not run, so a cached provider of that kind never invalidates its children. A completely empty cache never violates
 * the rule, as no node is reused.
 */
class CachedUpstreamClosureChecker {

  /**
   * @param workflow the whole workflow model
   * @param graph the unit graph of [workflow]
   * @param cachedOutputs cached outputs keyed by node id and output port id
   * @param plan what the planner decided for this request: which nodes execute
   * @param excludedNodeIds nodes that are not judged here because the request is rejected for them on other grounds
   *   (the target's unit and everything downstream of it); they still count as providers
   * @return one message per cached node and kind of problem, in `nodes` order; empty when the cache is consistent
   */
  fun check(
    workflow: ContinuumWorkflowModel,
    graph: PartialRunGraph,
    cachedOutputs: Map<String, Map<String, PortData>>,
    plan: PartialRunPlan,
    excludedNodeIds: Set<String> = emptySet(),
  ): List<String> {
    // Only nodes that would actually be reused need their providers; malformed entries are reported elsewhere
    val reusableNodeIds = cachedOutputs
      .filter { (nodeId, outputs) ->
        graph.isNode(nodeId = nodeId) && nodeId !in excludedNodeIds && outputs.hasReusableResult()
      }
      .keys
    val context = EdgeContext(
      graph = graph,
      cachedOutputs = cachedOutputs,
      executingNodeIds = plan.executeNodeIds.toSet(),
    )

    // Judge every edge once and record what it says about the cached nodes it feeds
    val findings = Findings()
    workflow.edges.forEach { edge -> processEdge(edge = edge, graph = graph, reusableNodeIds = reusableNodeIds, context = context, findings = findings) }

    // Report in `nodes` order so the messages are stable
    return findings.messages(nodeIdsInOrder = workflow.nodes.map { node -> node.id })
  }

  /** Processes one edge: finds cached members it feeds and records any finding against them. */
  private fun processEdge(
    edge: ContinuumWorkflowModel.Edge,
    graph: PartialRunGraph,
    reusableNodeIds: Set<String>,
    context: EdgeContext,
    findings: Findings,
  ) {
    // A loop unit is judged as a whole: any cached member means the unit's external inputs must be consistent.
    val cachedMembers = cachedMembersFed(edge = edge, graph = graph, reusableNodeIds = reusableNodeIds)
    if (cachedMembers.isEmpty()) return
    val kind = findingOf(edge = edge, context = context) ?: return
    // A loop that runs again is named by its own id; any other provider by its node id.
    val providerId = if (kind == Finding.LOOP_RUNS_AGAIN) graph.unitIdOf(nodeId = edge.source) else edge.source
    cachedMembers.forEach { nodeId -> findings.add(kind = kind, nodeId = nodeId, providerId = providerId) }
  }

  /**
   * The reusable cached nodes of the receiver's unit that [edge] feeds from outside that unit; empty for edges with an
   * unknown end and for edges that stay inside one unit (loop internals).
   */
  private fun cachedMembersFed(edge: ContinuumWorkflowModel.Edge, graph: PartialRunGraph, reusableNodeIds: Set<String>): List<String> {
    if (!graph.isNode(nodeId = edge.source) || !graph.isNode(nodeId = edge.target)) return emptyList()
    val receiverUnitId = graph.unitIdOf(nodeId = edge.target)
    if (graph.unitIdOf(nodeId = edge.source) == receiverUnitId) return emptyList()
    return graph.membersOf(unitId = receiverUnitId).filter { nodeId -> nodeId in reusableNodeIds }
  }

  /** What [edge] says about the cached nodes it feeds: the problem with its provider, or null when it is fine. */
  private fun findingOf(edge: ContinuumWorkflowModel.Edge, context: EdgeContext): Finding? {
    // Rule 1: the provider must offer the exact port this edge reads
    val port = context.cachedOutputs[edge.source]?.get(key = edge.sourceHandle)
    if (port == null || port.status == PortDataStatus.FAILED) return Finding.UNCACHED

    // Rule 2: the provider must not run again. Members of a loop that runs are dropped anyway, so they are exempt.
    val receiverUnitId = context.graph.unitIdOf(nodeId = edge.target)
    val receiverIsRunningLoop = context.graph.isLoopUnit(unitId = receiverUnitId) && edge.target in context.executingNodeIds
    if (receiverIsRunningLoop || edge.source !in context.executingNodeIds) return null
    return if (context.graph.isLoopUnit(unitId = context.graph.unitIdOf(nodeId = edge.source))) {
      Finding.LOOP_RUNS_AGAIN
    } else {
      Finding.PORT_RERUN
    }
  }

  /** What the checker needs to know about the request while judging edges. */
  private class EdgeContext(
    val graph: PartialRunGraph,
    val cachedOutputs: Map<String, Map<String, PortData>>,
    val executingNodeIds: Set<String>,
  )

  /** The kinds of problem a cached node can have, each with the text that says why it cannot be reused. */
  private enum class Finding(val reason: String) {
    UNCACHED("its upstream node(s) %s have no reusable cached result"),
    LOOP_RUNS_AGAIN("its upstream loop(s) %s run again"),
    PORT_RERUN(
      "its upstream node(s) %s run again, because a node that has to run reads a source port of them that is not cached",
    ),
  }

  /** Collects the providers per cached node and kind, and renders them as messages in a stable order. */
  private class Findings {
    private val providers = linkedMapOf<Pair<String, Finding>, MutableSet<String>>()

    fun add(kind: Finding, nodeId: String, providerId: String) {
      providers.getOrPut(key = nodeId to kind) { linkedSetOf() } += providerId
    }

    /** One message per cached node and kind: nodes in the given order, kinds in declaration order, providers sorted. */
    fun messages(nodeIdsInOrder: List<String>): List<String> = nodeIdsInOrder.flatMap { nodeId ->
      Finding.entries.mapNotNull { kind ->
        providers[nodeId to kind]?.let { ids ->
          "Cached output of node '$nodeId' cannot be reused: " + kind.reason.format(ids.sorted())
        }
      }
    }
  }
}
