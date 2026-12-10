package org.projectcontinuum.core.orchestration.workflow

import io.temporal.failure.ActivityFailure
import io.temporal.failure.ApplicationFailure
import io.temporal.failure.CanceledFailure
import io.temporal.workflow.Workflow
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.ExecutionStatus
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.WorkflowSnapshot
import org.projectcontinuum.core.commons.protocol.progress.ContinuumNodeActivitySignal
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.projectcontinuum.core.orchestration.workflow.loop.LoopRuntimeDataInitializer

/**
 * The lifecycle of one workflow run, shared by every workflow type that executes a workflow graph
 * ([ContinuumWorkflow] and [PartialWorkflow]).
 *
 * Temporal registers each workflow implementation class under the names of all the `@WorkflowInterface`s it
 * implements, so a second workflow type cannot simply inherit from [ContinuumWorkflow]: both types would claim the
 * same type name on the worker. The run logic therefore lives here, in a plain workflow-scoped collaborator that each
 * workflow type owns and delegates to; the workflow classes only declare their own entry point and forward the
 * query and signals.
 *
 * One instance serves one run: it holds the run state (outputs, errors, the model being executed) and must be created
 * inside the workflow instance so that it is replayed with it. Everything it does is deterministic.
 *
 * Responsibilities are split across collaborators:
 * - [WorkflowActivityInitializer] resolves task queues and builds per-node activity stubs
 * - [WorkflowDagExecutor] runs the DAG scheduling loop
 * - [WorkflowStatusReporter] publishes Kafka status updates and tracks node/edge animation
 * - [LoopRuntimeDataInitializer] removes submitted loop counts before the initial update
 *
 * ## Temporal Search Attributes
 * - `Continuum:ExecutionStatus` - tracks workflow execution status
 * - `Continuum:WorkflowFileName` - identifies the workflow file
 */
class ContinuumWorkflowRun {

  /** Workflow-scoped logger (compatible with Temporal's replay mechanism) */
  private val logger = Workflow.getLogger(ContinuumWorkflowRun::class.java)

  /** Map of completed node IDs to their output port data */
  private val nodeToOutputsMap = mutableMapOf<String, Map<String, PortData>>()

  /** Map of failed node IDs to their error output data */
  private val nodeErrorsMap = mutableMapOf<String, Map<String, PortData>>()

  /** The currently executing workflow model (for status updates) */
  private var currentRunningWorkflow: ContinuumWorkflowModel? = null

  private var nodeIdToActivityMap: Map<String, IContinuumNodeActivity> = emptyMap()

  private val activityInitializer = WorkflowActivityInitializer()

  /** Clears submitted loop counts before any update can expose the workflow as run state. */
  private val loopRuntimeDataInitializer = LoopRuntimeDataInitializer()

  private val statusReporter = WorkflowStatusReporter(
    currentRunningWorkflow = { currentRunningWorkflow },
    nodeToOutputsMap = nodeToOutputsMap,
    nodeErrorsMap = nodeErrorsMap,
  )

  private val dagExecutor = WorkflowDagExecutor(statusReporter)

