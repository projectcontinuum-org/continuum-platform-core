package org.projectcontinuum.core.orchestration.workflow

import io.temporal.failure.ActivityFailure
import io.temporal.failure.CanceledFailure
import io.temporal.workflow.Async
import io.temporal.workflow.Promise
import io.temporal.workflow.Workflow
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.workflow.flowvariable.FlowVariableMerger
import org.projectcontinuum.core.orchestration.workflow.loop.NodeDispatchPayload
import org.projectcontinuum.core.orchestration.workflow.loop.WorkflowLoops
import org.projectcontinuum.core.orchestration.workflow.loop.WorkflowLoopsFactory

/**
 * Executes a Continuum workflow DAG by dispatching node activities in dependency order,
 * on behalf of a [ContinuumWorkflow].
 *
 * Loops are run by [org.projectcontinuum.core.orchestration.workflow.loop.LoopRunner] through [WorkflowLoops]: on
 * every pass the executor lets the loops advance (start, end or restart an iteration) and passes their readiness gate
 * and carried variables on. A workflow without loops gets [WorkflowLoops.NONE] and takes exactly the old path.
 *
 * @param statusReporter Used to keep node/edge animation state and Kafka status updates
 *   in sync as nodes start and complete.
 * @param loopsFactory Builds the loop runner of a run (default: the process-wide factory).
 */
