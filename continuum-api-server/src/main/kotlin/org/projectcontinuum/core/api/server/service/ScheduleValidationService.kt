package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.api.server.entity.jpa.WorkflowScheduleEntity
import org.projectcontinuum.core.api.server.model.ScheduleValidationReport
import org.projectcontinuum.core.api.server.model.ScheduleValidationResult
import org.projectcontinuum.core.api.server.repository.jpa.WorkflowScheduleRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.Page
import org.springframework.data.domain.PageRequest
import org.springframework.data.domain.Sort
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * On-demand check of stored schedules against the current node registry.
 *
 * Node properties are validated when a schedule is created, but schedules stored before that existed (or whose
 * node schema has changed since) were never checked. When one fires, its invalid node fails on the worker
 * (non-retriable `$error` output). This finds them. It only reads: nothing is paused, changed or deleted, because
 * schedules belong to their owners. Pages through the table, so memory stays bounded however many schedules exist.
 */
@Service
class ScheduleValidationService(
  private val workflowScheduleRepository: WorkflowScheduleRepository,
  private val workflowPropertiesValidator: WorkflowPropertiesValidator,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(ScheduleValidationService::class.java)
    const val PAGE_SIZE = 200
  }

  fun validateAll(): ScheduleValidationReport {
    val invalid = mutableListOf<ScheduleValidationResult>()
    val unregisteredOnly = mutableListOf<ScheduleValidationResult>()
    val failedToCheck = mutableListOf<UUID>()
    var checked = 0

    var page = workflowScheduleRepository.findAll(PageRequest.of(0, PAGE_SIZE, Sort.by("scheduleId")))
    while (page.hasNext()) {
      checked += processPage(page = page, invalid = invalid, unregisteredOnly = unregisteredOnly, failedToCheck = failedToCheck)
      page = workflowScheduleRepository.findAll(page.nextPageable())
    }
    // Process the last page
    checked += processPage(page = page, invalid = invalid, unregisteredOnly = unregisteredOnly, failedToCheck = failedToCheck)

    logger.info(
      "Schedule validation: {} checked, {} invalid, {} with only unregistered nodes, {} not checked",
      checked,
      invalid.size,
      unregisteredOnly.size,
      failedToCheck.size,
    )
    return ScheduleValidationReport(checked, invalid, unregisteredOnly, failedToCheck)
  }

  /** Validates every schedule on [page], appending to [invalid], [unregisteredOnly] and [failedToCheck]. Returns the count checked. */
  private fun processPage(
    page: Page<WorkflowScheduleEntity>,
    invalid: MutableList<ScheduleValidationResult>,
    unregisteredOnly: MutableList<ScheduleValidationResult>,
    failedToCheck: MutableList<UUID>,
  ): Int {
    var checked = 0
    for (schedule in page.content) {
      checked++
      val outcome = validateSchedule(schedule = schedule, failedToCheck = failedToCheck)
      if (outcome != null) {
        if (outcome.unregisteredOnly) {
          unregisteredOnly += outcome.result
        } else {
          invalid += outcome.result
        }
      }
    }
    return checked
  }

  /** The result of validating one schedule: its problems, or null when it was skipped (no problems or a failure). */
  private data class ScheduleOutcome(val result: ScheduleValidationResult, val unregisteredOnly: Boolean)

  /** Validates a single schedule; returns null when it has no problems or could not be checked. */
  private fun validateSchedule(
    schedule: WorkflowScheduleEntity,
    failedToCheck: MutableList<UUID>,
  ): ScheduleOutcome? {
    val problems = try {
      workflowPropertiesValidator.findProblems(schedule.workflow)
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      // A single schedule's validation failure (e.g. a deserialization issue) must not stop the rest.
      logger.warn("Could not validate schedule {}: {}", schedule.scheduleId, e.message)
      failedToCheck += schedule.scheduleId
      return null
    }
    if (problems.isEmpty()) return null
    val result = ScheduleValidationResult(
      scheduleId = schedule.scheduleId,
      name = schedule.name,
      ownedBy = schedule.ownedBy,
      problems = problems.map { ScheduleValidationResult.Problem(it.nodeId, it.nodeModel, it.kind.name, it.detail) },
    )
    return ScheduleOutcome(
      result = result,
      unregisteredOnly = problems.all { it.kind == WorkflowPropertiesValidator.NodeProblem.Kind.UNREGISTERED_NODE },
    )
  }
}
