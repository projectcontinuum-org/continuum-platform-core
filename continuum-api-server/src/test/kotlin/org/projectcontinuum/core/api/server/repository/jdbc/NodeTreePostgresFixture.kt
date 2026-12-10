package org.projectcontinuum.core.api.server.repository.jdbc

import org.projectcontinuum.core.api.server.config.JdbcConfig
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.core.io.ClassPathResource
import org.springframework.data.jdbc.core.convert.JdbcCustomConversions
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ScriptUtils
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Timestamp
import java.time.Instant
import java.util.function.Supplier
import javax.sql.DataSource

/**
 * The production [NodeTreeEntryRepository] (real SQL strings and parameter binding) over a PostgreSQL container,
 * with helpers to build registry trees. The table is created the way the message bridge creates it; the api-server's
 * own `schema.sql` is run on top, as at start-up.
 */
class NodeTreePostgresFixture(private val postgreSql: PostgreSQLContainer<*>) : AutoCloseable {

  private val context = AnnotationConfigApplicationContext().apply {
    registerBean(
      DataSource::class.java,
      Supplier<DataSource> {
        DriverManagerDataSource(postgreSql.jdbcUrl, postgreSql.username, postgreSql.password)
      },
    )
    register(NodeTreeTestConfiguration::class.java)
    refresh()
  }

  val repository: NodeTreeEntryRepository = context.getBean(NodeTreeEntryRepository::class.java)
  val jdbc: NamedParameterJdbcOperations = context.getBean(NamedParameterJdbcOperations::class.java)
  private val dataSource: DataSource = context.getBean(DataSource::class.java)

  /** Replaces the registry table with an empty one, then applies the api-server's `schema.sql`. */
  fun resetTable(ddl: String = BRIDGE_TABLE_DDL) {
    jdbc.jdbcOperations.execute("DROP TABLE IF EXISTS node_tree_entries CASCADE")
    jdbc.jdbcOperations.execute(ddl)
    runApiServerSchema()
  }

  /** Runs the api-server's `schema.sql` as the service does at start-up. */
  fun runApiServerSchema() {
    dataSource.connection.use { connection ->
      ScriptUtils.executeSqlScript(connection, ClassPathResource("schema.sql"))
    }
  }

  /** Inserts a category under [parentId] (null = root level) and returns its id. */
  fun insertCategory(name: String, parentId: Long? = null): Long = jdbc.queryForObject(
    """
      INSERT INTO node_tree_entries (parent_id, type, name) VALUES (:parentId, 'CATEGORY', :name) RETURNING id
    """.trimIndent(),
    mapOf("parentId" to parentId, "name" to name),
    Long::class.javaObjectType,
  )!!

  /**
   * Inserts a node under [parentId] with the given [expiresAt] (null = a node that reported no expiry) and returns
   * its id. The node's display [name] defaults to its id.
   */
  fun insertNode(
    nodeId: String,
    parentId: Long?,
    expiresAt: Instant?,
    name: String = nodeId,
  ): Long = jdbc.queryForObject(
    """
      INSERT INTO node_tree_entries (
        parent_id, type, name, node_id, task_queue, worker_id, feature_id, node_manifest, documentation_markdown,
        extensions, registered_at, last_seen_at, expires_at
      )
      VALUES (
        :parentId, 'CONTINUUM_NODE', :name, :nodeId, 'queue-1', 'worker-1', 'org.example.feature',
        CAST(:manifest AS JSON), 'Documentation of $name', '{}', now(), now(), :expiresAt
      )
      RETURNING id
    """.trimIndent(),
    mapOf(
      "parentId" to parentId,
      "name" to name,
      "nodeId" to nodeId,
      "manifest" to """{"title":"$name","description":"A node"}""",
      "expiresAt" to expiresAt?.let { Timestamp.from(it) },
    ),
    Long::class.javaObjectType,
  )!!

