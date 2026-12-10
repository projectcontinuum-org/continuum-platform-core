package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.api.server.entity.jpa.WorkflowRunEntity
import org.projectcontinuum.core.api.server.exception.ResourceNotFoundException
import org.projectcontinuum.core.api.server.model.CellDto
import org.projectcontinuum.core.api.server.model.Page
import org.projectcontinuum.core.api.server.repository.NodeOutputIdRules
import org.projectcontinuum.core.api.server.repository.NodeOutputRepository
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.projectcontinuum.core.commons.model.WorkflowRunStatuses
import org.springframework.stereotype.Service

/**
 * Serves node output previews: checks that the caller owns the run, finds the output through the run record and
 * reads one page of it. Only orchestrates; the rules live in [NodeOutputReferenceResolver] and [NodeOutputRepository].
 */
@Service
class NodeOutputService(
  private val nodeOutputRepository: NodeOutputRepository,
  private val workflowRunRepository: WorkflowRunRepository,
) {

  /**
   * Returns one page of a node output, but only if [ownedBy] owns the run.
   *
   * The run's row in `workflow_runs` (primary key = the workflow id `POST /api/v1/workflow` returns, scoped by
   * owner) decides access, and it is read before anything is located, downloaded or read, so nothing about another
   * tenant's run (not even whether it exists) is revealed: an unowned and a nonexistent run are both a
   * [ResourceNotFoundException] with the same message.
   *
   * The output is then located through the reference the worker stored in that row
   * (`{remote}<producerWorkflowId>/<nodeId>/<executionFolder>/output.<port>.parquet`), because every attempt of a node
   * writes into its own execution folder and only the record knows which one the run kept. Only a partial run may refer
   * to another run; its producing run must also be owned by [ownedBy]. A missing or unusable reference, or a producer
   * the caller does not own, is the same 404 "Node output not found" as a missing object, without any storage call.
   *
   * @param ownedBy the caller (`x-continuum-user-id`)
   * @param workflowId the workflow id of the run whose output is read
   * @param nodeId the node that produced the output
   * @param outputId the output port of that node
   * @param page zero-based page number
   * @param pageSize rows per page
   */
  @Suppress("LongParameterList")
  fun getOutput(
    ownedBy: String,
    workflowId: String,
    nodeId: String,
    outputId: String,
    page: Int,
    pageSize: Int,
  ): Page<List<CellDto>> {
    // Ownership first: unknown and other tenants' runs give the same 404
    val run = workflowRunRepository.findByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = ownedBy)
      ?: throw ResourceNotFoundException(message = "Workflow run not found")

    // Validate the request for the owner, so a bad id or page stays a 400 and never turns into "not found"
    NodeOutputIdRules.validateWorkflowId(value = workflowId)
    NodeOutputIdRules.validatePathId(name = "nodeId", value = nodeId)
    NodeOutputIdRules.validatePathId(name = "outputId", value = outputId)
    NodeOutputRepository.validatePaging(page = page, pageSize = pageSize)

    // Locate the output through the run record's stored reference
    val location = NodeOutputReferenceResolver.resolve(
      workflowId = workflowId,
      nodeId = nodeId,
      outputId = outputId,
      fileExtension = nodeOutputRepository.dataFileExtension,
      nodeToOutputMap = run.data.nodeToOutputMap,
      allowCrossRunReference = run.workflowType == WorkflowService.PARTIAL_WORKFLOW_TYPE,
    )

    // A missing output and a foreign/missing producer run give the identical 404, so a tenant cannot probe
    // for other tenants' ids.
    val producingRun = resolveProducingRun(
      location = location,
      requestedWorkflowId = workflowId,
      run = run,
      ownedBy = ownedBy,
    ) ?: throw ResourceNotFoundException(message = "Node output not found")

    // Read it. Only a final run is served from the shared cache: the cache file is never revalidated, and a run that
    // is still going may yet store a newer reference, so its output is read fresh (a conservative rule)
    return nodeOutputRepository.getOutput(
      workflowId = location!!.producerWorkflowId,
      nodeId = nodeId,
      outputId = outputId,
      page = page,
      pageSize = pageSize,
      cacheable = producingRun.status in WorkflowRunStatuses.TERMINAL,
      executionFolder = location.executionFolder,
    )
  }

  /**
   * Returns the run that produced the output, or null when the output reference is missing or the
   * producing run does not belong to the caller.
   */
  private fun resolveProducingRun(
    location: StoredOutputLocation?,
    requestedWorkflowId: String,
    run: WorkflowRunEntity,
    ownedBy: String,
  ): WorkflowRunEntity? {
    if (location == null) return null
    if (location.producerWorkflowId == requestedWorkflowId) return run
    return workflowRunRepository.findByWorkflowIdAndOwnedBy(
      workflowId = location.producerWorkflowId,
      ownedBy = ownedBy,
    )
  }
}
