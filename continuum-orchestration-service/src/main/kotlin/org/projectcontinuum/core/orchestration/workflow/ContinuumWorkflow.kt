package org.projectcontinuum.core.orchestration.workflow

import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity
import org.projectcontinuum.core.commons.constant.TaskQueues.WORKFLOW_TASK_QUEUE
import org.projectcontinuum.core.commons.protocol.progress.ContinuumNodeActivitySignal
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import io.temporal.failure.ApplicationFailure
import io.temporal.spring.boot.WorkflowImpl
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.WorkflowSnapshot

/**
 * Temporal workflow implementation for executing Continuum workflows.
 *
 * This class orchestrates the execution of Continuum workflow graphs, managing the
 * parallel execution of nodes, data flow between nodes, and status reporting.
 * It implements the [IContinuumWorkflow] interface and is registered as a Temporal
 * workflow on the configured task queue.
 *
 * This class is a thin entry point: the run lifecycle (initialization, DAG execution, completion, cancellation
 * and failure handling, query and signals) lives in [ContinuumWorkflowRun], which [PartialWorkflow] reuses.
 *
 * ## Workflow Execution Model
 * The workflow uses a directed acyclic graph (DAG) execution model where:
 * - Nodes are executed when all their parent nodes have completed
 * - Multiple independent nodes can execute in parallel
 * - Data flows through edges connecting node output ports to input ports
 *
 * ## Key Features
 * - **Parallel Execution**: Nodes without dependencies execute concurrently
 * - **Progress Tracking**: Real-time progress updates via Temporal signals
 * - **State Persistence**: Workflow state survives worker failures via Temporal
 * - **Event Publishing**: Status changes are published to Kafka for UI updates
 * - **Error Handling**: Failed nodes are tracked and reported in workflow results
 *
 * ## Temporal Search Attributes
 * - `Continuum:ExecutionStatus` - Tracks workflow execution status
 * - `Continuum:WorkflowFileName` - Identifies the workflow file
 *
 * @author Continuum Team
 * @since 1.0.0
 * @see IContinuumWorkflow
 * @see org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
 * @see IContinuumNodeActivity
 */
@WorkflowImpl(taskQueues = [WORKFLOW_TASK_QUEUE])
class ContinuumWorkflow : IContinuumWorkflow {

  /** The run lifecycle shared with [PartialWorkflow]; owns all run state. */
  private val run = ContinuumWorkflowRun()

  /**
   * Starts the workflow execution: an ordinary run, in which every node executes. See
   * [ContinuumWorkflowRun.execute] for the steps.
   *
   * @param continuumWorkflow The workflow model containing nodes and edges to execute
   * @return Map of node IDs to their output port data
   * @throws ApplicationFailure if any node failed during execution (non-retriable)
   */
  override fun start(
    continuumWorkflow: ContinuumWorkflowModel
  ): Map<String, Map<String, PortData>> {
    return run.execute(continuumWorkflow = continuumWorkflow)
  }

  /** Query: the outputs of the nodes that finished so far. */
  override fun getWorkflowSnapshot(): WorkflowSnapshot = run.snapshot()

  /** Signal: a worker reports the progress of a node it executes. */
  override fun updateNodeProgressSignal(
    continuumNodeActivitySignal: ContinuumNodeActivitySignal
  ) {
    run.updateNodeProgress(continuumNodeActivitySignal = continuumNodeActivitySignal)
  }

  /** Signal: the API server is about to cancel this run. */
  override fun notifyCancelling(reason: String?) {
    run.noteCancelling(reason = reason)
  }

  /** Signal: the API server is about to terminate this run. */
  override fun notifyTerminating(reason: String?) {
    run.noteTerminating(reason = reason)
  }
}
