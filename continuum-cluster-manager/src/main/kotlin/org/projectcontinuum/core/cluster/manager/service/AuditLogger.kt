package org.projectcontinuum.core.cluster.manager.service

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.projectcontinuum.core.cluster.manager.entity.WorkbenchInstanceEntity
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Logs structured audit events for workbench lifecycle operations.
 *
 * Every create, delete, suspend, resume, update, get-status and list operation emits
 * an `AUDIT |` log line with the operation, user, workbench identity, outcome and
 * optional detail map. Extracted from [WorkbenchService] so the service class stays
 * focused on orchestration while audit logging is a single-responsibility collaborator.
 *
 * The log line format is:
 * `AUDIT | operation=X | userId=Y | instanceId=Z | instanceName=W | status=S | details={...}`
 */
@Component
class AuditLogger {
  private val logger = LoggerFactory.getLogger(AuditLogger::class.java)
  private val objectMapper = jacksonObjectMapper()

  /**
   * The lifecycle operations that emit audit events.
   */
  enum class Operation {
    CREATE,
    DELETE,
    SUSPEND,
    RESUME,
    UPDATE,
    GET_STATUS,
    LIST,
  }

  /**
   * Logs an audit event. The [operation], [userId] and [status] are always present;
   * [instanceId], [instanceName] and [details] are optional context.
   */
  @Suppress("LongParameterList")
  fun log(
    operation: Operation,
    userId: String,
    status: String,
    instanceId: UUID? = null,
    instanceName: String? = null,
    details: Map<String, Any?> = emptyMap(),
  ) {
    val detailsJson = if (details.isNotEmpty()) objectMapper.writeValueAsString(details) else "{}"
    logger.info(
      "AUDIT | operation={} | userId={} | instanceId={} | instanceName={} | status={} | details={}",
      operation.name,
      userId,
      instanceId?.toString() ?: "N/A",
      instanceName ?: "N/A",
      status,
      detailsJson,
    )
  }

  /**
   * Convenience: logs a FAILED audit event for a not-found workbench.
   */
  fun logNotFound(
    operation: Operation,
    userId: String,
    instanceName: String,
  ) {
    log(
      operation = operation,
      userId = userId,
      instanceName = instanceName,
      status = "FAILED",
      details = mapOf("reason" to "Workbench not found"),
    )
  }

  /**
   * Convenience: logs a FAILED audit event with a reason derived from an exception.
   */
  @Suppress("LongParameterList")
  fun logFailure(
    operation: Operation,
    userId: String,
    reason: String,
    instanceId: UUID? = null,
    instanceName: String? = null,
    extraDetails: Map<String, Any?> = emptyMap(),
  ) {
    log(
      operation = operation,
      userId = userId,
      instanceId = instanceId,
      instanceName = instanceName,
      status = "FAILED",
      details = mapOf("reason" to reason) + extraDetails,
    )
  }

  /**
   * Convenience: logs a SUCCESS audit event with optional details.
   */
  fun logSuccess(
    operation: Operation,
    userId: String,
    instanceId: UUID? = null,
    instanceName: String? = null,
    details: Map<String, Any?> = emptyMap(),
  ) {
    log(
      operation = operation,
      userId = userId,
      instanceId = instanceId,
      instanceName = instanceName,
      status = "SUCCESS",
      details = details,
    )
  }

  /**
   * Convenience: logs an INITIATED audit event (the raw log line before any work begins).
   */
  fun logInitiated(operation: Operation, userId: String, instanceName: String) {
    logger.info(
      "AUDIT | operation={} | userId={} | instanceName={} | status=INITIATED",
      operation.name,
      userId,
      instanceName,
    )
  }
}
