package org.projectcontinuum.core.orchestration.workflow

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.EdgeStatus
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.NodeStatus
import org.projectcontinuum.core.commons.model.LoopNode
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.orchestration.workflow.loop.LoopReadinessGate
import org.projectcontinuum.core.orchestration.workflow.loop.LoopReadinessGate.LoopEdgeVerdict

/**
 * The output and error maps plus the node-id lookup that readiness decisions read, grouped to keep the parameter
 * lists short. All maps are read-only here: readiness never mutates the model or the outputs.
 */
internal data class ReadinessContext(
  val nodesById: Map<String, ContinuumWorkflowModel.Node>,
  val nodeOutputMap: Map<String, Map<String, PortData>>,
  val nodeErrorsMap: Map<String, Map<String, PortData>>,
)

/**
 * Pure readiness/skip decisions for [WorkflowDagExecutor]. Nothing here mutates the model or
 * the output maps, so decisions depend only on the workflow model and the two output maps
 * (safe under Temporal replay).
 *
 * Loops: every function takes a [LoopReadinessGate] (default [LoopReadinessGate.NONE], which changes nothing). It
 * holds edges that leave an unfinished loop back and keeps nodes of inactive loops out of the decisions. Loop nodes
 * themselves are never ready or skipped here (the loop runner owns their status).
 */
// The object holds the tightly-coupled readiness and skip-decision functions that the DAG executor calls together
// on every pass; splitting them across files would scatter logic that reads the same model and output maps.
@Suppress("LargeClass")
internal object NodeReadiness {

  /**
   * Loop nodes are never ready and never skipped here: they have no activity, and the loop runner owns their status.
   * Their members are decided like any node (subject to [LoopReadinessGate]).
   */
  private fun isDecidedByLoopRunner(node: ContinuumWorkflowModel.Node) = LoopNode.isLoop(node = node)

  /** A node that has not started, finished, failed or been skipped. */
  private fun isUntouched(
    node: ContinuumWorkflowModel.Node,
    readiness: ReadinessContext,
  ) = node.data.status == null &&
    !readiness.nodeOutputMap.containsKey(node.id) &&
    !readiness.nodeErrorsMap.containsKey(node.id)

  private fun hasUnconnectedInput(
    continuumWorkflow: ContinuumWorkflowModel,
    node: ContinuumWorkflowModel.Node,
  ): Boolean {
    val parentEdges = continuumWorkflow.getParentEdges(node)
    return node.data.inputs?.any { input -> parentEdges.none { it.targetHandle == input.key } } ?: false
  }

  /** Returns the edge's status, or `null` while its source (or a loop it leaves) has not finished. */
  private fun edgeStatus(
    edge: ContinuumWorkflowModel.Edge,
    readiness: ReadinessContext,
    loopGate: LoopReadinessGate,
    nodeIdsSkippedInThisPass: Set<String> = emptySet(),
  ): EdgeStatus? {
    when (loopGate.edgeVerdict(edge = edge)) {
      LoopEdgeVerdict.PENDING -> return null
      LoopEdgeVerdict.BROKEN -> return EdgeStatus.BROKEN
      LoopEdgeVerdict.JUDGE_BY_SOURCE -> Unit
    }
    val sourceStatus = readiness.nodesById[edge.source]?.data?.status
    val sourceOutputs = readiness.nodeOutputMap[edge.source]
    return when {
      readiness.nodeErrorsMap.containsKey(edge.source) ||
        sourceStatus == NodeStatus.FAILED ||
        sourceStatus == NodeStatus.SKIPPED ||
        edge.source in nodeIdsSkippedInThisPass -> EdgeStatus.BROKEN

      sourceOutputs == null -> null

      sourceOutputs.containsKey(edge.sourceHandle) -> EdgeStatus.DELIVERED

      else -> EdgeStatus.BROKEN
    }
  }

  /**
   * Extension point: whether [node] can still run when its incoming [edge] is broken (the source
   * failed, was skipped, or did not produce the port). Always false for now. Branch conditions
   * (task 10) can return true here; such a node then runs without data on that input port.
   */
  @Suppress("UNUSED_PARAMETER", "FunctionOnlyReturningConstant")
  private fun toleratesBrokenEdge(
    node: ContinuumWorkflowModel.Node,
    edge: ContinuumWorkflowModel.Edge,
  ): Boolean = false

  /**
   * Returns the untouched nodes whose every incoming edge has delivered its port (or is broken
   * and tolerated by [toleratesBrokenEdge]), in `continuumWorkflow.nodes` list order.
   */
  fun getReadyNodes(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeOutputMap: Map<String, Map<String, PortData>>,
    nodeErrorsMap: Map<String, Map<String, PortData>>,
    loopGate: LoopReadinessGate = LoopReadinessGate.NONE,
  ): List<ContinuumWorkflowModel.Node> {
    val readiness = ReadinessContext(
      nodesById = continuumWorkflow.nodes.associateBy { it.id },
      nodeOutputMap = nodeOutputMap,
      nodeErrorsMap = nodeErrorsMap,
    )
    return continuumWorkflow.nodes.filter { node ->
      if (isDecidedByLoopRunner(node = node)) return@filter false
      if (!isUntouched(node = node, readiness = readiness)) {
        return@filter false
      }
      if (!loopGate.isEligible(nodeId = node.id)) return@filter false
      if (hasUnconnectedInput(continuumWorkflow = continuumWorkflow, node = node)) return@filter false
      continuumWorkflow.getParentEdges(node).all { edge ->
        when (edgeStatus(edge = edge, readiness = readiness, loopGate = loopGate)) {
          EdgeStatus.DELIVERED -> true
          EdgeStatus.BROKEN -> toleratesBrokenEdge(node = node, edge = edge)
          null -> false
        }
      }
    }
  }

