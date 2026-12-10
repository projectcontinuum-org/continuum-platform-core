package org.projectcontinuum.core.commons.workflow.flowvariable

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.workflow.loop.LoopTopology

/**
 * Collects the flow variables a node inherits from all of its ancestors. Shared by the orchestration service's
 * `WorkflowDagExecutor` (what a dispatched node actually receives during a real run) and the api-server's
 * flow-variable preview endpoint (what a CEL expression at a node could read, computed from whatever outputs the
 * caller already has cached instead of a live run). Moved here from the orchestration service so both callers use
 * the exact same rule instead of two copies drifting apart.
 *
 * Every completed node's `outputs["$variable"]` holds only that node's own variables (what it set, plus the worker's
 * default variables for its run), never the inherited ones. The variables
 * available after node P are its inherited ones overridden by its own:
 *
 * - `own(P)` = `outputs["$variable"]` of P (empty when P has not produced outputs, or ran on a worker older than 0.0.23)
 * - `available(P)` = `inherited(P)` + `own(P)` (P's own value wins)
 * - `inherited(N)` = fan-in merge of `available(parent)` over N's parent edges, then, for every loop around N in which
 *   N is an entry member (outermost loop first), overridden by that loop's carried variables
 *
 * Fan-in merge: parent edges are ordered by the index of their target port in the node's declared inputs, then by
 * `targetHandle`, then by `source`. For each key the first value wins (lowest input port). A later value that is the
 * same JSON value ([FlowVariables.valuesEqual]: numeric-aware, so `5` and `5L` or `1.0` and `1` match) is
 * deduplicated silently; a different later value is a [Conflict].
 *
 * Loops: what the members of a loop set in one iteration reaches the next iteration's entry members (the members with
 * no incoming edge from inside the loop) and overrides what they get from outside. The loop runner keeps these
 * carried variables per loop ([LoopCarriedVariables]) and
 * passes them in `carriedByLoopId`; they are empty before the first iteration. The condition of a loop reads
 * [endOfIterationVariables]. Without loops (the default
 * [LoopTopology.NONE]) the result is exactly the fan-in rule above. The workbench's `FlowVariables.ts`
 * (`inheritedFlowVariables`) mirrors this rule; `loop-carry-cases.json` is the case
 * list both sides are tested against, so change all three together.
 *
 * Pure: reads only the workflow model, the outputs map and the carried maps, so it is deterministic under Temporal
 * replay. A cyclic graph (never produced by a validated workflow, but possible while the editor's preview endpoint is
 * asked about a workflow that is still being edited) cannot loop forever: a node found while already being resolved
 * contributes nothing instead of recursing.
 */
object FlowVariableMerger {

  /** Two parents of [targetNodeId] offered different values for [key]; the value from [keptFromNodeId] was used. */
  data class Conflict(
    val key: String,
    val targetNodeId: String,
    val keptFromNodeId: String,
    val ignoredFromNodeId: String,
  )

  /** The inherited [variables] of one node, and the fan-in [conflicts] found at that node itself. */
  data class Result(
    val variables: Map<String, Any>,
    val conflicts: List<Conflict>,
  )

  /** Where a value in a [DetailedResult] ultimately came from. */
  enum class VariableOrigin {
    /** Set by the node named in [SourcedVariable.sourceId] itself (its own output), never overridden since. */
    ANCESTOR,

    /** Replaced by the carried set of the loop named in [SourcedVariable.sourceId], because the node reading it is
     * one of that loop's entry members. */
    LOOP_CARRIED,
  }

  /** A merged variable's value together with the node ([VariableOrigin.ANCESTOR]) or loop ([VariableOrigin.LOOP_CARRIED]) it ultimately came from. */
  data class SourcedVariable(val value: Any, val sourceId: String, val origin: VariableOrigin)

  /** Same as [Result], but every value keeps its [SourcedVariable] provenance instead of being a plain value. */
  data class DetailedResult(
    val variables: Map<String, SourcedVariable>,
    val conflicts: List<Conflict>,
  )

  /**
   * Returns the flow variables [node] inherits from its ancestors, and the conflicts found when merging its own
   * parents. Conflicts deeper in the graph were already reported when those ancestors were dispatched.
   *
   * [loopTopology] and [carriedByLoopId] (loop id to the variables its members carried out of the previous
   * iterations) add the loop rule; leave both at their defaults for a workflow without loops.
   */
  fun collectInputVariables(
    continuumWorkflow: ContinuumWorkflowModel,
    node: ContinuumWorkflowModel.Node,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    loopTopology: LoopTopology = LoopTopology.NONE,
    carriedByLoopId: Map<String, Map<String, Any>> = emptyMap(),
  ): Result = collectInputVariablesDetailed(
    continuumWorkflow = continuumWorkflow,
    node = node,
    nodeToOutputsMap = nodeToOutputsMap,
    loopTopology = loopTopology,
    carriedByLoopId = carriedByLoopId,
  ).stripped()

