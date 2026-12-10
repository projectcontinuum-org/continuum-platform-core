package org.projectcontinuum.core.commons.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindException
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

/**
 * The workflow format version: every workflow carries `version`, the layout it was written in. It is required, so a
 * workflow without it is not read at all (the api-server answers such a body with a 400), and it is written back
 * unchanged. Uses the Jackson 3 Kotlin mapper, the family the api-server reads HTTP bodies with.
 */
class ContinuumWorkflowModelVersionTest {

  private val objectMapper = jacksonObjectMapper()

  @Test
  fun `a workflow with a version is read with it and writes it back`() {
    // Given a workflow of the supported format version
    val json = """{"version": 1, "name": "flows/demo.cwf", "nodes": [], "edges": []}"""

    // When it is read and written again
    val workflow = objectMapper.readValue<ContinuumWorkflowModel>(content = json)
    val written = objectMapper.readTree(objectMapper.writeValueAsString(workflow))

    // Then the version is kept on both sides
    assertEquals(WORKFLOW_SUPPORTED_VERSION_MAX, workflow.version)
    assertEquals(1, written.get("version").asInt())
  }

  @Test
  fun `a workflow without a version is not read`() {
    // Given a workflow that does not say which format it has
    val json = """{"name": "flows/demo.cwf", "nodes": [], "edges": []}"""

    // When it is read, then the mapper refuses it instead of guessing a version
    val failure = assertThrows<DatabindException>(
      executable = { objectMapper.readValue<ContinuumWorkflowModel>(content = json) },
    )
    assertTrue(failure.message.orEmpty().contains(other = "version"), failure.message)
  }

  @Test
  fun `a null version is not read`() {
    // Given a workflow whose version is explicitly null
    val json = """{"version": null, "name": "flows/demo.cwf"}"""

    // When it is read, then the mapper refuses it
    assertThrows<DatabindException>(
      executable = { objectMapper.readValue<ContinuumWorkflowModel>(content = json) },
    )
  }

  @Test
  fun `the platform range is valid and both ends are supported`() {
    // Given the platform's range, then it is a real range of valid versions
    assertTrue(WORKFLOW_SUPPORTED_VERSION_MIN >= 1)
    assertTrue(WORKFLOW_SUPPORTED_VERSION_MIN <= WORKFLOW_SUPPORTED_VERSION_MAX)

    // And both ends are supported, the versions just outside them are not, and zero and negative never are
    assertTrue(WorkflowFormatVersion.isSupported(version = WORKFLOW_SUPPORTED_VERSION_MIN))
    assertTrue(WorkflowFormatVersion.isSupported(version = WORKFLOW_SUPPORTED_VERSION_MAX))
    assertFalse(WorkflowFormatVersion.isSupported(version = WORKFLOW_SUPPORTED_VERSION_MIN - 1))
    assertFalse(WorkflowFormatVersion.isSupported(version = WORKFLOW_SUPPORTED_VERSION_MAX + 1))
    assertFalse(WorkflowFormatVersion.isSupported(version = 0))
    assertFalse(WorkflowFormatVersion.isSupported(version = -1))
  }

  @Test
  fun `every version inside a range is supported and both sides outside it are not`() {
    // Given a range wider than one version (the platform's own range may be a single version)
    val min = 2
    val max = 4

    // Then both ends and the versions strictly between them are supported
    (min..max).forEach { version ->
      assertTrue(WorkflowFormatVersion.isSupported(version = version, min = min, max = max), "version $version")
    }
    // And the versions below the minimum and above the maximum are not
    assertFalse(WorkflowFormatVersion.isSupported(version = min - 1, min = min, max = max))
    assertFalse(WorkflowFormatVersion.isSupported(version = max + 1, min = min, max = max))
  }

  @Test
  fun `a version below one is never supported even when a range would allow it`() {
    // Given a (misconfigured) range that starts below 1, then zero and negative versions are still refused
    assertFalse(WorkflowFormatVersion.isSupported(version = 0, min = -5, max = 5))
    assertFalse(WorkflowFormatVersion.isSupported(version = -1, min = -5, max = 5))
    assertTrue(WorkflowFormatVersion.isSupported(version = 1, min = -5, max = 5))
  }
}
