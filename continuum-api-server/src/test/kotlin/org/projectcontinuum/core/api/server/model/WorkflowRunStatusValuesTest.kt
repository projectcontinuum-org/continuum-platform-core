package org.projectcontinuum.core.api.server.model

import io.swagger.v3.oas.annotations.media.Schema
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.projectcontinuum.core.commons.model.WorkflowRunStatuses
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The status values the API documents must be exactly the statuses the platform knows: the final ones the status
 * guards keep, plus the ones of a run that has not ended. The annotation repeats them as literals, so this test is
 * what keeps the two in step.
 */
class WorkflowRunStatusValuesTest {

  @ParameterizedTest
  @ValueSource(classes = [WorkflowRunResponse::class, WorkflowRunSummary::class])
  fun `the documented status values are the terminal and non-terminal statuses together`(responseClass: Class<*>) {
    // Given the allowableValues of the status field's schema annotation
    val statusField = responseClass.getDeclaredField("status")
    val schema = statusField.getAnnotation(Schema::class.java)
    val documentedValues = schema.allowableValues.toSet()

    // Then they equal the union of the shared status sets, with no duplicate
    val knownStatuses = WorkflowRunStatuses.TERMINAL + WorkflowRunStatuses.NON_TERMINAL
    assertEquals(expected = knownStatuses, actual = documentedValues)
    assertEquals(expected = schema.allowableValues.size, actual = documentedValues.size)
    assertTrue(actual = WorkflowRunStatuses.TERMINAL.intersect(other = WorkflowRunStatuses.NON_TERMINAL).isEmpty())
  }
}
