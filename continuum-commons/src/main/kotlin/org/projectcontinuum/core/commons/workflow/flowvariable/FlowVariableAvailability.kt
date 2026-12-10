package org.projectcontinuum.core.commons.workflow.flowvariable

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.workflow.loop.LoopTopology

/**
 * Answers "what flow variables does this node have, and where do they come from?" for an editor that only has the
 * workflow graph and whichever node outputs it already has cached, not a live run. One rule serves two different
 * places in the workbench:
 *
 * - the CEL condition/property picker, asking what a node **could read as input** before it has run (so its own
 *   output, if any is cached from an earlier run, is not part of the answer); and
 * - the Node Outputs dialog's Flow Variables tab, asking what a node **has** after running: its own variables plus
 *   whatever it inherited, telling the two apart so the UI can label each row "set here", "inherited" or "overrides
 *   inherited".
 *
 * Both are the same computation plus one extra step (folding in the target's own output, see [of]), so one endpoint
 * serves both and the workbench no longer needs its own copy of the merge rule.
 *
 * Reuses [FlowVariableMerger] and [LoopCarriedVariables] (the orchestration service's actual rule) instead of a
 * second copy, so the preview never drifts from what a real run would produce.
 */
object FlowVariableAvailability {

  /** Where the value an [AvailableVariable] carries ultimately came from. */
  enum class VariableScope {
    /** Set by an ancestor node and fanned in along the edges, unchanged since. */
    UPSTREAM,

    /** Overridden by what the enclosing loop's members carried out of a previous iteration (real or approximated,
     * see [of]). */
    LOOP_CARRIED,

    /** Always available inside a loop (or on the loop node itself): the orchestrator's own `iteration` counter. */
    BUILTIN,

    /** The target node set this value itself (found in its own cached output), not inherited from anywhere. */
    OWN,
  }

  /** Whether the target node set this value itself, only inherited it, or did both (and so overrode the inherited one). */
  enum class VariableOrigin {
    /** The target set this value itself; nothing with this name was inherited. */
    SET,

    /** Inherited only; the target did not set a value under this name itself. */
    INHERITED,

    /** The target set this value itself, replacing a different one it would otherwise have inherited. */
    OVERRIDDEN,
  }

  /** One flow variable the target node has, with enough provenance for either the CEL picker or the Flow Variables tab. */
  data class AvailableVariable(
    val name: String,
    val value: Any,
    val sourceNodeId: String,
    val scope: VariableScope,
    val origin: VariableOrigin,
    /** Only set for [VariableOrigin.OVERRIDDEN]: the value the target would have inherited had it not set its own. */
    val inheritedValue: Any? = null,
  )

  /** A name reached the target through two parents with different values; [keptFromNodeId]'s (lower port) was used. */
  data class VariableConflict(
    val name: String,
    val keptFromNodeId: String,
    val ignoredFromNodeId: String,
  )

  /** The full answer for one target node: its variables, the fan-in conflicts found, and two hints for the picker UI. */
  data class Availability(
    val variables: List<AvailableVariable>,
    val conflicts: List<VariableConflict>,
    /** True when nothing but the built-in `iteration` is known (every ancestor is uncached or sets nothing). */
    val onlyBuiltIn: Boolean,
    /** True when a direct or transitive ancestor of the target has no entry at all in `nodeToOutputsMap`, so the
     * variables it may set are unknown and the list could be incomplete. */
    val someAncestorNotRun: Boolean,
  )

