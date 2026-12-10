package org.projectcontinuum.core.bridge.handler

import org.projectcontinuum.core.bridge.repository.WorkflowRunRepository
import org.projectcontinuum.core.commons.model.WorkflowUpdateEvent
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.Message
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.util.function.Consumer

/**
 * This handler listens to WorkflowUpdateEvent messages and syncs the workflow execution snapshot to the database.
 * It extracts the workflow ID from the Kafka message headers and updates the corresponding workflow run record in the database.
 * The workflow snapshot and node output map are stored as a JSON string in the data field of the workflow run record.
 */
@Component
class WorkflowExecutionSnapshotToDbSyncHandler(
  private val workflowRunRepository: WorkflowRunRepository,
  private val objectMapper: ObjectMapper,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(WorkflowExecutionSnapshotToDbSyncHandler::class.java)
  }

  /**
   * Builds the consumer bean Spring Cloud Stream binds to the workflow snapshot topic. The bean name (the [Bean]
   * annotation value) is what Spring Cloud Stream's function definition references; the method name is kept different
   * from the class name to avoid confusion.
   */
  @Bean("continuum-core-event-WorkflowExecutionSnapshotToDbSync-input")
  // A consumer boundary catch-all: any failure in one message must not stop the consumer. Catching the broad
  // Exception base is intentional here — this is the last line of defence before the Kafka consumer loop.
  @Suppress("TooGenericExceptionCaught")
  fun handleSnapshotToDb(): Consumer<Message<WorkflowUpdateEvent>> = Consumer { message ->
    try {
      handle(message)
    } catch (e: Exception) {
      // A consumer boundary catch-all: any failure in one message must not stop the consumer.
      logger.error("Error occurred in WorkflowExecutionSnapshot consumer.", e)
    }
  }

  fun handle(message: Message<WorkflowUpdateEvent>) {
    logger.debug(
      "Syncing to DB: {}",
      message.payload,
    )
    val workflowId = message.headers[KafkaHeaders.RECEIVED_KEY] as String
    workflowRunRepository.upsert(
      workflowId = workflowId,
      workflowType = message.payload.data.workflowType,
      ownedBy = message.payload.data.ownedBy,
      workflowUri = message.payload.data.workflowUri,
      scheduleId = message.payload.data.scheduleId,
      progressPercentage = message.payload.data.progressPercentage,
      status = message.payload.data.status,
      data = objectMapper.writeValueAsString(
        mapOf(
          "workflowSnapshot" to message.payload.data.workflow,
          "nodeToOutputMap" to message.payload.data.nodeToOutputsMap,
        ),
      ),
      updatedAt = Instant.now(),
    )
  }
}
