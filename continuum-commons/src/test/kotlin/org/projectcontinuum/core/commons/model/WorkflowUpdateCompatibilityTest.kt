package org.projectcontinuum.core.commons.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.readValue

/**
 * A run event from an older orchestration service still carries the Temporal run id, a field this model no longer
 * has. During a rolling upgrade such an event must still be read, with every other field intact.
 */
class WorkflowUpdateCompatibilityTest {

  /** An event as an older orchestration service published it: with the removed `runId` field. */
  private val eventWithRunId = """
    {
      "jobId": "wf-1",
      "data": {
        "executionUUID": "wf-1",
        "progressPercentage": 40,
        "status": "RUNNING",
        "nodeToOutputsMap": {"n1": {"data": {"status": "SUCCESS", "contentType": "application/parquet", "tableSpec": [], "data": "{remote}wf-1/n1/output.data.parquet"}}},
        "createdAtTimestampUtc": 1000,
        "updatesAtTimestampUtc": 2000,
        "workflow": {"version": 1, "name": "flows/demo.cwf", "active": true, "nodes": [], "edges": []},
        "ownedBy": "alice",
        "workflowType": "IContinuumWorkflow",
        "workflowUri": "flows/demo.cwf",
        "scheduleId": null,
        "runId": "0b7c6f0a-2a55-4f43-9a36-0c8f4d2b1e77",
        "historyEventCount": 12,
        "historyEventLimit": 51200
      }
    }
  """.trimIndent()

  /** Checks that every field other than the removed one kept its value. */
  private fun assertFieldsKept(event: WorkflowUpdateEvent) {
    assertEquals("wf-1", event.jobId)
    assertEquals("wf-1", event.data.executionUUID)
    assertEquals(40, event.data.progressPercentage)
    assertEquals("RUNNING", event.data.status)
    assertEquals(setOf("n1"), event.data.nodeToOutputsMap.keys)
    assertEquals(1000L, event.data.createdAtTimestampUtc)
    assertEquals(2000L, event.data.updatesAtTimestampUtc)
    assertEquals("flows/demo.cwf", event.data.workflow.name)
    assertEquals("alice", event.data.ownedBy)
    assertEquals("IContinuumWorkflow", event.data.workflowType)
    assertEquals("flows/demo.cwf", event.data.workflowUri)
    assertEquals(null, event.data.scheduleId)
    assertEquals(12L, event.data.historyEventCount)
    assertEquals(51_200L, event.data.historyEventLimit)
  }

  @Test
  fun `an event that still carries the run id is read with a default Kotlin mapper`() {
    // Given a Jackson 3 mapper with the Kotlin module and default features
    val mapper = JsonMapper.builder().addModule(KotlinModule.Builder().build()).build()

    // When the old event is read
    val event = mapper.readValue<WorkflowUpdateEvent>(content = eventWithRunId)

    // Then it parses and the other fields keep their values
    assertFieldsKept(event = event)
  }

  @Test
  fun `the model itself tolerates the removed field, even on a strict mapper`() {
    // Given a mapper that fails on unknown properties, so only the model's own annotation can accept the old field
    val strictMapper = JsonMapper.builder()
      .addModule(KotlinModule.Builder().build())
      .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
      .build()

    // When the old event is read, then it still parses with every other field intact
    assertFieldsKept(event = strictMapper.readValue<WorkflowUpdateEvent>(content = eventWithRunId))
  }
}
