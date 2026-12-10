package org.projectcontinuum.core.api.server.repository

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.projectcontinuum.core.api.server.openapi.FullContextWithoutExternalSystems
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowRunRepository
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestConstructor.AutowireMode
import java.sql.Timestamp
import java.time.Instant
import kotlin.test.assertEquals

/**
 * The query that records a terminated run, run against a real table (H2 in PostgreSQL mode). A run that is stuck
 * retrying a workflow task never publishes its final status, so after Temporal has terminated it the API server writes
 * `TERMINATED` itself. It must change only the status and the end time, only for the owner's row, and only while the
 * run is not final: the first final status wins, so a `FINISHED`, `FAILED`, `CANCELLED` or `TERMINATED` row stays.
 */
@SpringBootTest(
  properties = [
    FullContextWithoutExternalSystems.MAIN_APPLICATION_YML,
    "spring.datasource.url=jdbc:h2:mem:run-termination;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
    FullContextWithoutExternalSystems.H2_DRIVER,
    FullContextWithoutExternalSystems.H2_USER,
    FullContextWithoutExternalSystems.H2_PASSWORD,
    FullContextWithoutExternalSystems.H2_DIALECT,
    FullContextWithoutExternalSystems.NO_SCHEMA_INIT,
    FullContextWithoutExternalSystems.NO_MINIO_BUCKET_INIT,
    FullContextWithoutExternalSystems.TEMPORAL_TARGET,
  ],
)
@TestConstructor(autowireMode = AutowireMode.ALL)
class WorkflowRunTerminationRecordTest(
  private val workflowRunRepository: WorkflowRunRepository,
  private val jdbcTemplate: JdbcTemplate,
) : FullContextWithoutExternalSystems() {

  private val lastEventAt: Instant = Instant.parse("2026-11-26T06:41:05Z")
  private val snapshot = """{"workflowSnapshot":{"version":1,"name":"loops.cwf"},"nodeToOutputMap":{"L1":{}}}"""

  @BeforeEach
  fun createTable() {
    jdbcTemplate.execute("DROP TABLE IF EXISTS workflow_runs")
    jdbcTemplate.execute(
      """
      CREATE TABLE workflow_runs (
          workflow_id         VARCHAR(255) PRIMARY KEY,
          workflow_type       VARCHAR(255) NOT NULL,
          owned_by            VARCHAR(255) NOT NULL,
          workflow_uri        VARCHAR(2048) NOT NULL,
          schedule_id         UUID,
          progress_percentage INT          NOT NULL DEFAULT 0,
          status              VARCHAR(50)  NOT NULL DEFAULT 'PENDING',
          data                VARCHAR(4000) NOT NULL DEFAULT '{}',
          created_at          TIMESTAMP WITH TIME ZONE NOT NULL,
          updated_at          TIMESTAMP WITH TIME ZONE NOT NULL
      )
      """.trimIndent(),
    )
  }

  private fun insertRun(workflowId: String, ownedBy: String, status: String) {
    jdbcTemplate.update(
      "INSERT INTO workflow_runs (workflow_id, workflow_type, owned_by, workflow_uri, progress_percentage, " +
        "status, data, created_at, updated_at) VALUES (?, 'IContinuumWorkflow', ?, 'loops.cwf', 83, ?, ?, ?, ?)",
      workflowId,
      ownedBy,
      status,
      snapshot,
      Timestamp.from(lastEventAt),
      Timestamp.from(lastEventAt),
    )
  }

  private fun column(workflowId: String, name: String): Any? = jdbcTemplate.queryForMap("SELECT * FROM workflow_runs WHERE workflow_id = ?", workflowId)[name]

  /** Rows whose `updated_at` is still the time of the run's last event. */
  private fun rowsStillAtLastEvent(): Long = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM workflow_runs WHERE updated_at = ?", Long::class.java, Timestamp.from(lastEventAt))!!

  @ParameterizedTest
  @ValueSource(strings = ["PENDING", "STARTED", "RUNNING"])
  fun `a record that is not final becomes terminated with the end time, and its snapshot and progress are kept`(
    currentStatus: String,
  ) {
    // Given a record of a run that has not ended
    insertRun(workflowId = "stuck", ownedBy = "alice", status = currentStatus)
    val terminatedAt = Instant.parse("2026-11-26T06:42:59.123Z")

    // When Temporal has terminated it and the api-server records that
    val changedRows = workflowRunRepository.markTerminated(workflowId = "stuck", ownedBy = "alice", terminatedAt = terminatedAt)

    // Then only the status and the end time change
    assertEquals(expected = 1, actual = changedRows)
    assertEquals(expected = "TERMINATED", actual = column(workflowId = "stuck", name = "STATUS"))
    assertEquals(expected = 0L, actual = rowsStillAtLastEvent(), message = "the end time is written")
    assertEquals(expected = snapshot, actual = column(workflowId = "stuck", name = "DATA"))
    assertEquals(expected = 83, actual = column(workflowId = "stuck", name = "PROGRESS_PERCENTAGE"))
  }

  @ParameterizedTest
  @ValueSource(strings = ["FINISHED", "FAILED", "CANCELLED", "TERMINATED"])
  fun `a record that already has a final status keeps it and is not written again`(finalStatus: String) {
    // Given a run whose record already reached a final status (it ended before the hard stop landed)
    insertRun(workflowId = "ended", ownedBy = "alice", status = finalStatus)

    // When a terminate is recorded afterwards
    val changedRows = workflowRunRepository.markTerminated(workflowId = "ended", ownedBy = "alice", terminatedAt = Instant.now())

    // Then nothing changes: the first final status and the end time the run reported stay
    assertEquals(expected = 0, actual = changedRows)
    assertEquals(expected = finalStatus, actual = column(workflowId = "ended", name = "STATUS"))
    assertEquals(expected = 1L, actual = rowsStillAtLastEvent(), message = "the end time the run itself reported stays")
  }

  @Test
  fun `another owner's record with the same workflow id is never changed`() {
    insertRun(workflowId = "stuck", ownedBy = "alice", status = "RUNNING")

    val changedRows = workflowRunRepository.markTerminated(workflowId = "stuck", ownedBy = "mallory", terminatedAt = Instant.now())

    assertEquals(expected = 0, actual = changedRows)
    assertEquals(expected = "RUNNING", actual = column(workflowId = "stuck", name = "STATUS"))
    assertEquals(expected = 1L, actual = rowsStillAtLastEvent())
  }
}