  /**
   * Computes [Availability] for [targetNodeId] from [workflow] and [nodeToOutputsMap] (each node's own, un-merged
   * flow-variable output, exactly what the orchestrator stores per node and what a partial run request already
   * carries; anything in it that is not a flow variable is ignored by [FlowVariables.extract]).
   *
   * [targetNodeId] may itself be a loop node: edges never target a loop box directly (loop boxes have no ports), so
   * that case reads the loop's own end-of-iteration variables ([FlowVariableMerger.endOfIterationVariablesDetailed])
   * instead of a regular node's inherited variables ([FlowVariableMerger.collectInputVariablesDetailed]), matching
   * what the loop's own condition sees.
   *
   * Loop carry prefers ground truth: when [nodeToOutputsMap] already holds the loop node's own output (a finished
   * run stores the loop's real carried set there, for display), that is used as is. Only when it is missing (the
   * loop has never run, or the caller is previewing before any run) is the carried set approximated as if the
   * snapshot were the result of exactly one iteration starting from nothing carried
   * ([LoopCarriedVariables.afterIteration] with an empty `previouslyCarried`); accurate for zero or one iterations,
   * a reasonable preview beyond that, but not a literal replay of a many-iteration run.
   *
   * The target's own output (if [nodeToOutputsMap] has one for [targetNodeId]) is folded in last: a name only it
   * sets is [VariableOrigin.SET]; a name it also inherited is [VariableOrigin.OVERRIDDEN] (its own value is shown,
   * [AvailableVariable.inheritedValue] keeps the one it replaced); everything else is [VariableOrigin.INHERITED].
   * This mirrors `own(P)` in [FlowVariableMerger]'s rule, so it is read without stripping `iteration`: a loop member's
   * stored own output carries the real `iteration` it ran at, which the Flow Variables tab shows like any other value
   * it "set".
   *
   * The built-in `iteration` counter is added (with a representative value of `1` when no run clarifies it, see
   * below) whenever [targetNodeId] is a loop node or has at least one enclosing loop; never at the top level,
   * matching the orchestrator where `iteration` only exists inside a loop. When the target's own cached output
   * already carries a real `iteration` (it has actually run), that real value is shown instead of the placeholder,
   * still with [VariableScope.BUILTIN].
   */
  fun of(
    workflow: ContinuumWorkflowModel,
    targetNodeId: String,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
  ): Availability {
    // Build the loop structure once; every lookup below (carry, entry membership, enclosing loops) is served from it.
    val topology = LoopTopology.of(workflow = workflow)
    val carriedByLoopId = topology.loopIds.associateWith { loopId -> carriedVariablesOf(loopId = loopId, topology = topology, nodeToOutputsMap = nodeToOutputsMap) }

    // A loop node has no incoming edges in the model, so it needs the end-of-iteration rule; any other node uses the
    // regular fan-in-over-ancestors rule.
    val isLoopTarget = topology.isLoop(nodeId = targetNodeId)
    val detailed = if (isLoopTarget) {
      FlowVariableMerger.endOfIterationVariablesDetailed(
        continuumWorkflow = workflow,
        loopId = targetNodeId,
        nodeToOutputsMap = nodeToOutputsMap,
        loopTopology = topology,
        carriedByLoopId = carriedByLoopId,
      )
    } else {
      val targetNode = workflow.nodes.firstOrNull { node -> node.id == targetNodeId }
        ?: return Availability(variables = emptyList(), conflicts = emptyList(), onlyBuiltIn = true, someAncestorNotRun = false)
      FlowVariableMerger.collectInputVariablesDetailed(
        continuumWorkflow = workflow,
        node = targetNode,
        nodeToOutputsMap = nodeToOutputsMap,
        loopTopology = topology,
        carriedByLoopId = carriedByLoopId,
      )
    }

    // The target's own cached output, read raw (not stripped of `iteration`): see KDoc above.
    val own = FlowVariables.extract(ports = nodeToOutputsMap[targetNodeId].orEmpty())

    // Build the three kinds of variable rows (inherited, set-only, built-in) from the merge result and the
    // target's own output, then assemble the final Availability.
    val rows = buildVariableRows(
      detailed = detailed,
      own = own,
      isLoopTarget = isLoopTarget,
      targetNodeId = targetNodeId,
      topology = topology,
    )

    val conflicts = detailed.conflicts.map { conflict ->
      VariableConflict(name = conflict.key, keptFromNodeId = conflict.keptFromNodeId, ignoredFromNodeId = conflict.ignoredFromNodeId)
    }
    val onlyBuiltIn = rows.inheritedRows.isEmpty() && rows.setOnlyRows.isEmpty()
    return Availability(
      variables = rows.inheritedRows + rows.setOnlyRows + rows.builtinRows,
      conflicts = conflicts,
      onlyBuiltIn = onlyBuiltIn,
      someAncestorNotRun = hasUncachedAncestor(workflow = workflow, topology = topology, targetNodeId = targetNodeId, nodeToOutputsMap = nodeToOutputsMap),
    )
  }

  /** The three variable-row lists built from the merge result and the target's own output. */
  private data class VariableRows(
    val inheritedRows: List<AvailableVariable>,
    val setOnlyRows: List<AvailableVariable>,
    val builtinRows: List<AvailableVariable>,
  )

