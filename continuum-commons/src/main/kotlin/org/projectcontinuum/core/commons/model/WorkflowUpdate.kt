package org.projectcontinuum.core.commons.model

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

/**
 * One run event as the orchestration service publishes it: the run's status, progress, the workflow with its live
 * node and edge statuses, and the outputs produced so far. The message bridge stores it in `workflow_runs` and
 * forwards it to the browser.
 *
 * Unknown fields are ignored when it is read: during a rolling upgrade an older orchestration service can still
 * send fields that were removed from this class (for example the Temporal execution id it used to carry), and such an
 * event must still be stored instead of failing to deserialize.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class WorkflowUpdate(
  val executionUUID: String,
  val progressPercentage: Int,
  val status: String,
  val nodeToOutputsMap: Map<String, Any>,
  val createdAtTimestampUtc: Long,
  val updatesAtTimestampUtc: Long,
  val workflow: ContinuumWorkflowModel,
  val ownedBy: String,
  val workflowType: String,
  val workflowUri: String,
  val scheduleId: String? = null,
  /** Events recorded in the run's Temporal history so far. Null on events published by an older orchestration service. */
  val historyEventCount: Long? = null,
  /** Temporal's hard cap on the events of one run's history ([HISTORY_EVENT_LIMIT]); the run fails beyond it. */
  val historyEventLimit: Long? = null,
) {
  companion object {
    const val HISTORY_EVENT_LIMIT: Long = 51_200
  }
}
