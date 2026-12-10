package org.projectcontinuum.core.api.server.repository

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.core.io.ClassPathResource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ScriptUtils
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.assertEquals

/**
 * The api-server's `schema.sql` against a real PostgreSQL server. It runs at every start, so it must upgrade every
 * table shape it can meet: a database from earlier 0.0.23 builds loses the run id column and its index (outputs are
 * now read by workflow id), running it again changes nothing, and a 0.0.22-shaped table without the column is fine.
 */
@Testcontainers(disabledWithoutDocker = true)
class WorkflowRunSchemaMigrationPostgresTest {

  private lateinit var dataSource: DriverManagerDataSource
  private lateinit var jdbc: JdbcTemplate

  @BeforeEach
  fun resetDatabase() {
    dataSource = DriverManagerDataSource(postgreSql.jdbcUrl, postgreSql.username, postgreSql.password)
    jdbc = JdbcTemplate(dataSource)
    jdbc.execute("DROP TABLE IF EXISTS workflow_runs CASCADE")
    jdbc.execute("DROP TABLE IF EXISTS workflow_schedules CASCADE")
  }

  /** Runs the api-server's `schema.sql` as the service does at start-up. */
  private fun runApiServerSchema() {
    dataSource.connection.use { connection ->
      ScriptUtils.executeSqlScript(connection, ClassPathResource("schema.sql"))
    }
  }

  /** Creates `workflow_runs` as 0.0.22 left it: no schedule id, no run id. */
  private fun createReleasedTable() {
    jdbc.execute(
      """
        CREATE TABLE workflow_runs (
            workflow_id     VARCHAR(255) PRIMARY KEY,
            workflow_type   VARCHAR(255) NOT NULL,
            owned_by        VARCHAR(255) NOT NULL,
            workflow_uri    VARCHAR(2048) NOT NULL,
            progress_percentage INT       NOT NULL DEFAULT 0,
            status          VARCHAR(50)  NOT NULL DEFAULT 'PENDING',
            data            JSONB        NOT NULL DEFAULT '{}',
            created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
            updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
        )
      """.trimIndent(),
    )
  }

  private fun runIdColumnCount(): Int = jdbc.queryForObject(
    "SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'workflow_runs' AND column_name = 'run_id'",
    Int::class.java,
  )!!

  private fun runIdIndexCount(): Int = jdbc.queryForObject(
    "SELECT COUNT(*) FROM pg_indexes WHERE tablename = 'workflow_runs' AND indexname = 'ix_workflow_runs_run_id'",
    Int::class.java,
  )!!

  @Test
  fun `a table from earlier builds loses the run id column and its index, and keeps its rows`() {
    // Given a table with the run id column, its index and one stored run
    createReleasedTable()
    jdbc.execute("ALTER TABLE workflow_runs ADD COLUMN run_id VARCHAR(64)")
    jdbc.execute("CREATE INDEX ix_workflow_runs_run_id ON workflow_runs (run_id) WHERE run_id IS NOT NULL")
    jdbc.update(
      "INSERT INTO workflow_runs (workflow_id, workflow_type, owned_by, workflow_uri, run_id, status) " +
        "VALUES ('wf-1', 'IContinuumWorkflow', 'alice', 'demo.cwf', 'run-1', 'FINISHED')",
    )
    assertEquals(expected = 1, actual = runIdColumnCount())
    assertEquals(expected = 1, actual = runIdIndexCount())

    // When the schema script runs at start-up
    runApiServerSchema()

    // Then the column and the index are gone, and the run is still there
    assertEquals(expected = 0, actual = runIdColumnCount())
    assertEquals(expected = 0, actual = runIdIndexCount())
    val status = jdbc.queryForObject("SELECT status FROM workflow_runs WHERE workflow_id = 'wf-1'", String::class.java)
    assertEquals(expected = "FINISHED", actual = status)
  }

  @Test
  fun `running the script a second time succeeds and changes nothing`() {
    // Given a database the script has already upgraded
    createReleasedTable()
    jdbc.execute("ALTER TABLE workflow_runs ADD COLUMN run_id VARCHAR(64)")
    runApiServerSchema()
    val columnsAfterFirstRun = jdbc.queryForList(
      "SELECT column_name FROM information_schema.columns WHERE table_name = 'workflow_runs' ORDER BY column_name",
      String::class.java,
    )

    // When it runs again, as it does at every start
    runApiServerSchema()

    // Then it succeeds and the table is unchanged
    val columnsAfterSecondRun = jdbc.queryForList(
      "SELECT column_name FROM information_schema.columns WHERE table_name = 'workflow_runs' ORDER BY column_name",
      String::class.java,
    )
    assertEquals(expected = columnsAfterFirstRun, actual = columnsAfterSecondRun)
    assertEquals(expected = 0, actual = runIdColumnCount())
  }

  @Test
  fun `a released table without a run id column is upgraded without error`() {
    // Given the table as 0.0.22 left it, when the script runs, then it succeeds and adds no run id column
    createReleasedTable()

    runApiServerSchema()

    assertEquals(expected = 0, actual = runIdColumnCount())
    assertEquals(expected = 0, actual = runIdIndexCount())
  }

  @Test
  fun `a fresh database gets the table without a run id column`() {
    // Given no table at all, when the script runs, then workflow_runs is created without the column
    runApiServerSchema()

    assertEquals(expected = 0, actual = runIdColumnCount())
  }

  companion object {
    @Container
    @JvmField
    val postgreSql = PostgreSQLContainer<Nothing>("postgres:16-alpine")
  }
}
