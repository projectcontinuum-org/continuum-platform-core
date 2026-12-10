package org.projectcontinuum.core.bridge.repository

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.core.io.ClassPathResource
import org.springframework.data.jdbc.repository.query.Query
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ScriptUtils
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.sql.Timestamp
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Executes the repository's PostgreSQL upsert against a real server, so its guard is tested by behaviour: a run
 * record that is not final applies every event, and a record with a final status keeps it ("the first final status
 * wins"), accepting only an event with that same status.
 */
@Testcontainers(disabledWithoutDocker = true)
class WorkflowRunRepositoryPostgresTest {

  private lateinit var dataSource: DriverManagerDataSource
  private lateinit var jdbc: NamedParameterJdbcTemplate

  private val firstTime: Instant = Instant.parse("2026-01-01T00:00:00Z")

  @BeforeEach
  fun setUp() {
    dataSource = DriverManagerDataSource(postgreSql.jdbcUrl, postgreSql.username, postgreSql.password)
    jdbc = NamedParameterJdbcTemplate(dataSource)
    // The table as the api-server creates it (it owns workflow_runs); there is no run id column
    jdbc.jdbcTemplate.execute("DROP TABLE IF EXISTS workflow_runs")
    jdbc.jdbcTemplate.execute(
      """
        CREATE TABLE workflow_runs (
          workflow_id VARCHAR(255) PRIMARY KEY,
          workflow_type VARCHAR(255) NOT NULL,
          owned_by VARCHAR(255) NOT NULL,
          workflow_uri TEXT NOT NULL,
          schedule_id UUID,
          progress_percentage INTEGER NOT NULL,
          status VARCHAR(32) NOT NULL,
          data JSONB NOT NULL,
          created_at TIMESTAMPTZ NOT NULL,
          updated_at TIMESTAMPTZ NOT NULL
        )
      """.trimIndent(),
    )
  }

  @ParameterizedTest
  @ValueSource(strings = ["PENDING", "STARTED", "RUNNING"])
  fun `a run that is not final applies every event, including progress and data`(currentStatus: String) {
    // Given a record in a non-final status
    upsert(status = currentStatus, progress = 10, data = "first", updatedAt = firstTime)

    // When a newer running event arrives
    val written = upsert(status = "RUNNING", progress = 20, data = "latest", updatedAt = firstTime.plusSeconds(1))

    // Then status, progress, data and time are all updated
    assertEquals(expected = 1, actual = written)
    assertRow(status = "RUNNING", progress = 20, snapshot = "latest", updatedAt = firstTime.plusSeconds(1))
  }

  @ParameterizedTest
  @ValueSource(strings = ["RUNNING", "STARTED"])
  fun `a terminated run ignores a late non-final event`(lateStatus: String) {
    // Given a record the api-server or the run itself marked terminated
    upsert(status = "RUNNING", progress = 50, data = "before", updatedAt = firstTime)
    upsert(status = "TERMINATED", progress = 50, data = "terminated", updatedAt = firstTime.plusSeconds(1))

    // When an event the run published before the terminate arrives late
    val written = upsert(status = lateStatus, progress = 90, data = "late", updatedAt = firstTime.plusSeconds(2))

    // Then nothing changes: status, progress, data and time stay
    assertEquals(expected = 0, actual = written)
    assertRow(status = "TERMINATED", progress = 50, snapshot = "terminated", updatedAt = firstTime.plusSeconds(1))
  }

  @Test
  fun `a terminated run applies a further terminated event, so its data and snapshot are refreshed`() {
    // Given a record the api-server marked terminated with an older snapshot
    upsert(status = "TERMINATED", progress = 50, data = "first terminal", updatedAt = firstTime)

    // When the run's own terminated event arrives
    val written = upsert(status = "TERMINATED", progress = 55, data = "final terminal", updatedAt = firstTime.plusSeconds(1))

    // Then the event is stored
    assertEquals(expected = 1, actual = written)
    assertRow(status = "TERMINATED", progress = 55, snapshot = "final terminal", updatedAt = firstTime.plusSeconds(1))
  }

  @ParameterizedTest
  @ValueSource(strings = ["FINISHED", "FAILED", "CANCELLED"])
  fun `a final run ignores non-final events and a different final status`(finalStatus: String) {
    // Given a record that reached a final status
    upsert(status = finalStatus, progress = 100, data = "final", updatedAt = firstTime)

    // When late non-final events and a different final status arrive
    val ignoredStatuses = listOf("PENDING", "STARTED", "RUNNING") +
      listOf("FINISHED", "FAILED", "CANCELLED", "TERMINATED").filter { status -> status != finalStatus }
    ignoredStatuses.forEachIndexed { index, lateStatus ->
      val written = upsert(status = lateStatus, progress = 5, data = "late", updatedAt = firstTime.plusSeconds(index + 1L))
      // Then each of them is ignored
      assertEquals(expected = 0, actual = written, message = "$lateStatus over $finalStatus")
    }
    assertRow(status = finalStatus, progress = 100, snapshot = "final", updatedAt = firstTime)

    // And an event with the same final status is still applied
    val sameStatusWritten = upsert(status = finalStatus, progress = 100, data = "refreshed", updatedAt = firstTime.plusSeconds(60))
    assertEquals(expected = 1, actual = sameStatusWritten)
    assertRow(status = finalStatus, progress = 100, snapshot = "refreshed", updatedAt = firstTime.plusSeconds(60))
  }

  @Test
  fun `the upsert writes no run id column`() {
    // The table above has no run id column, so a reference to one would fail every upsert. Check the SQL as well.
    assertFalse(actual = upsertSql.contains(other = "run_id"), message = upsertSql)
  }

  @Test
  fun `the bridge schema script does not add a run id column`() {
    // Given the api-server's table, when the bridge's own schema script runs as at start-up
    dataSource.connection.use { connection ->
      ScriptUtils.executeSqlScript(connection, ClassPathResource("schema.sql"))
    }

    // Then workflow_runs still has no run id column
    val runIdColumns = jdbc.queryForObject(
      "SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'workflow_runs' AND column_name = 'run_id'",
      emptyMap<String, Any>(),
      Int::class.java,
    )
    assertEquals(expected = 0, actual = runIdColumns)
  }

  /** Runs the production upsert for the one workflow these tests use. Returns the number of rows written. */
  private fun upsert(
    status: String,
    progress: Int,
    data: String,
    updatedAt: Instant,
  ): Int = jdbc.update(
    upsertSql,
    mapOf(
      "workflowId" to "workflow-1",
      "workflowType" to "IContinuumWorkflow",
      "ownedBy" to "alice",
      "workflowUri" to "/workflow.cwf",
      "scheduleId" to null,
      "progressPercentage" to progress,
      "status" to status,
      "data" to """{"snapshot":"$data"}""",
      "updatedAt" to Timestamp.from(updatedAt),
    ),
  )

  /** Asserts the stored row of the test workflow. */
  private fun assertRow(status: String, progress: Int, snapshot: String, updatedAt: Instant) {
    val row = jdbc.queryForMap(
      """
        SELECT progress_percentage, status, data ->> 'snapshot' AS snapshot, updated_at = :expectedUpdatedAt AS same_time
        FROM workflow_runs
        WHERE workflow_id = :workflowId
      """.trimIndent(),
      mapOf("workflowId" to "workflow-1", "expectedUpdatedAt" to Timestamp.from(updatedAt)),
    )
    assertEquals(expected = status, actual = row["status"])
    assertEquals(expected = progress, actual = row["progress_percentage"])
    assertEquals(expected = snapshot, actual = row["snapshot"])
    assertEquals(expected = true, actual = row["same_time"], message = "updated_at")
  }

  /** The SQL of the production upsert, read from its annotation so the test runs exactly what the bridge runs. */
  private val upsertSql: String = WorkflowRunRepository::class.java.getMethod(
    "upsert",
    String::class.java,
    String::class.java,
    String::class.java,
    String::class.java,
    String::class.java,
    Int::class.javaPrimitiveType,
    String::class.java,
    String::class.java,
    Instant::class.java,
  ).getAnnotation(Query::class.java).value

  companion object {
    @Container
    @JvmField
    val postgreSql = PostgreSQLContainer<Nothing>("postgres:16-alpine")
  }
}