// The class holds the DAG scheduling loop plus its dispatch, completion and node-input helpers; further splitting
// would scatter tightly-coupled workflow-step logic across files, so the size is accepted here.
@Suppress("LargeClass")
class WorkflowDagExecutor(
  private val statusReporter: WorkflowStatusReporter,
  private val loopsFactory: () -> WorkflowLoopsFactory = { WorkflowLoopsFactory.current },
) {

  private val logger = Workflow.getLogger(WorkflowDagExecutor::class.java)

  /**
   * Executes the workflow DAG by processing nodes in dependency order.
   *
   * This method implements the core workflow execution loop:
   * 1. Find all nodes whose dependencies are satisfied (parents completed)
   * 2. Start those nodes as async activities
   * 3. Wait for any node to complete
   * 4. Update status based on success/failure
   * 5. Repeat until all nodes are processed
   *
   * Nodes are executed in parallel when possible - any nodes whose parent
   * dependencies are satisfied will start concurrently.
   *
   * @param continuumWorkflow The workflow model to execute
   * @param nodeIdToActivityMap Per-node activity stubs, keyed by node instance ID
   * @param nodeToOutputsMap Mutable map this method populates with completed node outputs
   * @param nodeErrorsMap Mutable map this method populates with failed node error outputs
   */
  fun run(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeIdToActivityMap: Map<String, IContinuumNodeActivity>,
    nodeToOutputsMap: MutableMap<String, Map<String, PortData>>,
    nodeErrorsMap: MutableMap<String, Map<String, PortData>>,
  ) {
    // Track running node promises for parallel execution
    val nodeExecutionPromises =
      mutableListOf<Pair<ContinuumWorkflowModel.Node, Promise<IContinuumNodeActivity.NodeActivityOutput>>>()
    val loops = loopsFactory().create(
      workflow = continuumWorkflow,
      nodeToOutputsMap = nodeToOutputsMap,
      nodeErrorsMap = nodeErrorsMap,
      setNodeStatus = { node, status -> statusReporter.setNodeAnimationAndStatus(node = node, nodeStatus = status) },
    )

    do {
      // Find nodes ready to execute (all parents have completed)
      advanceLoops(continuumWorkflow = continuumWorkflow, loops = loops, nodeToOutputsMap = nodeToOutputsMap, nodeErrorsMap = nodeErrorsMap)
      // Start each ready node as an async activity and collect the new promises
      val morePromises = dispatchReadyNodes(
        continuumWorkflow = continuumWorkflow,
        nodeIdToActivityMap = nodeIdToActivityMap,
        nodeToOutputsMap = nodeToOutputsMap,
        nodeErrorsMap = nodeErrorsMap,
        loops = loops,
      )
      nodeExecutionPromises.addAll(morePromises)

      // Publish current state to Kafka
      statusReporter.publishUpdate()

      // Wait for one node to complete and store its result
      if (nodeExecutionPromises.isNotEmpty()) {
        processCompletedNode(
          continuumWorkflow = continuumWorkflow,
          nodeOutput = Promise.anyOf(nodeExecutionPromises.map { it.second }).get(),
          nodeToOutputsMap = nodeToOutputsMap,
          nodeErrorsMap = nodeErrorsMap,
          nodeExecutionPromises = nodeExecutionPromises,
        )
      }
      logger.info("NodeExecutionPromises size: ${nodeExecutionPromises.size}")
      val loopsChanged = advanceLoops(
        continuumWorkflow = continuumWorkflow,
        loops = loops,
        nodeToOutputsMap = nodeToOutputsMap,
        nodeErrorsMap = nodeErrorsMap,
      )
      val hasReadyNodes = NodeReadiness.getReadyNodes(
        continuumWorkflow = continuumWorkflow,
        nodeOutputMap = nodeToOutputsMap,
        nodeErrorsMap = nodeErrorsMap,
        loopGate = loops.gate(),
      ).isNotEmpty()
    } while (hasReadyNodes || nodeExecutionPromises.isNotEmpty() || loopsChanged)
    logger.info("All nodes executed----------------------------------")
  }

  /**
   * Finds every node that is ready to run (all incoming edges delivered), builds its input map, marks it SCHEDULED,
   * and starts it as an async activity. Returns the list of node-promise pairs for the started nodes.
   */
  private fun dispatchReadyNodes(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeIdToActivityMap: Map<String, IContinuumNodeActivity>,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    nodeErrorsMap: Map<String, Map<String, PortData>>,
    loops: WorkflowLoops,
  ): List<Pair<ContinuumWorkflowModel.Node, Promise<IContinuumNodeActivity.NodeActivityOutput>>> {
    val nodesToExecute = NodeReadiness.getReadyNodes(
      continuumWorkflow = continuumWorkflow,
      nodeOutputMap = nodeToOutputsMap,
      nodeErrorsMap = nodeErrorsMap,
      loopGate = loops.gate(),
    )
    logger.info("Nodes to execute: ${nodesToExecute.map { it.id }}")

    return nodesToExecute.map { node ->
      // Gather inputs from parent nodes' outputs
      val nodeInputs = getNodeInputs(
        continuumWorkflow = continuumWorkflow,
        node = node,
        nodeToOutputsMap = nodeToOutputsMap,
        loops = loops,
      )
      // Mark node as scheduled and animate incoming edges; the activity reports BUSY once it starts
      statusReporter.setNodeAnimationAndStatus(node = node, nodeStatus = ContinuumWorkflowModel.NodeStatus.SCHEDULED)
      Pair(node, startNodeActivity(node = node, inputs = nodeInputs, nodeIdToActivityMap = nodeIdToActivityMap))
    }
  }

  /**
   * Starts one node's activity asynchronously, catching [ActivityFailure] to convert it to a node error output
   * (unless the failure wraps a [CanceledFailure], which is rethrown so cancellation propagates to the run handler).
   */
  private fun startNodeActivity(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, PortData>,
    nodeIdToActivityMap: Map<String, IContinuumNodeActivity>,
  ): Promise<IContinuumNodeActivity.NodeActivityOutput> = Async.function {
    try {
      // Workers never see the loop fields (parentId, collapsed): see NodeDispatchPayload
      nodeIdToActivityMap[node.id]!!.run(NodeDispatchPayload.of(node = node), inputs)
    } catch (e: ActivityFailure) {
      if (e.cause is CanceledFailure) {
        // The activity was cancelled as part of workflow cancellation/termination
        // propagating down to it, not an actual node failure. Rethrow so it surfaces
        // to start()'s CanceledFailure/ActivityFailure handling instead of being
        // recorded as a node-level error.
        throw e
      }
      // Convert activity-level failure (e.g., retries exhausted, timeout) to node error
      // This allows the workflow to continue executing other independent nodes
      logger.error("Activity failure for node ${node.id}: ${e.cause?.message ?: e.message}", e)
      IContinuumNodeActivity.NodeActivityOutput(
        nodeId = node.id,
        outputs = mapOf(
          IContinuumNodeActivity.NodeOutputSystemPort.ERROR.key to PortData(
            tableSpec = emptyList(),
            data = "Activity failure: ${e.cause?.message ?: e.message}",
            contentType = "text/plain",
            status = PortDataStatus.FAILED,
          ),
        ),
      )
    }
  }

  /**
   * Handles one completed node: updates its status to SUCCESS or FAILED, stores its outputs or error outputs, and
   * removes the completed promise from the pending list.
   */
  private fun processCompletedNode(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeOutput: IContinuumNodeActivity.NodeActivityOutput,
    nodeToOutputsMap: MutableMap<String, Map<String, PortData>>,
    nodeErrorsMap: MutableMap<String, Map<String, PortData>>,
    nodeExecutionPromises: MutableList<Pair<ContinuumWorkflowModel.Node, Promise<IContinuumNodeActivity.NodeActivityOutput>>>,
  ) {
    val completedNode = continuumWorkflow.nodes.first { it.id == nodeOutput.nodeId }
    if (!nodeOutput.outputs.containsKey(IContinuumNodeActivity.NodeOutputSystemPort.ERROR.key)) {
      // Success: update status and store outputs
      statusReporter.setNodeAnimationAndStatus(node = completedNode, nodeStatus = ContinuumWorkflowModel.NodeStatus.SUCCESS)
      nodeToOutputsMap[nodeOutput.nodeId] = nodeOutput.outputs
    } else {
      // Failure: update status and store error info
      statusReporter.setNodeAnimationAndStatus(node = completedNode, nodeStatus = ContinuumWorkflowModel.NodeStatus.FAILED)
      nodeErrorsMap[nodeOutput.nodeId] = nodeOutput.outputs
    }
    // Remove completed node from pending promises
    nodeExecutionPromises.removeAll { it.first.id == nodeOutput.nodeId }
  }

  /**
   * Gathers input data for a node from its parent nodes' outputs.
   *
   * This method finds all edges connecting to the target node and maps
   * the source node's output port data to the target node's input ports.
   * When any ancestor set flow variables, the variables the node inherits (see [FlowVariableMerger]) are added under
   * the `$variable` system key; otherwise the map holds the data ports only, exactly as before flow variables existed.
   *
   * @param continuumWorkflow The workflow model containing edge definitions
   * @param node The node for which to gather inputs
   * @param nodeToOutputsMap Map of completed node IDs to their outputs
   * @return Map of input port IDs to their [PortData]
   */
  private fun getNodeInputs(
    continuumWorkflow: ContinuumWorkflowModel,
    node: ContinuumWorkflowModel.Node,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    loops: WorkflowLoops,
  ): Map<String, PortData> {
    // Get all edges where this node is the target
    val nodeParentEdges = continuumWorkflow.getParentEdges(node)
    // Map each edge's source output to the target input port
    val nodeInputs = nodeParentEdges.associate { edge ->
      edge.targetHandle to nodeToOutputsMap[edge.source]!![edge.sourceHandle]!!
    }

    val inheritedFlowVariables = FlowVariableMerger.collectInputVariables(
      continuumWorkflow = continuumWorkflow,
      node = node,
      nodeToOutputsMap = nodeToOutputsMap,
      loopTopology = loops.topology,
      carriedByLoopId = loops.carriedByLoopId(),
    )
    inheritedFlowVariables.conflicts.forEach { conflict ->
      logger.warn(
        "Flow variable '{}' reaches node '{}' with different values from '{}' and '{}'; using the value from '{}' (lower input port)",
        conflict.key,
        conflict.targetNodeId,
        conflict.keptFromNodeId,
        conflict.ignoredFromNodeId,
        conflict.keptFromNodeId,
      )
    }
    val iteration = loops.iterationOf(nodeId = node.id)
    val variables = if (iteration == null) {
      inheritedFlowVariables.variables
    } else {
      inheritedFlowVariables.variables + (FlowVariables.ITERATION to iteration)
    }
    if (variables.isEmpty()) {
      return nodeInputs
    }
    return nodeInputs + (
      IContinuumNodeActivity.NodeOutputSystemPort.VARIABLE.key to FlowVariables.toPortData(variables)
      )
  }

  /**
   * Marks the nodes that can never run SKIPPED and lets the loops start, end or restart iterations, until neither
   * changes anything (a skipped node can settle a loop's input, a finished loop can settle a node's input). Returns
   * true when a loop changed. Without loops this is exactly one skip pass.
   */
  private fun advanceLoops(
    continuumWorkflow: ContinuumWorkflowModel,
    loops: WorkflowLoops,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    nodeErrorsMap: Map<String, Map<String, PortData>>,
  ): Boolean {
    var loopsChanged = false
    do {
      markUnrunnableNodesSkipped(
        continuumWorkflow = continuumWorkflow,
        nodeToOutputsMap = nodeToOutputsMap,
        nodeErrorsMap = nodeErrorsMap,
        loops = loops,
      )
      val changedNow = loops.advance()
      loopsChanged = loopsChanged || changedNow
    } while (changedNow)
    return loopsChanged
  }

  /**
   * Marks every node that can never run as SKIPPED, then publishes each finished edge's status:
   * DELIVERED, or BROKEN so the workbench can draw a broken wire. The caller publishes the update.
   */
  private fun markUnrunnableNodesSkipped(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    nodeErrorsMap: Map<String, Map<String, PortData>>,
    loops: WorkflowLoops,
  ) {
    val nodesToSkip = NodeReadiness.getNodesToSkip(
      continuumWorkflow = continuumWorkflow,
      nodeOutputMap = nodeToOutputsMap,
      nodeErrorsMap = nodeErrorsMap,
      loopGate = loops.gate(),
    )
    nodesToSkip.forEach { node ->
      logger.info("Skipping node {}", node.id)
      statusReporter.setNodeAnimationAndStatus(node = node, nodeStatus = ContinuumWorkflowModel.NodeStatus.SKIPPED)
    }
    NodeReadiness.getEdgeStatuses(
      continuumWorkflow = continuumWorkflow,
      nodeOutputMap = nodeToOutputsMap,
      nodeErrorsMap = nodeErrorsMap,
      loopGate = loops.gate(),
    ).forEach { (edge, edgeStatus) ->
      statusReporter.setEdgeStatus(edge = edge, edgeStatus = edgeStatus)
    }
  }
}