  /**
   * Returns the nodes that can never run: untouched nodes with an unconnected declared input, or
   * with a broken incoming edge that [toleratesBrokenEdge] does not accept. Applied transitively,
   * including nodes found skippable in this same pass. Result is in `continuumWorkflow.nodes` order.
   */
  fun getNodesToSkip(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeOutputMap: Map<String, Map<String, PortData>>,
    nodeErrorsMap: Map<String, Map<String, PortData>>,
    loopGate: LoopReadinessGate = LoopReadinessGate.NONE,
  ): List<ContinuumWorkflowModel.Node> {
    val readiness = ReadinessContext(
      nodesById = continuumWorkflow.nodes.associateBy { it.id },
      nodeOutputMap = nodeOutputMap,
      nodeErrorsMap = nodeErrorsMap,
    )
    val skippedNodeIds = computeSkippableNodeIds(
      continuumWorkflow = continuumWorkflow,
      readiness = readiness,
      loopGate = loopGate,
    )
    return continuumWorkflow.nodes.filter { it.id in skippedNodeIds }
  }

  /**
   * Fixpoint computation of the set of node ids that can never run: untouched nodes with an unconnected declared
   * input, or a broken incoming edge that [toleratesBrokenEdge] does not accept, including nodes found skippable
   * in this same pass. The loop iterates because list order is not necessarily topological.
   */
  private fun computeSkippableNodeIds(
    continuumWorkflow: ContinuumWorkflowModel,
    readiness: ReadinessContext,
    loopGate: LoopReadinessGate,
  ): Set<String> {
    val skippedNodeIds = mutableSetOf<String>()
    var changed = true
    // Fixpoint: list order is not necessarily topological, so a skip may settle another node's input.
    while (changed) {
      changed = false
      continuumWorkflow.nodes.forEach { node ->
        if (node.id in skippedNodeIds) return@forEach
        if (isDecidedByLoopRunner(node = node)) return@forEach
        if (!isUntouched(node = node, readiness = readiness)) return@forEach
        if (!loopGate.isEligible(nodeId = node.id)) return@forEach
        if (cannotRun(
            node = node,
            continuumWorkflow = continuumWorkflow,
            readiness = readiness,
            loopGate = loopGate,
            skippedNodeIds = skippedNodeIds,
          )
        ) {
          skippedNodeIds.add(node.id)
          changed = true
        }
      }
    }
    return skippedNodeIds
  }

  /**
   * Returns true when a node can never run: it has an unconnected declared input, or an incoming edge that is
   * broken (source failed, skipped, or did not produce the port) and is not tolerated by [toleratesBrokenEdge].
   * Nodes already known to be skipped in this pass count as broken sources, so the decision is transitive.
   */
  private fun cannotRun(
    node: ContinuumWorkflowModel.Node,
    continuumWorkflow: ContinuumWorkflowModel,
    readiness: ReadinessContext,
    loopGate: LoopReadinessGate,
    skippedNodeIds: Set<String>,
  ): Boolean {
    if (hasUnconnectedInput(continuumWorkflow = continuumWorkflow, node = node)) return true
    return continuumWorkflow.getParentEdges(node).any { edge ->
      val status = edgeStatus(
        edge = edge,
        readiness = readiness,
        loopGate = loopGate,
        nodeIdsSkippedInThisPass = skippedNodeIds,
      )
      status == EdgeStatus.BROKEN && !toleratesBrokenEdge(node = node, edge = edge)
    }
  }

  /**
   * Returns the status of every edge whose source has finished (edges still pending are left
   * out), in `continuumWorkflow.edges` order. Reads node statuses, so call it after the nodes
   * from [getNodesToSkip] are marked SKIPPED.
   */
  fun getEdgeStatuses(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeOutputMap: Map<String, Map<String, PortData>>,
    nodeErrorsMap: Map<String, Map<String, PortData>>,
    loopGate: LoopReadinessGate = LoopReadinessGate.NONE,
  ): List<Pair<ContinuumWorkflowModel.Edge, EdgeStatus>> {
    val readiness = ReadinessContext(
      nodesById = continuumWorkflow.nodes.associateBy { it.id },
      nodeOutputMap = nodeOutputMap,
      nodeErrorsMap = nodeErrorsMap,
    )
    return continuumWorkflow.edges.mapNotNull { edge ->
      edgeStatus(edge = edge, readiness = readiness, loopGate = loopGate)
        ?.let { status -> edge to status }
    }
  }
}