  /**
   * Executes the workflow.
   *
   * It performs the following:
   * 1. Starts from [seededOutputs] (empty for an ordinary run) and initializes the run state
   * 2. Publishes the "STARTED" event and updates the Temporal search attribute
   * 3. Executes the workflow DAG via [WorkflowDagExecutor.run]
   * 4. Publishes the final event: FAILED when any node or loop failed, otherwise FINISHED
   * 5. Returns all node outputs or throws an exception if any node failed
   *
   * @param continuumWorkflow The workflow model containing nodes and edges to execute
   * @param seededOutputs Outputs that already exist before the run starts. A node with an entry here is never
   *   scheduled, and its output feeds its children like the output of a node that just ran. The map is copied, so
   *   the caller's map is never mutated.
   * @param executeNodeIds When set, only these nodes get an activity stub: the others never run (reused or not
   *   requested), so they need no task queue. Null (an ordinary run) means every node.
   * @return Map of node IDs to their output port data (the seeded outputs included)
   * @throws ApplicationFailure if any node failed during execution (non-retriable)
   */
  // The catch-all for Exception is intentional: a workflow-level error that is neither a cancellation nor an
  // ActivityFailure must be caught and reported as a FAILED status rather than crashing the workflow task, so the
  // run record and search attribute reflect the failure before the method returns.
  @Suppress("TooGenericExceptionCaught")
  fun execute(
    continuumWorkflow: ContinuumWorkflowModel,
    seededOutputs: Map<String, Map<String, PortData>> = emptyMap(),
    executeNodeIds: Set<String>? = null,
  ): Map<String, Map<String, PortData>> {
    logger.info("Starting workflow run of ${continuumWorkflow.name}")

    // Resolve task queues only for the nodes that will run; the initializer reads nothing but the node list
    val workflowToInitialize = if (executeNodeIds == null) {
      continuumWorkflow
    } else {
      continuumWorkflow.copy(nodes = continuumWorkflow.nodes.filter { node -> node.id in executeNodeIds })
    }
    nodeIdToActivityMap = activityInitializer.initializeNodeActivityStubs(continuumWorkflow = workflowToInitialize)

    try {
      // Initialize workflow state
      currentRunningWorkflow = continuumWorkflow
      nodeToOutputsMap.putAll(seededOutputs)
      // Only orchestration may establish runtime loop counts or effective validated limits.
      loopRuntimeDataInitializer.clearSubmittedValues(workflow = continuumWorkflow)
      statusReporter.publishUpdate(status = "STARTED")

      // Update Temporal search attribute to indicate workflow has started
      Workflow.upsertTypedSearchAttributes(
        IContinuumWorkflow.WORKFLOW_STATUS
          .valueSet(ExecutionStatus.WORKFLOW_EXECUTION_STARTED.value),
      )

      // Execute the workflow DAG
      dagExecutor.run(
        continuumWorkflow = continuumWorkflow,
        nodeIdToActivityMap = nodeIdToActivityMap,
        nodeToOutputsMap = nodeToOutputsMap,
        nodeErrorsMap = nodeErrorsMap,
      )

      publishCompletion()
    } catch (e: CanceledFailure) {
      handleCancellation(e = e)
      throw e
    } catch (e: ActivityFailure) {
      // Activity failures that wrap a cancellation are treated as cancellation; all other activity failures are
      // unexpected workflow-level failures. Node-level activity failures are already caught and converted to node
      // error outputs by the DAG executor, so this branch handles only workflow-level activities.
      if (e.cause is CanceledFailure) {
        handleCancellation(e = e)
      } else {
        handleUnexpectedFailure(e = e)
      }
      throw e
    } catch (e: Exception) {
      // Handle unexpected workflow-level errors; do not rethrow so a non-cancellation failure is reported as
      // a FAILED status, and the ApplicationFailure below carries the node errors if any.
      handleUnexpectedFailure(e = e)
    }

    // If any nodes failed, throw an ApplicationFailure with details
    throwIfNodesFailed()
    return nodeToOutputsMap
  }

  /**
   * Throws a non-retryable `WorkflowExecutionFailed` when any node or loop failed during the run. Called at the end of
   * [execute] so the run record and search attribute already say FAILED; the failure is the signal the api-server
   * and Temporal use to mark the run as failed.
   */
  private fun throwIfNodesFailed() {
    if (nodeErrorsMap.isNotEmpty()) {
      throw ApplicationFailure
        .newNonRetryableFailure(
          "Workflow execution failed",
          "WorkflowExecutionFailed",
          mapOf(
            "nodeErrors" to nodeErrorsMap,
            "nodeToOutputsMap" to nodeToOutputsMap,
          ),
        )
    }
  }

  /**
   * Publishes the end of a run that executed to its end. A run in which any node or loop failed ends FAILED (and
   * [execute] then raises the failure), so the run record says FAILED, as Temporal does; otherwise it ends FINISHED.
   * Both paths upsert the search attribute once, as before; Temporal matches an upsert on replay by its command type,
   * not its value, so a run recorded with the old FINISHED/COMPLETED values still replays.
   */
  private fun publishCompletion() {
    val anyNodeFailed = nodeErrorsMap.isNotEmpty()
    val executionStatus = if (anyNodeFailed) ExecutionStatus.WORKFLOW_EXECUTION_FAILED else ExecutionStatus.WORKFLOW_EXECUTION_COMPLETED
    Workflow.upsertTypedSearchAttributes(
      IContinuumWorkflow.WORKFLOW_STATUS
        .valueSet(executionStatus.value),
    )
    statusReporter.publishUpdate(status = if (anyNodeFailed) "FAILED" else "FINISHED")
  }

  /**
   * Handles workflow cancellation or termination reaching [execute] — either as a direct
   * [CanceledFailure] or one wrapping an [ActivityFailure]. Marks in-progress nodes
   * CANCELLED, pins the search attribute and all subsequent status updates to CANCELLED,
   * and publishes the final event.
   */
  private fun handleCancellation(e: Throwable) {
    logger.warn("Workflow was cancelled or terminated", e)
    statusReporter.markInFlightNodesAs(status = ContinuumWorkflowModel.NodeStatus.CANCELLED)
    Workflow.upsertTypedSearchAttributes(
      IContinuumWorkflow.WORKFLOW_STATUS
        .valueSet(ExecutionStatus.WORKFLOW_EXECUTION_CANCELED.value),
    )
    statusReporter.pinTerminalStatus(status = "CANCELLED")
    statusReporter.publishUpdate(status = "CANCELLED")
  }

