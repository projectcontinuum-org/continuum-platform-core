package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.api.server.exception.ResourceNotFoundException
import org.projectcontinuum.core.api.server.model.CellDto
import org.projectcontinuum.core.api.server.model.Page
import org.projectcontinuum.core.api.server.repository.NodeOutputRepository
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.projectcontinuum.core.commons.model.WorkflowRunStatuses
import org.springframework.stereotype.Service

@Service
class NodeOutputService(
  private val nodeOutputRepository: NodeOutputRepository,
  private val workflowRunRepository: WorkflowRunRepository
) {

  /**
   * Returns one page of a node output, but only if [ownedBy] owns the run.
   *
   * Outputs are stored under the run's workflow id (`{remote}<workflowId>/<nodeId>/output.<port>.parquet`), the id
   * `POST /api/v1/workflow` returns and the primary key of `workflow_runs`. So the row with that key and the caller
   * as owner decides access. The check runs before the output is located, downloaded or read, so nothing about
   * another tenant's run (not even whether it exists) is revealed: an unowned and a nonexistent run are both a
   * [ResourceNotFoundException] with the same message.
   *
   * @param ownedBy the caller (`x-continuum-user-id`)
   * @param workflowId the workflow id of the run whose output is read
   * @param nodeId the node that produced the output
   * @param outputId the output port of that node
   * @param page zero-based page number
   * @param pageSize rows per page
   */
  fun getOutput(
    ownedBy: String,
    workflowId: String,
    nodeId: String,
    outputId: String,
    page: Int,
    pageSize: Int
  ): Page<List<CellDto>> {
    // Ownership first: unknown and other tenants' runs give the same 404
    val status = workflowRunRepository.findStatusByWorkflowIdAndOwnedBy(workflowId = workflowId, ownedBy = ownedBy)
      ?: throw ResourceNotFoundException(message = "Workflow run not found")
    // Only an owned run's output is located and read. A run that is not final may still rewrite this output (every
    // loop iteration and retry writes the same key), so it is read fresh; a final run's output no longer changes.
    return nodeOutputRepository.getOutput(
      workflowId = workflowId,
      nodeId = nodeId,
      outputId = outputId,
      page = page,
      pageSize = pageSize,
      cacheable = status in WorkflowRunStatuses.TERMINAL
    )
  }
}
