package org.projectcontinuum.core.api.server.service

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.mockito.kotlin.mock
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MIN
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The format version check: every version from the minimum to the maximum (both included) passes, any other value is
 * an error naming the accepted range, and the shared run validator reports it, so start, dry run and schedule creation
 * refuse it alike. The platform's own range may be a single version, so the range itself is also passed in to test
 * versions strictly between its ends.
 */
class WorkflowFormatVersionRuleTest {

  @Test
  fun `both ends of the platform range have no issue`() {
    // Given the oldest and the newest supported version, when they are checked, then there is nothing to report
    assertNull(actual = WorkflowFormatVersionRule.issue(version = WORKFLOW_SUPPORTED_VERSION_MIN))
    assertNull(actual = WorkflowFormatVersionRule.issue(version = WORKFLOW_SUPPORTED_VERSION_MAX))
  }

  @Test
  fun `every version inside a wider range has no issue`() {
    // Given a range of 2 to 5
    val versions = 2..5

    // When each version, ends and the ones strictly between them, is checked, then none is an issue
    versions.forEach { version ->
      assertNull(actual = WorkflowFormatVersionRule.issue(version = version, min = 2, max = 5), message = "version $version")
    }
  }

  @ParameterizedTest
  @ValueSource(ints = [1, 6, 99, 0, -1])
  fun `a version outside a wider range is an issue naming the sent version and the range`(version: Int) {
    // Given a range of 2 to 5 and a version below the minimum, above the maximum, zero or negative
    val issue = WorkflowFormatVersionRule.issue(version = version, min = 2, max = 5)

    // Then the issue says which version was sent and which range the server accepts, and points at no node
    val message = issue?.message.orEmpty()
    assertTrue(
      actual = message.contains(other = "format version $version is not supported"),
      message = message,
    )
    assertTrue(actual = message.contains(other = "accepts versions 2 to 5"), message = message)
    assertNull(actual = issue?.node)
  }

  @Test
  fun `the platform range names the single supported version when minimum and maximum are equal`() {
    // Given a version just above the platform's maximum, when it is checked
    val issue = WorkflowFormatVersionRule.issue(version = WORKFLOW_SUPPORTED_VERSION_MAX + 1)

    // Then it is refused and the message names the accepted range of the platform
    val message = issue?.message.orEmpty()
    val expectedRange = if (WORKFLOW_SUPPORTED_VERSION_MIN == WORKFLOW_SUPPORTED_VERSION_MAX) {
      "version $WORKFLOW_SUPPORTED_VERSION_MAX"
    } else {
      "versions $WORKFLOW_SUPPORTED_VERSION_MIN to $WORKFLOW_SUPPORTED_VERSION_MAX"
    }
    assertTrue(actual = message.contains(other = "accepts $expectedRange"), message = message)
  }

  @Test
  fun `the platform range refuses both sides outside it`() {
    // Given versions just below the minimum and just above the maximum, plus zero and a negative one
    val outside = listOf(WORKFLOW_SUPPORTED_VERSION_MIN - 1, WORKFLOW_SUPPORTED_VERSION_MAX + 1, 0, -1)

    // When they are checked, then every one is an issue
    outside.forEach { version ->
      assertTrue(actual = WorkflowFormatVersionRule.issue(version = version) != null, message = "version $version")
    }
  }

  @Test
  fun `the run validator reports an unsupported version first, before other workflow errors`() {
    // Given a workflow just above the supported range whose name is also invalid
    val validator = WorkflowRunValidator(nodeExplorerService = mock<NodeExplorerService>())
    val workflow = ContinuumWorkflowModel(version = WORKFLOW_SUPPORTED_VERSION_MAX + 1, name = "has space.cwf")

    // When it is validated
    val result = validator.validate(workflow = workflow)

    // Then both are errors, the version first
    assertEquals(expected = 2, actual = result.errors.size, message = result.errors.toString())
    assertTrue(
      actual = result.errors[0].message.contains(other = "format version ${WORKFLOW_SUPPORTED_VERSION_MAX + 1} is not supported"),
      message = result.errors.toString(),
    )
    assertTrue(
      actual = result.errors[1].message.contains(other = "not a valid URI path"),
      message = result.errors.toString(),
    )
  }

  @Test
  fun `the run validator accepts a supported, empty workflow`() {
    // Given an empty workflow of the supported version, when it is validated, then it is valid
    val validator = WorkflowRunValidator(nodeExplorerService = mock<NodeExplorerService>())
    val emptyWorkflow = ContinuumWorkflowModel(version = WORKFLOW_SUPPORTED_VERSION_MAX, name = "flows/empty.cwf")
    val result = validator.validate(workflow = emptyWorkflow)

    assertTrue(actual = result.valid, message = result.errors.toString())
  }
}