  /**
   * Handles unexpected workflow-level failures reaching [execute] (as opposed to node-level
   * failures, which are already converted to node error outputs by [WorkflowDagExecutor]).
   * Marks in-progress nodes FAILED and publishes the failure event.
   */
  private fun handleUnexpectedFailure(e: Throwable) {
    logger.error("Error in executing workflow", e)
    statusReporter.markInFlightNodesAs(status = ContinuumWorkflowModel.NodeStatus.FAILED)
    Workflow.upsertTypedSearchAttributes(
      IContinuumWorkflow.WORKFLOW_STATUS
        .valueSet(ExecutionStatus.WORKFLOW_EXECUTION_FAILED.value),
    )
    statusReporter.publishUpdate(status = "FAILED")
  }

  /**
   * Returns a snapshot of the current workflow state: the outputs of the nodes that finished so far. Answered by
   * the query handler, so it must not change anything.
   */
  fun snapshot(): WorkflowSnapshot = WorkflowSnapshot(
    nodeToOutputsMap = nodeToOutputsMap,
  )

  /**
   * Handles a node progress update reported by the worker that executes it.
   *
   * The progress is stored in the node's data and a status update is published to Kafka.
   *
   * **Note**: This signal can be called frequently, so processing is kept minimal.
   *
   * @param continuumNodeActivitySignal Signal containing node ID and progress info
   */
  fun updateNodeProgress(
    continuumNodeActivitySignal: ContinuumNodeActivitySignal,
  ) {
    val nodeProgress = continuumNodeActivitySignal.nodeProgress
    // Log the progress update
    logger.info("Received node progress signal: ${nodeProgress.progressPercentage}% - ${nodeProgress.message ?: ""}")

    // Find the node and update its progress
    val nodeToUpdate = currentRunningWorkflow?.nodes
      ?.find { it.id == continuumNodeActivitySignal.nodeId }!!
    nodeToUpdate.data.nodeProgress = nodeProgress
    // Only SCHEDULED -> BUSY: a late or retried signal must not overwrite a terminal status
    if (continuumNodeActivitySignal.nodeStatus == ContinuumWorkflowModel.NodeStatus.BUSY &&
      nodeToUpdate.data.status == ContinuumWorkflowModel.NodeStatus.SCHEDULED
    ) {
      statusReporter.setNodeAnimationAndStatus(node = nodeToUpdate, nodeStatus = ContinuumWorkflowModel.NodeStatus.BUSY)
    }

    logger.info("Node id: ${nodeToUpdate.data.id} Node title: ${nodeToUpdate.data.title} Node current progress: ${nodeToUpdate.data.nodeProgress?.progressPercentage ?: "null"}%")

    // Publish updated state to Kafka
    statusReporter.publishUpdate()
  }

  /**
   * Handles the notice the API server sends just before it issues a Temporal `cancel()` request. Pins all
   * subsequent status updates to the real final "CANCELLED" status, closing the window where an in-flight DAG
   * execution iteration or node progress signal could otherwise report a stale "RUNNING" status after
   * cancellation has already been requested.
   *
   * @param reason Optional human-readable reason for the cancellation
   */
  fun noteCancelling(reason: String?) {
    logger.info("Received cancellation notice. Reason: ${reason ?: "none"}")
    statusReporter.pinTerminalStatus(status = "CANCELLED")
    statusReporter.publishUpdate(status = "CANCELLED")
  }

  /**
   * Handles the notice the API server sends just before it issues a Temporal `terminate()` request. Pins all
   * subsequent status updates to the real final "TERMINATED" status and updates the search attribute directly,
   * since this is the only workflow code that will ever run on the termination path — Temporal's `terminate()`
   * gives the workflow no chance to run any code afterward.
   *
   * @param reason Optional human-readable reason for the termination
   */
  fun noteTerminating(reason: String?) {
    logger.info("Received termination notice. Reason: ${reason ?: "none"}")
    statusReporter.pinTerminalStatus(status = "TERMINATED")
    Workflow.upsertTypedSearchAttributes(
      IContinuumWorkflow.WORKFLOW_STATUS
        .valueSet(ExecutionStatus.WORKFLOW_EXECUTION_TERMINATED.value),
    )
    statusReporter.publishUpdate(status = "TERMINATED")
  }
}
