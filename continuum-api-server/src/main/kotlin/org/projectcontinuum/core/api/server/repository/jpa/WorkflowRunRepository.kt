package org.projectcontinuum.core.api.server.repository.jpa

import org.projectcontinuum.core.api.server.entity.jpa.WorkflowRunEntity
import org.projectcontinuum.core.commons.model.WorkflowRunStatuses
import org.springframework.data.domain.Page
import org.springframework.data.domain.Pageable
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.JpaSpecificationExecutor
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

interface WorkflowRunRepository : JpaRepository<WorkflowRunEntity, String>, JpaSpecificationExecutor<WorkflowRunEntity> {
    fun findByOwnedBy(ownedBy: String): List<WorkflowRunEntity>

    @Query(
        value = "SELECT DISTINCT CAST(w.workflow_uri AS VARCHAR) FROM workflow_runs w WHERE w.owned_by = :ownedBy ORDER BY CAST(w.workflow_uri AS VARCHAR)",
        countQuery = "SELECT COUNT(DISTINCT w.workflow_uri) FROM workflow_runs w WHERE w.owned_by = :ownedBy",
        nativeQuery = true
    )
    fun findDistinctWorkflowUris(@Param("ownedBy") ownedBy: String, pageable: Pageable): Page<String>

    fun existsByWorkflowIdAndOwnedBy(workflowId: String, ownedBy: String): Boolean

    /** The status of the run [workflowId] when [ownedBy] owns it, or null for an unknown or unowned run. */
    @Query("SELECT w.status FROM WorkflowRunEntity w WHERE w.workflowId = :workflowId AND w.ownedBy = :ownedBy")
    fun findStatusByWorkflowIdAndOwnedBy(
        @Param("workflowId") workflowId: String,
        @Param("ownedBy") ownedBy: String
    ): String?

    /**
     * Records that Temporal terminated the run: sets only `status` to `TERMINATED` and `updated_at` to [terminatedAt],
     * so the snapshot and outputs the message-bridge stored stay as they are. A run stuck retrying a workflow task never
     * runs its terminate signal handler, so nothing else would ever write its final status.
     *
     * The first final status wins, as in the message-bridge upsert: a row that is already final
     * ([WorkflowRunStatuses.TERMINAL]: `FINISHED`, `FAILED`, `CANCELLED` or `TERMINATED`) is left untouched, so a run
     * that finished just before the hard stop keeps `FINISHED`, and a healthy run that stored its own `TERMINATED`
     * event still ends exactly once. Only `PENDING`, `STARTED` and `RUNNING` rows change. Returns the number of rows
     * changed (0 or 1).
     */
    @Modifying
    @Transactional
    @Query(
        "UPDATE WorkflowRunEntity w SET w.status = 'TERMINATED', w.updatedAt = :terminatedAt " +
            "WHERE w.workflowId = :workflowId AND w.ownedBy = :ownedBy " +
            "AND w.status NOT IN (${WorkflowRunStatuses.TERMINAL_SQL_LIST})"
    )
    fun markTerminated(
        @Param("workflowId") workflowId: String,
        @Param("ownedBy") ownedBy: String,
        @Param("terminatedAt") terminatedAt: Instant
    ): Int
}
