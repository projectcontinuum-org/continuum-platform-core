package org.projectcontinuum.core.api.server.service

import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.common.SearchAttributes
import org.projectcontinuum.core.api.server.entity.jpa.WorkflowRunEntity
import org.projectcontinuum.core.api.server.model.WorkflowRunData
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.projectcontinuum.core.commons.constant.TaskQueues
import org.projectcontinuum.core.commons.context.ContinuumOwnerContext
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.ExecutionStatus
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.slf4j.LoggerFactory
import java.net.URI
import java.util.UUID

/**
 * The part of starting a run that every kind of run shares: a fresh workflow id, the Temporal options and search
 * attributes, the `PENDING` run row written **before** the start, the owner context for the Temporal headers, and
 * the removal of the row when the start fails. What is started (the stub type and its method) is passed in, so an
 * ordinary start and a partial start use the same code and cannot drift apart.
 *
 * @param workflowClient Temporal client used to build the stub and start the run
 * @param workflowRunRepository where the run row is stored
 */
class WorkflowRunStarter(
  private val workflowClient: WorkflowClient,
  private val workflowRunRepository: WorkflowRunRepository,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(WorkflowRunStarter::class.java)
  }

  /**
   * Records and starts one run owned by [ownedBy].
   *
   * @param stubType the Temporal workflow interface to start
   * @param workflowType the type name stored on the run row
   * @param workflow the workflow; its `name` is the run's URI and the file-name search attribute
   * @param ownedBy the owner of the run
   * @param seededOutputs outputs the run starts with (cached ones of a partial run), shown on the row until the
   *   run's own events replace them with a superset; empty for an ordinary run
   * @param launch performs the asynchronous Temporal start on the given stub and returns its execution
   * @return the workflow id Temporal started
   */
  @Suppress("LongParameterList")
  fun <T : Any> start(
    stubType: Class<T>,
    workflowType: String,
    workflow: ContinuumWorkflowModel,
    ownedBy: String,
    seededOutputs: Map<String, Any>,
    launch: (T) -> WorkflowExecution,
  ): String {
    // Build the stub with the run's id, queue and search attributes
    val workflowId = UUID.randomUUID().toString()
    val stub = workflowClient.newWorkflowStub(
      stubType,
      WorkflowOptions.newBuilder()
        .setWorkflowId(workflowId)
        .setTaskQueue(TaskQueues.WORKFLOW_TASK_QUEUE)
        .setTypedSearchAttributes(
          SearchAttributes.newBuilder()
            .set(IContinuumWorkflow.WORKFLOW_FILE_PATH, workflow.name)
            .set(IContinuumWorkflow.WORKFLOW_STATUS, ExecutionStatus.UNKNOWN.value)
            .build(),
        )
        .build(),
    )

    // Save the run before starting Temporal, so the owner row exists before the first event reaches the
    // message-bridge. It is inserted here and not after the start: once the workflow is running the bridge may
    // already have upserted newer status/outputs, and a later save() would overwrite them.
    workflowRunRepository.save(
      WorkflowRunEntity(
        workflowId = workflowId,
        workflowType = workflowType,
        ownedBy = ownedBy,
        workflowUri = URI.create(workflow.name),
        progressPercentage = 0,
        status = "PENDING",
        data = WorkflowRunData(workflowSnapshot = workflow, nodeToOutputMap = seededOutputs),
      ),
    )

    // Set the owner context so ContinuumContextPropagator carries it into Temporal headers
    ContinuumOwnerContext.set(ownerId = ownedBy)
    val execution: WorkflowExecution = try {
      launch(stub)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      // The workflow never started, so the PENDING row would be an orphan that no event will ever update.
      // Any exception type can come from Temporal (gRPC, timeout, etc.); all need the same cleanup.
      runCatching { workflowRunRepository.deleteById(workflowId) }
        .onFailure { logger.warn("Could not remove the run row of workflow $workflowId after a failed start", it) }
      throw e
    } finally {
      ContinuumOwnerContext.clear()
    }
    return execution.workflowId
  }
}
