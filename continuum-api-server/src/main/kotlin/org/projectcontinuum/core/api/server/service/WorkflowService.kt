package org.projectcontinuum.core.api.server.service

import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowNotFoundException
import org.projectcontinuum.core.api.server.exception.WorkflowValidationException
import org.projectcontinuum.core.api.server.model.StartPartialWorkflowRequest
import org.projectcontinuum.core.api.server.model.StartWorkflowResponse
import org.projectcontinuum.core.api.server.model.WorkflowValidationResponse
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.validation.WorkflowIssue
import org.projectcontinuum.core.commons.validation.WorkflowValidationResult
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.projectcontinuum.core.commons.workflow.IPartialWorkflow
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Instant

@Service
class WorkflowService(
  val workflowClient: WorkflowClient,
  val workflowRunRepository: WorkflowRunRepository,
  nodeExplorerService: NodeExplorerService,
  private val stopScheduler: WorkflowStopScheduler,
) {

  private val workflowRunValidator = WorkflowRunValidator(nodeExplorerService)
  private val runStarter = WorkflowRunStarter(
    workflowClient = workflowClient,
    workflowRunRepository = workflowRunRepository,
  )
  private val partialRunRequestChecker = PartialRunRequestChecker()
  private val cachedOutputLocationChecker = CachedOutputLocationChecker(
    runOwnership = RunOwnershipLookup { workflowId, ownedBy ->
      workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = ownedBy)
    },
  )

  companion object {
    private val logger = LoggerFactory.getLogger(WorkflowService::class.java)

    /** How long a run gets to handle its stop signal before Temporal stops it. */
    const val STOP_SIGNAL_GRACE_PERIOD_MS = 5000L

    /** The Temporal type name of a partial run, stored as the run row's `workflowType`. */
    const val PARTIAL_WORKFLOW_TYPE = "IPartialWorkflow"
  }

  fun startWorkflow(
    continuumWorkflowModel: ContinuumWorkflowModel,
    ownedBy: String,
  ): StartWorkflowResponse {
    // An invalid graph or node properties (checked against the registry) are a 400, before any row or Temporal workflow exists.
    val warnings = requireValidWorkflow(workflow = continuumWorkflowModel)
    if (warnings.isNotEmpty()) {
      logger.info(
        "Starting workflow '{}' with {} validation warning(s): {}",
        continuumWorkflowModel.name,
        warnings.size,
        warnings.map { it.message },
      )
    }

    // Record the run and start it (shared with the partial start)
    val workflowId = runStarter.start(
      stubType = IContinuumWorkflow::class.java,
      workflowType = IContinuumWorkflow::class.simpleName!!,
      workflow = continuumWorkflowModel,
      ownedBy = ownedBy,
      seededOutputs = emptyMap(),
      launch = { stub -> WorkflowClient.start(stub::start, continuumWorkflowModel) },
    )

    return StartWorkflowResponse(workflowId = workflowId, warnings = warnings)
  }

  /**
   * Starts a [IPartialWorkflow] run: only the target node and the ancestors without a cached output execute.
   *
   * Everything is checked before a run row or a Temporal call exists, in this order, and the first failing stage
   * answers with a 400 listing all its problems: (1) the whole workflow, exactly as a start checks it; (2) the shared
   * partial-run rules (unknown target or cached id, cached entry without a reusable result, target or downstream
   * already has output, a cached node whose upstream node is not cached or runs again, loop rules; ancestors without
   * a cached result and nothing cached below them are not an error, they run); (3) the cached outputs themselves
   * (the locations must be the caller's own runs). The orchestration worker repeats (2) as a second defence.
   *
   * @param request the workflow, the target and the cached outputs
   * @param ownedBy the caller; owns the run and decides which cached locations are acceptable
   * @return the new run's workflow id and the warnings of the workflow check
   * @throws WorkflowValidationException (HTTP 400) when any stage fails
   */
  fun startPartialWorkflow(
    request: StartPartialWorkflowRequest,
    ownedBy: String,
  ): StartWorkflowResponse {
    // Stage 1: the workflow must be runnable on its own
    val warnings = requireValidWorkflow(workflow = request.workflow)

    // Stage 2: the shared partial rules
    val ruleIssues = partialRunRequestChecker.check(
      workflow = request.workflow,
      nodeToOutputsMap = request.nodeToOutputsMap,
      targetNodeId = request.targetNodeId,
    )
    if (ruleIssues.isNotEmpty()) {
      throw WorkflowValidationException(errors = ruleIssues, warnings = warnings)
    }

    // Stage 3: the cached outputs must be the caller's own (tenant check)
    val outputIssues = cachedOutputLocationChecker.check(
      nodeToOutputsMap = request.nodeToOutputsMap,
      ownedBy = ownedBy,
    )
    if (outputIssues.isNotEmpty()) {
      throw WorkflowValidationException(errors = outputIssues, warnings = warnings)
    }

    // Record the run (with the reused outputs already on it) and start it
    val workflowId = runStarter.start(
      stubType = IPartialWorkflow::class.java,
      workflowType = PARTIAL_WORKFLOW_TYPE,
      workflow = request.workflow,
      ownedBy = ownedBy,
      seededOutputs = request.nodeToOutputsMap,
      launch = { stub ->
        WorkflowClient.start(stub::runPartial, request.workflow, request.nodeToOutputsMap, request.targetNodeId)
      },
    )
    return StartWorkflowResponse(workflowId = workflowId, warnings = warnings)
  }

  /**
   * Checks [workflow] exactly as a start would, without starting anything: no run row, no Temporal call. Invalid is a
   * normal result here, so the workbench can show every error and warning while the user is still editing.
   *
   * [ownedBy] is the caller. The static checks do not use it yet; it is in the signature for the planned partial run,
   * which will execute part of the workflow on the caller's behalf to check that properties line up.
   */
  @Suppress("UNUSED_PARAMETER")
  fun validateWorkflow(workflow: ContinuumWorkflowModel, ownedBy: String): WorkflowValidationResponse {
    val result = runValidation(workflow)
    return WorkflowValidationResponse(
      valid = result.valid,
      nodeCount = workflow.nodes.size,
      edgeCount = workflow.edges.size,
      errors = result.errors,
      warnings = result.warnings,
    )
  }

  /** Returns the warnings, or throws [WorkflowValidationException] (HTTP 400) carrying every error. */
  private fun requireValidWorkflow(workflow: ContinuumWorkflowModel): List<WorkflowIssue> {
    val result = runValidation(workflow)
    if (!result.valid) throw WorkflowValidationException(errors = result.errors, warnings = result.warnings)
    return result.warnings
  }

  /** The checks of [WorkflowRunValidator], shared with schedule creation so start, validate and schedule agree. */
  private fun runValidation(workflow: ContinuumWorkflowModel): WorkflowValidationResult = workflowRunValidator.validate(workflow)

  /**
   * Throws [WorkflowNotFoundException] unless [ownedBy] owns the run. Unowned and nonexistent ids are treated
   * identically so a tenant cannot probe for other tenants' workflow ids. This must run before any signal is sent.
   */
  private fun requireOwned(ownedBy: String, workflowId: String) {
    if (!workflowRunRepository.existsByWorkflowIdAndOwnedBy(workflowId, ownedBy)) {
      throw WorkflowNotFoundException(WorkflowExecution.newBuilder().setWorkflowId(workflowId).build(), null, null)
    }
  }

  fun cancelWorkflow(ownedBy: String, workflowId: String, reason: String?) {
    requireOwned(ownedBy, workflowId)
    val stub = workflowClient.newWorkflowStub(IContinuumWorkflow::class.java, workflowId)
    try {
      stub.notifyCancelling(reason)
    } catch (e: WorkflowNotFoundException) {
      throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      // The signal is best-effort; the hard-stop cancel below still runs regardless.
      logger.warn("Failed to signal notifyCancelling for workflow $workflowId, proceeding with cancel anyway", e)
    }
    // Give the workflow a chance to process the signal before the hard-stop is issued.
    stopScheduler.schedule(delayMillis = STOP_SIGNAL_GRACE_PERIOD_MS) {
      try {
        workflowClient.newUntypedWorkflowStub(workflowId).cancel()
      } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        logger.warn("Failed to cancel workflow $workflowId", e)
      }
    }
  }

  fun terminateWorkflow(ownedBy: String, workflowId: String, reason: String?) {
    requireOwned(ownedBy, workflowId)
    val stub = workflowClient.newWorkflowStub(IContinuumWorkflow::class.java, workflowId)
    try {
      stub.notifyTerminating(reason)
    } catch (e: WorkflowNotFoundException) {
      throw e
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      // The signal is best-effort; the hard-stop terminate below still runs regardless.
      logger.warn("Failed to signal notifyTerminating for workflow $workflowId, proceeding with terminate anyway", e)
    }
    // Give the workflow a chance to process the signal before the hard-stop is issued.
    // This matters most for terminate() since it kills the workflow with no chance to
    // run any code afterward.
    stopScheduler.schedule(delayMillis = STOP_SIGNAL_GRACE_PERIOD_MS) {
      terminateAndRecord(ownedBy = ownedBy, workflowId = workflowId, reason = reason)
    }
  }

  /**
   * Terminates the run in Temporal and then records `TERMINATED` on its run row. The run's own signal handler
   * publishes that status normally, but a run that keeps retrying a workflow task (for example a loop check that
   * waits for an evaluation thread, retried minutes apart) runs no code before the hard stop, so without this its
   * record would say `RUNNING` for ever. A run that already ended (Temporal has nothing to terminate) keeps the status
   * it ended with. A row that already has a final status (`FINISHED`, `FAILED`, `CANCELLED` or `TERMINATED`) keeps it,
   * because the first final status wins; so a run that was cancelled and then terminated stays `CANCELLED`.
   */
  private fun terminateAndRecord(ownedBy: String, workflowId: String, reason: String?) {
    try {
      workflowClient.newUntypedWorkflowStub(workflowId).terminate(reason ?: "Terminated via API")
    } catch (@Suppress("SwallowedException") e: WorkflowNotFoundException) {
      // The run ended before the hard stop; its record keeps the final status it reported.
      logger.info("Workflow $workflowId ended before it could be terminated; its run record keeps its final status")
      return
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      logger.warn("Failed to terminate workflow $workflowId", e)
      return
    }
    val changedRows = workflowRunRepository.markTerminated(
      workflowId = workflowId,
      ownedBy = ownedBy,
      terminatedAt = Instant.now(),
    )
    if (changedRows == 0) {
      logger.debug("The run record of workflow {} already has a final status; left unchanged", workflowId)
    }
  }
}