  /** Same as [collectInputVariables], but keeps the provenance of every value (for the flow-variable preview endpoint). */
  fun collectInputVariablesDetailed(
    continuumWorkflow: ContinuumWorkflowModel,
    node: ContinuumWorkflowModel.Node,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    loopTopology: LoopTopology = LoopTopology.NONE,
    carriedByLoopId: Map<String, Map<String, Any>> = emptyMap(),
  ): DetailedResult {
    val context = MergeContext(
      continuumWorkflow = continuumWorkflow,
      nodeToOutputsMap = nodeToOutputsMap,
      loopTopology = loopTopology,
      carriedByLoopId = carriedByLoopId,
    )
    return context.inherited(node = node)
  }

  /**
   * The flow variables a loop's condition reads after an iteration: the merge of the variables available from the
   * loop's outside parents (the sources of the edges entering the loop), overridden by the loop's carried variables.
   * For a check before the first iteration the carried variables are empty, so it is the outside part only.
   *
   * When several outside parents set the same name, the entering edges are ordered by the run order of their target
   * member in the loop ([LoopTopology.topologicalOrder]), then by the target's input port index, then `targetHandle`,
   * then source id, and the first value per name wins. A single fan-in order is defined only per node; this extends it
   * to the loop so the condition always reads the variable of the parent that feeds the earliest member.
   */
  fun endOfIterationVariables(
    continuumWorkflow: ContinuumWorkflowModel,
    loopId: String,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    loopTopology: LoopTopology,
    carriedByLoopId: Map<String, Map<String, Any>>,
  ): Result = endOfIterationVariablesDetailed(
    continuumWorkflow = continuumWorkflow,
    loopId = loopId,
    nodeToOutputsMap = nodeToOutputsMap,
    loopTopology = loopTopology,
    carriedByLoopId = carriedByLoopId,
  ).stripped()

  /** Same as [endOfIterationVariables], but keeps the provenance of every value (for the flow-variable preview endpoint). */
  fun endOfIterationVariablesDetailed(
    continuumWorkflow: ContinuumWorkflowModel,
    loopId: String,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    loopTopology: LoopTopology,
    carriedByLoopId: Map<String, Map<String, Any>>,
  ): DetailedResult {
    val context = MergeContext(
      continuumWorkflow = continuumWorkflow,
      nodeToOutputsMap = nodeToOutputsMap,
      loopTopology = loopTopology,
      carriedByLoopId = carriedByLoopId,
    )
    val runPositionByNodeId = loopTopology.topologicalOrder(loopId = loopId).withIndex()
      .associate { (index, nodeId) -> nodeId to index }
    val orderedOutsideParentIds = loopTopology.externalIncomingEdges(loopId = loopId)
      .sortedWith(
        compareBy<ContinuumWorkflowModel.Edge>(
          { edge -> runPositionByNodeId[edge.target] ?: Int.MAX_VALUE },
          { edge -> context.inputPortIndex(nodeId = edge.target, portId = edge.targetHandle) },
          { edge -> edge.targetHandle },
          { edge -> edge.source },
        ),
      )
      .map { edge -> edge.source }
      .distinct()
    val (outsideVariables, conflicts) = context.fanIn(targetNodeId = loopId, orderedParentIds = orderedOutsideParentIds)
    val carried = carriedByLoopId[loopId].orEmpty().mapValues { (_, value) ->
      SourcedVariable(value = value, sourceId = loopId, origin = VariableOrigin.LOOP_CARRIED)
    }
    return DetailedResult(variables = outsideVariables + carried, conflicts = conflicts)
  }

  /** Discards [DetailedResult.variables]' provenance, keeping only the plain values of the existing public contract. */
  private fun DetailedResult.stripped(): Result = Result(variables = variables.mapValues { (_, sourced) -> sourced.value }, conflicts = conflicts)

