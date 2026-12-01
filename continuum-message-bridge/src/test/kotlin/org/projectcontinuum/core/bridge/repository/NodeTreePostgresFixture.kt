package org.projectcontinuum.core.bridge.repository

import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.core.io.ClassPathResource
import org.springframework.data.jdbc.repository.config.AbstractJdbcConfiguration
import org.springframework.data.jdbc.repository.config.EnableJdbcRepositories
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.init.ScriptUtils
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.projectcontinuum.core.bridge.service.NodeTreeSyncService
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.Timestamp
import java.time.Instant
import java.util.function.Supplier
import javax.sql.DataSource

/**
 * A real Spring Data JDBC context (the production repository interface and sync service, with their transaction
 * handling) over a PostgreSQL container, so tests exercise the actual SQL strings, parameter binding and constraints.
 * Each context belongs to one test class and talks to the container it is given.
 */
class NodeTreePostgresFixture(private val postgreSql: PostgreSQLContainer<*>) : AutoCloseable {

  private val context = AnnotationConfigApplicationContext().apply {
    registerBean(
      DataSource::class.java,
      Supplier<DataSource> {
        DriverManagerDataSource(postgreSql.jdbcUrl, postgreSql.username, postgreSql.password)
      }
    )
    register(NodeTreeTestConfiguration::class.java)
    refresh()
  }

  val repository: NodeTreeEntryRepository = context.getBean(NodeTreeEntryRepository::class.java)
  val syncService: NodeTreeSyncService = context.getBean(NodeTreeSyncService::class.java)
  val jdbc: NamedParameterJdbcOperations = context.getBean(NamedParameterJdbcOperations::class.java)
  private val dataSource: DataSource = context.getBean(DataSource::class.java)

  /** Drops the registry table and creates it again by running the bridge's own `schema.sql`. */
  fun resetWithBridgeSchema() {
    jdbc.jdbcOperations.execute("DROP TABLE IF EXISTS node_tree_entries CASCADE")
    runBridgeSchema()
  }

  /** Runs the bridge's `schema.sql` as the service does at start-up. */
  fun runBridgeSchema() {
    dataSource.connection.use { connection ->
      ScriptUtils.executeSqlScript(connection, ClassPathResource("schema.sql"))
    }
  }

  /** The expiry of every row of [nodeId], in insertion order; null entries are rows with no expiry. */
  fun expiresAtOf(nodeId: String): List<Instant?> = jdbc.queryForList(
    "SELECT expires_at FROM node_tree_entries WHERE type = 'CONTINUUM_NODE' AND node_id = :nodeId ORDER BY id",
    mapOf("nodeId" to nodeId),
    Timestamp::class.java
  ).map { it?.toInstant() }

  /** Closes the Spring context (and its connections) at the end of the test class. */
  override fun close() {
    context.close()
  }

  // Deliberately not annotated with @Configuration: it is registered by hand above, and a full Spring Boot test in the
  // same package tree would otherwise pick it up through component scanning.
  @EnableTransactionManagement
  @EnableJdbcRepositories(basePackageClasses = [NodeTreeEntryRepository::class])
  /** The Spring beans the fixture needs: JDBC access, a transaction manager and the sync service under test. */
  class NodeTreeTestConfiguration : AbstractJdbcConfiguration() {

    /** Named-parameter JDBC access used by the tests for set-up and read-back queries. */
    @Bean
    fun namedParameterJdbcOperations(dataSource: DataSource): NamedParameterJdbcOperations =
      NamedParameterJdbcTemplate(dataSource)

    /** The transaction manager that makes the service's `@Transactional` sync run in one transaction. */
    @Bean
    fun transactionManager(dataSource: DataSource): PlatformTransactionManager = JdbcTransactionManager(dataSource)

    /** The real sync service over the real repository. */
    @Bean
    fun nodeTreeSyncService(repository: NodeTreeEntryRepository): NodeTreeSyncService =
      NodeTreeSyncService(repository = repository)
  }
}