  /** Changes the expiry of one row, as a later announcement (or the passing of time) would. */
  fun setExpiry(entryId: Long, expiresAt: Instant?) {
    jdbc.update(
      "UPDATE node_tree_entries SET expires_at = :expiresAt WHERE id = :id",
      mapOf("id" to entryId, "expiresAt" to expiresAt?.let { Timestamp.from(it) }),
    )
  }

  /** Closes the Spring context (and its connections) at the end of the test class. */
  override fun close() {
    context.close()
  }

  // Deliberately not annotated with @Configuration: it is registered by hand above, and a full Spring Boot test in the
  // same package would otherwise pick it up through component scanning.
  @EnableJdbcRepositories(basePackageClasses = [NodeTreeEntryRepository::class])
  class NodeTreeTestConfiguration : AbstractJdbcConfiguration() {

    /** The production conversions (JSON columns are read as text), so entities are mapped as in the service. */
    override fun jdbcCustomConversions(): JdbcCustomConversions = JdbcConfig().jdbcCustomConversions()

    /** Named-parameter JDBC access used by the tests for set-up and read-back queries. */
    @Bean
    fun namedParameterJdbcOperations(dataSource: DataSource): NamedParameterJdbcOperations = NamedParameterJdbcTemplate(dataSource)

    /** A transaction manager, which Spring Data JDBC repositories require. */
    @Bean
    fun transactionManager(dataSource: DataSource): PlatformTransactionManager = JdbcTransactionManager(dataSource)
  }

  companion object {
    /** The registry table as the message bridge creates it. */
    const val BRIDGE_TABLE_DDL = """
      CREATE TABLE node_tree_entries (
          id                      BIGSERIAL PRIMARY KEY,
          parent_id               BIGINT NULL REFERENCES node_tree_entries(id) ON DELETE RESTRICT,
          type                    VARCHAR(20) NOT NULL CHECK (type IN ('CATEGORY', 'CONTINUUM_NODE')),
          name                    VARCHAR(500) NOT NULL,
          node_id                 VARCHAR(500) NULL,
          task_queue              VARCHAR(255) NULL,
          worker_id               VARCHAR(255) NULL,
          feature_id              VARCHAR(500) NULL,
          node_manifest           JSON NULL,
          documentation_markdown  TEXT NULL,
          extensions              JSONB NULL DEFAULT '{}',
          registered_at           TIMESTAMPTZ NULL,
          last_seen_at            TIMESTAMPTZ NULL,
          expires_at              TIMESTAMPTZ NULL,
          CONSTRAINT chk_node_tree_shape CHECK (
              (type = 'CATEGORY' AND node_id IS NULL AND node_manifest IS NULL)
              OR
              (type = 'CONTINUUM_NODE' AND node_id IS NOT NULL AND node_manifest IS NOT NULL)
          )
      )
    """

    /** The registry table as an earlier bridge version created it: no expiry column. */
    const val PREVIOUS_BRIDGE_TABLE_DDL = """
      CREATE TABLE node_tree_entries (
          id                      BIGSERIAL PRIMARY KEY,
          parent_id               BIGINT NULL REFERENCES node_tree_entries(id) ON DELETE RESTRICT,
          type                    VARCHAR(20) NOT NULL CHECK (type IN ('CATEGORY', 'CONTINUUM_NODE')),
          name                    VARCHAR(500) NOT NULL,
          node_id                 VARCHAR(500) NULL,
          task_queue              VARCHAR(255) NULL,
          worker_id               VARCHAR(255) NULL,
          feature_id              VARCHAR(500) NULL,
          node_manifest           JSON NULL,
          documentation_markdown  TEXT NULL,
          extensions              JSONB NULL DEFAULT '{}',
          registered_at           TIMESTAMPTZ NULL,
          last_seen_at            TIMESTAMPTZ NULL,
          CONSTRAINT chk_node_tree_shape CHECK (
              (type = 'CATEGORY' AND node_id IS NULL AND node_manifest IS NULL)
              OR
              (type = 'CONTINUUM_NODE' AND node_id IS NOT NULL AND node_manifest IS NOT NULL)
          )
      )
    """
  }
}
