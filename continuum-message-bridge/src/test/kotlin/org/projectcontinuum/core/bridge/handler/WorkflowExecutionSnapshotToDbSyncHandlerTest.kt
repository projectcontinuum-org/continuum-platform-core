package org.projectcontinuum.core.bridge.handler

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.isNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.bridge.repository.WorkflowRunRepository
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.model.WorkflowUpdate
import org.projectcontinuum.core.commons.model.WorkflowUpdateEvent
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.support.MessageBuilder
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.readValue
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The bridge stores every run event in `workflow_runs`, keyed by the workflow id of the Kafka record. */
class WorkflowExecutionSnapshotToDbSyncHandlerTest {

  private lateinit var repository: WorkflowRunRepository
  private lateinit var handler: WorkflowExecutionSnapshotToDbSyncHandler

  @BeforeEach
  fun setUp() {
    repository = mock()
    whenever(
      repository.upsert(
        workflowId = any(),
        workflowType = any(),
        ownedBy = any(),
        workflowUri = any(),
        scheduleId = anyOrNull(),
        progressPercentage = any(),
        status = any(),
        data = any(),
        updatedAt = any(),
      ),
    ).thenReturn(1)
    handler = WorkflowExecutionSnapshotToDbSyncHandler(
      workflowRunRepository = repository,
      objectMapper = JsonMapper.builder().build(),
    )
  }

  /** Sends [event] to the handler as a Kafka record keyed by its workflow id. */
  private fun send(event: WorkflowUpdateEvent) {
    val message = MessageBuilder
      .withPayload(event)
      .setHeader(KafkaHeaders.RECEIVED_KEY, "wf-1")
      .build()
    handler.handle(message = message)
  }

  @Test
  fun `an event is upserted with every field`() {
    // Given a running event of workflow wf-1 with one stored output
    val update = WorkflowUpdate(
      executionUUID = "wf-1",
      progressPercentage = 40,
      status = "RUNNING",
      nodeToOutputsMap = mapOf("2" to mapOf("data" to "{remote}wf-1/2/output.data.parquet")),
      createdAtTimestampUtc = 1L,
      updatesAtTimestampUtc = 2L,
      workflow = ContinuumWorkflowModel(version = WORKFLOW_SUPPORTED_VERSION_MAX, name = "/w.cwf"),
      ownedBy = "alice",
      workflowType = "IContinuumWorkflow",
      workflowUri = "/w.cwf",
      scheduleId = null,
    )

    // When it is handled
    send(event = WorkflowUpdateEvent(jobId = "wf-1", data = update))

    // Then every field reaches the upsert, and the data holds the snapshot and the outputs
    val data = argumentCaptor<String>()
    verify(repository).upsert(
      workflowId = eq(value = "wf-1"),
      workflowType = eq(value = "IContinuumWorkflow"),
      ownedBy = eq(value = "alice"),
      workflowUri = eq(value = "/w.cwf"),
      scheduleId = isNull(),
      progressPercentage = eq(value = 40),
      status = eq(value = "RUNNING"),
      data = data.capture(),
      updatedAt = any<Instant>(),
    )
    assertTrue(actual = data.firstValue.contains("\"workflowSnapshot\""), message = data.firstValue)
    assertTrue(actual = data.firstValue.contains("{remote}wf-1/2/output.data.parquet"), message = data.firstValue)
  }

  @Test
  fun `an event from an older orchestration service that still carries the run id is upserted normally`() {
    // Given an event JSON with the removed run id field, read as the bridge's Kotlin mapper reads it
    val oldEventJson = """
      {"jobId": "wf-1", "data": {"executionUUID": "wf-1", "progressPercentage": 70, "status": "RUNNING",
       "nodeToOutputsMap": {}, "createdAtTimestampUtc": 1, "updatesAtTimestampUtc": 2,
       "workflow": {"version": 1, "name": "/w.cwf", "active": true, "nodes": [], "edges": []},
       "ownedBy": "alice", "workflowType": "IContinuumWorkflow", "workflowUri": "/w.cwf",
       "runId": "0b7c6f0a-2a55-4f43-9a36-0c8f4d2b1e77"}}
    """.trimIndent()
    val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()
    val event = mapper.readValue<WorkflowUpdateEvent>(content = oldEventJson)

    // When it is handled
    send(event = event)

    // Then the run row is upserted with its other fields
    verify(repository).upsert(
      workflowId = eq(value = "wf-1"),
      workflowType = eq(value = "IContinuumWorkflow"),
      ownedBy = eq(value = "alice"),
      workflowUri = eq(value = "/w.cwf"),
      scheduleId = isNull(),
      progressPercentage = eq(value = 70),
      status = eq(value = "RUNNING"),
      data = any(),
      updatedAt = any<Instant>(),
    )
  }

  @Test
  fun `the upsert keeps the first final status`() {
    // Given the production upsert SQL with its whitespace folded
    val normalizedUpsertSql = WorkflowRunRepository::class.java.getMethod(
      "upsert", String::class.java, String::class.java, String::class.java, String::class.java, String::class.java,
      Int::class.javaPrimitiveType, String::class.java, String::class.java, Instant::class.java,
    ).getAnnotation(org.springframework.data.jdbc.repository.query.Query::class.java).value
      .replace(Regex("\\s+"), " ")

    // Then a final row accepts only an event with its own status; the behaviour is tested on PostgreSQL
    val guard = "WHERE workflow_runs.status NOT IN ('FINISHED', 'FAILED', 'CANCELLED', 'TERMINATED') " +
      "OR EXCLUDED.status = workflow_runs.status;"
    assertTrue(normalizedUpsertSql.contains(guard), normalizedUpsertSql)
    assertEquals(expected = false, actual = normalizedUpsertSql.contains("run_id"))
  }
}