  /** One merge: the inputs and the memo of `available(P)` per node. */
  private class MergeContext(
    private val continuumWorkflow: ContinuumWorkflowModel,
    private val nodeToOutputsMap: Map<String, Map<String, PortData>>,
    private val loopTopology: LoopTopology,
    private val carriedByLoopId: Map<String, Map<String, Any>>,
  ) {
    private val nodesById = continuumWorkflow.nodes.associateBy { node -> node.id }
    private val availableByNodeId = HashMap<String, Map<String, SourcedVariable>>()

    /** Nodes currently being resolved on this call stack, to stop a cycle instead of recursing forever. */
    private val resolving = HashSet<String>()

    fun inherited(node: ContinuumWorkflowModel.Node): DetailedResult {
      val inputPortIndex = node.data.inputs.orEmpty().keys.withIndex().associate { (index, portId) -> portId to index }
      val orderedParentIds = continuumWorkflow.getParentEdges(node)
        .sortedWith(
          compareBy<ContinuumWorkflowModel.Edge>(
            { edge -> inputPortIndex[edge.targetHandle] ?: Int.MAX_VALUE },
            { edge -> edge.targetHandle },
            { edge -> edge.source },
          ),
        )
        .map { edge -> edge.source }
        .distinct()
      val (fannedIn, conflicts) = fanIn(targetNodeId = node.id, orderedParentIds = orderedParentIds)
      return DetailedResult(variables = withCarriedVariables(nodeId = node.id, fannedIn = fannedIn), conflicts = conflicts)
    }

    fun inputPortIndex(nodeId: String, portId: String): Int {
      val inputPortIds = nodesById[nodeId]?.data?.inputs.orEmpty().keys.toList()
      val index = inputPortIds.indexOf(portId)
      return if (index >= 0) index else Int.MAX_VALUE
    }

    /**
     * First value per key wins, in [orderedParentIds] order; a different later value is a [Conflict]. The conflict
     * always names the immediate parent edges (not the value's ultimate origin further up), exactly as before this
     * class started tracking provenance.
     */
    fun fanIn(targetNodeId: String, orderedParentIds: List<String>): Pair<Map<String, SourcedVariable>, List<Conflict>> {
      val merged = LinkedHashMap<String, SourcedVariable>()
      val immediateParentIdByKey = HashMap<String, String>()
      val conflicts = mutableListOf<Conflict>()
      for (parentId in orderedParentIds) {
        for ((key, sourced) in available(nodeId = parentId)) {
          val existing = merged[key]
          when {
            existing == null -> {
              merged[key] = sourced
              immediateParentIdByKey[key] = parentId
            }

            FlowVariables.valuesEqual(first = existing.value, second = sourced.value) -> Unit

            else -> conflicts += Conflict(
              key = key,
              targetNodeId = targetNodeId,
              keptFromNodeId = immediateParentIdByKey.getValue(key),
              ignoredFromNodeId = parentId,
            )
          }
        }
      }
      return merged to conflicts
    }

    /** `available(P)` = `inherited(P)` + `own(P)`, memoized. */
    private fun available(nodeId: String): Map<String, SourcedVariable> {
      availableByNodeId[nodeId]?.let { memoized -> return memoized }
      // A node already on this resolution path means the graph has a cycle; a validated workflow never does, but the
      // flow-variable preview endpoint may be asked about one that is still being edited. Stop here instead of
      // recursing forever: the node simply contributes nothing.
      if (!resolving.add(nodeId)) return emptyMap()
      val ancestorNode = nodesById[nodeId]
      val inherited = if (ancestorNode == null) emptyMap() else inherited(node = ancestorNode).variables
      // `iteration` is the orchestrator's read-only variable: what a node sets under that name is never inherited
      val own = FlowVariables.extract(nodeToOutputsMap[nodeId].orEmpty()) - FlowVariables.ITERATION
      val ownSourced = own.mapValues { (_, value) -> SourcedVariable(value = value, sourceId = nodeId, origin = VariableOrigin.ANCESTOR) }
      val result = inherited + ownSourced
      resolving.remove(nodeId)
      availableByNodeId[nodeId] = result
      return result
    }

    /** Applies the carried variables of every loop around [nodeId] that it is an entry member of, outermost first. */
    private fun withCarriedVariables(nodeId: String, fannedIn: Map<String, SourcedVariable>): Map<String, SourcedVariable> {
      if (!loopTopology.hasLoops()) return fannedIn
      return loopTopology.enclosingLoops(nodeId = nodeId)
        .filter { loopId -> loopTopology.isEntryMember(nodeId = nodeId, loopId = loopId) }
        .fold(initial = fannedIn) { variables, loopId ->
          val carried = carriedByLoopId[loopId].orEmpty()
          if (carried.isEmpty()) {
            variables
          } else {
            variables + carried.mapValues { (_, value) -> SourcedVariable(value = value, sourceId = loopId, origin = VariableOrigin.LOOP_CARRIED) }
          }
        }
    }
  }
}
