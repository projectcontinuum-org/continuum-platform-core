package org.projectcontinuum.core.commons.model

/**
 * The run statuses of `workflow_runs.status`, split into final and not final. This is the one place that says which
 * statuses end a run.
 *
 * Both writers of that column follow the rule "the first final status wins": once a run's record says `FINISHED`,
 * `FAILED`, `CANCELLED` or `TERMINATED`, nothing reopens it or replaces it with another final status. The message
 * bridge applies the rule to every run event it upserts, and the api-server applies it when it records a terminate
 * itself. A late or out-of-order event (for example a progress event that was still in flight when the run was
 * terminated) can therefore never make a finished run look like it is still running.
 */
object WorkflowRunStatuses {

  /** Statuses that end a run. A record in one of them keeps it. */
  val TERMINAL: Set<String> = setOf("FINISHED", "FAILED", "CANCELLED", "TERMINATED")

  /** Statuses of a run that has not ended yet: accepted (`PENDING`), picked up (`STARTED`) or running. */
  val NON_TERMINAL: Set<String> = setOf("PENDING", "STARTED", "RUNNING")

  /**
   * [TERMINAL] as a SQL list of string literals, for `status IN (...)` / `NOT IN (...)` in native and JPQL queries.
   * It is a compile-time constant, so `@Query` annotations can interpolate it and every query uses the same set.
   */
  const val TERMINAL_SQL_LIST = "'FINISHED', 'FAILED', 'CANCELLED', 'TERMINATED'"
}
