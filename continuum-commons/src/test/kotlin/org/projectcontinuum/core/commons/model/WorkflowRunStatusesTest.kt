package org.projectcontinuum.core.commons.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The final and non-final run statuses: the SQL list used in the queries must name exactly the final statuses,
 * and a status is never both final and not final.
 */
class WorkflowRunStatusesTest {

  @Test
  fun `the SQL list names exactly the terminal statuses`() {
    // Given the SQL fragment, when it is split into its quoted literals
    val parsedStatuses = WorkflowRunStatuses.TERMINAL_SQL_LIST
      .split(",")
      .map { literal -> literal.trim().removeSurrounding(delimiter = "'") }
      .toSet()

    // Then it equals the terminal set, with no duplicate entry
    assertEquals(WorkflowRunStatuses.TERMINAL, parsedStatuses)
    assertEquals(WorkflowRunStatuses.TERMINAL.size, WorkflowRunStatuses.TERMINAL_SQL_LIST.split(",").size)
  }

  @Test
  fun `the terminal statuses are the four that end a run`() {
    assertEquals(setOf("FINISHED", "FAILED", "CANCELLED", "TERMINATED"), WorkflowRunStatuses.TERMINAL)
  }

  @Test
  fun `no status is both terminal and non-terminal`() {
    // When the two sets are intersected, then nothing is left
    val overlap = WorkflowRunStatuses.TERMINAL.intersect(other = WorkflowRunStatuses.NON_TERMINAL)
    assertTrue(overlap.isEmpty(), "overlap: $overlap")
  }
}
