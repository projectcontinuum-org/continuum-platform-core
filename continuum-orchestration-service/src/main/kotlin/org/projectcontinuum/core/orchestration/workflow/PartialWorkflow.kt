package org.projectcontinuum.core.orchestration.workflow

import io.temporal.failure.ApplicationFailure
import io.temporal.spring.boot.WorkflowImpl
import io.temporal.workflow.Workflow
import org.projectcontinuum.core.commons.constant.TaskQueues.WORKFLOW_TASK_QUEUE
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.ExecutionStatus
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.WorkflowSnapshot
import org.projectcontinuum.core.commons.protocol.progress.ContinuumNodeActivitySignal
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.projectcontinuum.core.commons.workflow.IPartialWorkflow
import org.projectcontinuum.core.orchestration.workflow.partial.PartialRunPreparer

/**
 * Temporal workflow implementation of [IPartialWorkflow]: a run that reuses cached outputs.
 *
 * It is a separate workflow type from [ContinuumWorkflow] and shares the run lifecycle with it through
 * [ContinuumWorkflowRun]; the query and signals are forwarded unchanged, so the API server and the workers address
 * a partial run exactly like an ordinary one.
 */
@WorkflowImpl(taskQueues = [WORKFLOW_TASK_QUEUE])
class PartialWorkflow : IPartialWorkflow {

  /** The run lifecycle shared with [ContinuumWorkflow]; owns all run state. */
  private val run = ContinuumWorkflowRun()

  /** Validates the request, plans it and marks the model; see [PartialRunPreparer]. */
  private val preparer = PartialRunPreparer()

  override fun runPartial(
    continuumWorkflow: ContinuumWorkflowModel,
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    targetNodeId: String,
  ): Map<String, Map<String, PortData>> {
    // Validate, plan and mark first: a rejected request throws before any stub or status update exists
    val prepared = try {
      preparer.prepare(
        workflow = continuumWorkflow,
        cachedOutputs = nodeToOutputsMap,
        targetNodeId = targetNodeId,
      )
    } catch (rejection: ApplicationFailure) {
      // The run's own failure handling only covers what happens inside execute, so mark the run FAILED here;
      // otherwise run lists would show a rejected run as UNKNOWN forever. Deterministic, hence replay-safe.
      Workflow.upsertTypedSearchAttributes(
        IContinuumWorkflow.WORKFLOW_STATUS
          .valueSet(ExecutionStatus.WORKFLOW_EXECUTION_FAILED.value),
      )
      throw rejection
    }

    // Run the shared lifecycle with the reused outputs, creating stubs only for the nodes that will run
    return run.execute(
      continuumWorkflow = continuumWorkflow,
      seededOutputs = prepared.seededOutputs,
      executeNodeIds = prepared.executeNodeIds,
    )
  }

  /** Query: the outputs of the nodes that finished so far (cached ones included). */
  override fun getWorkflowSnapshot(): WorkflowSnapshot = run.snapshot()

  /** Signal: a worker reports the progress of a node it executes. */
  override fun updateNodeProgressSignal(
    continuumNodeActivitySignal: ContinuumNodeActivitySignal,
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