  /**
   * Builds the inherited, set-only and built-in variable rows. Each row is an [AvailableVariable] with the
   * right origin (INHERITED, OVERRIDDEN, SET or BUILTIN) and scope.
   */
  private fun buildVariableRows(
    detailed: FlowVariableMerger.DetailedResult,
    own: Map<String, Any>,
    isLoopTarget: Boolean,
    targetNodeId: String,
    topology: LoopTopology,
  ): VariableRows {
    // Every inherited name, folded with the target's own value where it set one too.
    val inheritedRows = detailed.variables.map { (name, sourced) ->
      val ownValue = own[name]
      if (ownValue == null) {
        AvailableVariable(name = name, value = sourced.value, sourceNodeId = sourced.sourceId, scope = sourced.origin.toScope(), origin = VariableOrigin.INHERITED)
      } else {
        AvailableVariable(name = name, value = ownValue, sourceNodeId = targetNodeId, scope = VariableScope.OWN, origin = VariableOrigin.OVERRIDDEN, inheritedValue = sourced.value)
      }
    }
    // Names the target set itself and never inherited at all. `iteration` is excluded here: it always goes through
    // builtinRows below instead (which already prefers the target's own real value when there is one), so it is
    // never listed twice.
    val setOnlyRows = own.filterKeys { name -> name !in detailed.variables && name != FlowVariables.ITERATION }
      .map { (name, value) -> AvailableVariable(name = name, value = value, sourceNodeId = targetNodeId, scope = VariableScope.OWN, origin = VariableOrigin.SET) }

    // `iteration` is never one of own(P)'s keys inside the merge (FlowVariableMerger strips it there), but the
    // target's own raw output can carry its real, already-ran value; prefer that over the static placeholder.
    val innermostLoopId = if (isLoopTarget) targetNodeId else topology.enclosingLoops(nodeId = targetNodeId).lastOrNull()
    val builtinRows = if (innermostLoopId == null) {
      emptyList()
    } else {
      val realIteration = own[FlowVariables.ITERATION]
      listOf(
        AvailableVariable(
          name = FlowVariables.ITERATION,
          value = realIteration ?: 1,
          sourceNodeId = if (realIteration == null) innermostLoopId else targetNodeId,
          scope = VariableScope.BUILTIN,
          origin = if (realIteration == null) VariableOrigin.INHERITED else VariableOrigin.SET,
        ),
      )
    }
    return VariableRows(inheritedRows = inheritedRows, setOnlyRows = setOnlyRows, builtinRows = builtinRows)
  }

  private fun FlowVariableMerger.VariableOrigin.toScope(): VariableScope = when (this) {
    FlowVariableMerger.VariableOrigin.ANCESTOR -> VariableScope.UPSTREAM
    FlowVariableMerger.VariableOrigin.LOOP_CARRIED -> VariableScope.LOOP_CARRIED
  }

  /** The ground-truth carried set from a finished run's stored loop output, or the one-iteration approximation. */
  private fun carriedVariablesOf(loopId: String, topology: LoopTopology, nodeToOutputsMap: Map<String, Map<String, PortData>>): Map<String, Any> {
    val stored = FlowVariables.extract(ports = nodeToOutputsMap[loopId].orEmpty())
    if (stored.isNotEmpty()) return stored
    return LoopCarriedVariables.afterIteration(
      loopId = loopId,
      loopTopology = topology,
      previouslyCarried = emptyMap(),
      nodeToOutputsMap = nodeToOutputsMap,
    )
  }

  /**
   * True when a node the target depends on (transitively, following edges upward; for a loop target, also its
   * members and their own ancestors) has no entry at all in [nodeToOutputsMap]. A conservative, graph-only check: it
   * does not know whether a cached entry actually set anything, only whether the node ran at all.
   */
  private fun hasUncachedAncestor(
    workflow: ContinuumWorkflowModel,
    topology: LoopTopology,
    targetNodeId: String,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
  ): Boolean {
    val parentsByNodeId = workflow.edges.groupBy({ edge -> edge.target }, { edge -> edge.source })
    val startIds = if (topology.isLoop(nodeId = targetNodeId)) {
      topology.descendants(loopId = targetNodeId).filter { memberId -> !topology.isLoop(nodeId = memberId) }
    } else {
      listOf(targetNodeId)
    }
    val visited = HashSet<String>()
    val queue = ArrayDeque(startIds)
    while (queue.isNotEmpty()) {
      val nodeId = queue.removeFirst()
      if (!visited.add(nodeId)) continue
      for (parentId in parentsByNodeId[nodeId].orEmpty()) {
        if (parentId == targetNodeId) continue // The target itself is not its own ancestor.
        if (parentId !in nodeToOutputsMap) return true
        queue.addLast(parentId)
      }
    }
    return false
  }
}
