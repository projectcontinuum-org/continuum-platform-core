package org.projectcontinuum.core.commons.workflow

import io.temporal.common.SearchAttributeKey
import io.temporal.workflow.WorkflowInterface
import io.temporal.workflow.WorkflowMethod
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData

@WorkflowInterface
interface IContinuumWorkflow : IWorkflowRunControl {
  companion object {
    val WORKFLOW_FILE_PATH: SearchAttributeKey<String> = SearchAttributeKey.forKeyword("Continuum:WorkflowFileName")
    val WORKFLOW_STATUS: SearchAttributeKey<Long> = SearchAttributeKey.forLong("Continuum:ExecutionStatus")
  }

  @WorkflowMethod
  fun start(
    continuumWorkflow: ContinuumWorkflowModel,
  ): Map<String, Map<String, PortData>>
}

/*
temporal operator search-attribute create --name "Continuum:WorkflowFileName" --type "Keyword"
temporal operator search-attribute create --name "Continuum:ExecutionStatus" --type "Int"
 */
