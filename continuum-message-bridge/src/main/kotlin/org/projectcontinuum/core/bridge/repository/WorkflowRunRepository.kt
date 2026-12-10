package org.projectcontinuum.core.bridge.repository

import org.projectcontinuum.core.bridge.entity.WorkflowRunEntity
import org.projectcontinuum.core.commons.model.WorkflowRunStatuses
import org.springframework.data.jdbc.repository.query.Modifying
import org.springframework.data.jdbc.repository.query.Query
import org.springframework.data.repository.CrudRepository
import java.time.Instant

interface WorkflowRunRepository : CrudRepository<WorkflowRunEntity, String> {
  /**
   * Inserts or updates the run row (keyed by the workflow id) from one run event.
   *
   * The first final status wins: a row whose status is final ([WorkflowRunStatuses.TERMINAL]) accepts only an event
   * with the same status, which refreshes its data and snapshot; any other event is ignored. A row that is not final
   * yet applies every event.
   *
   * Why that is safe: the events of one run are ordered, because the Kafka key is the workflow id. After a stop
   * signal the orchestration service pins every later event to the same final status. The only other writer of the
   * status is the api-server, which records `TERMINATED` itself once Temporal has terminated a run that could not
   * report it (a run stuck retrying a workflow task), and an event that run published earlier may still reach the
   * bridge afterwards; it must not turn the record back to `RUNNING` or into another final status. The accepted
   * consequence is that an operator-side Temporal reset of a finished run is not reflected in its record.
   *
   * @return the number of rows written (0 when the event was ignored)
   */
  // The parameters are SQL bind parameters, each mapping to a :named placeholder in the @Query above. Grouping them
  // into a data class would require SpEL (#{} syntax) that the rest of the data layer does not use, so the
  // parameter count is accepted here rather than hidden behind indirection.
  @Suppress("LongParameterList")
  @Modifying
  @Query(
    """
    INSERT INTO workflow_runs (workflow_id, workflow_type, owned_by, workflow_uri, schedule_id, progress_percentage, status, data, created_at, updated_at)
    VALUES (:workflowId, :workflowType, :ownedBy, :workflowUri, CAST(:scheduleId AS UUID), :progressPercentage, :status, CAST(:data AS JSONB), :updatedAt, :updatedAt)
    ON CONFLICT (workflow_id) DO UPDATE SET
      progress_percentage = EXCLUDED.progress_percentage,
      status = EXCLUDED.status,
      data = EXCLUDED.data,
      updated_at = EXCLUDED.updated_at
    WHERE workflow_runs.status NOT IN (${WorkflowRunStatuses.TERMINAL_SQL_LIST})
      OR EXCLUDED.status = workflow_runs.status;
  """,
  )
  fun upsert(
    workflowId: String,
    workflowType: String,
    ownedBy: String,
    workflowUri: String,
    scheduleId: String?,
    progressPercentage: Int,
    status: String,
    data: String,
    updatedAt: Instant,
  ): Int
}
