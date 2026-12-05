package org.projectcontinuum.core.commons.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import tools.jackson.databind.DatabindException
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

/**
 * The workflow `version` is read strictly: only a JSON integer token is a version. Jackson's own `Int` reader would turn
 * `1.9`, `1.0`, `1e0` and `"1"` into 1, so a client that sent a decimal or a string would run version 1 without being
 * told its request was wrong. These tests read through the Jackson 3 Kotlin mapper, the family the api-server reads HTTP
 * bodies with, and check that every value that is not an integer is refused with a message that names `version` and
 * repeats nothing of the input, that integers are read as they are, and that the strictness stops at this one property.
 */
class WorkflowVersionStrictReadingTest {

  private val objectMapper = jacksonObjectMapper()

  /** A complete, otherwise valid workflow whose `version` member holds [versionToken] exactly as written. */
  private fun workflowJson(versionToken: String) =
    """{"version": $versionToken, "name": "flows/demo.cwf", "nodes": [], "edges": []}"""

  private fun read(json: String): ContinuumWorkflowModel = objectMapper.readValue<ContinuumWorkflowModel>(content = json)

  // --- Integers are read as they are ---

  @ParameterizedTest(name = "version {0} is read as that integer")
  @ValueSource(strings = ["1", "2", "0", "-1", "2147483647", "-2147483648"])
  fun `a JSON integer is read as the version whatever its value`(versionToken: String) {
    // Given a workflow whose version is an integer token (whether the platform supports it is a separate rule)
    val json = workflowJson(versionToken = versionToken)

    // When it is read
    val workflow = read(json = json)

    // Then the version is exactly that integer
    assertEquals(versionToken.toInt(), workflow.version)
  }

  // --- Everything that is not an integer is refused ---

  @ParameterizedTest(name = "version {0} is refused")
  @ValueSource(
    strings = [
      // Numbers with a decimal point or an exponent, even when they have no fractional part
      "1.9", "1.0", "0.0", "1e0", "1E0", "10e-1", "1.5e1",
      // Strings, even ones that hold a number
      "\"1\"", "\"\"", "\"one\"",
      // Booleans, null, arrays and objects
      "true", "false", "null", "[]", "[1]", "{}", "{\"value\": 1}",
      // Integers that do not fit in a 32-bit Int
      "2147483648", "-2147483649", "99999999999999999999"
    ]
  )
  fun `a version that is not a JSON integer is refused with the version message`(versionToken: String) {
    // Given a workflow whose version is not an integer token
    val json = workflowJson(versionToken = versionToken)

    // When it is read, then it is refused as a version that is not an integer, not read as some other number
    val failure = assertThrows<DatabindException>(executable = { read(json = json) })
    assertInstanceOf(WorkflowVersionNotIntegerException::class.java, failure)

    // And its message is the fixed one: it names the version and says it must be an integer
    assertEquals(WorkflowVersionNotIntegerException.MESSAGE, failure.originalMessage)
    assertTrue(failure.originalMessage.contains(other = "\"version\""), failure.originalMessage)
    assertTrue(failure.originalMessage.contains(other = "JSON integer"), failure.originalMessage)
  }

  @Test
  fun `the refusal repeats nothing of the value that was sent`() {
    // Given a version that is a recognisable string, as a client might send by mistake
    val json = workflowJson(versionToken = "\"leaked-secret-9f3a\"")

    // When it is read
    val failure = assertThrows<DatabindException>(executable = { read(json = json) })

    // Then neither the message Jackson builds (with its location and path) nor the fixed text contains the value
    assertFalse(failure.message.orEmpty().contains(other = "leaked-secret-9f3a"), failure.message)
    assertFalse(failure.originalMessage.contains(other = "leaked-secret-9f3a"), failure.originalMessage)
  }

  @Test
  fun `a version after the other members is checked like one before them`() {
    // Given a workflow that lists its version last, after the nodes and edges
    val decimal = """{"name": "flows/demo.cwf", "nodes": [], "edges": [], "version": 1.9}"""
    val integer = """{"name": "flows/demo.cwf", "nodes": [], "edges": [], "version": 1}"""

    // When it is read, then the decimal is refused and the integer is accepted, wherever the member sits
    assertThrows<WorkflowVersionNotIntegerException>(executable = { read(json = decimal) })
    assertEquals(1, read(json = integer).version)
  }

  @Test
  fun `a workflow read from a JSON tree is checked like one read from text`() {
    // Given a client body that was first read as a tree: its version member is a decimal node
    val tree = objectMapper.readTree(workflowJson(versionToken = "1.0"))

    // When the tree is turned into a workflow, then it is refused the same way
    assertThrows<WorkflowVersionNotIntegerException>(
      executable = { objectMapper.treeToValue(tree, ContinuumWorkflowModel::class.java) }
    )
  }

  // --- A missing version is a different problem and stays one ---

  @Test
  fun `a missing version is refused as a missing property and not as a wrong kind of value`() {
    // Given a workflow without a version member
    val json = """{"name": "flows/demo.cwf", "nodes": [], "edges": []}"""

    // When it is read, then it is refused as a missing required property that names the version
    val failure = assertThrows<DatabindException>(executable = { read(json = json) })
    assertTrue(failure.message.orEmpty().contains(other = "version"), failure.message)

    // And it is not the wrong-kind refusal, so an API can tell "absent" from "not an integer"
    assertFalse(failure is WorkflowVersionNotIntegerException, failure.javaClass.name)
  }

  // --- The strictness stops at the version ---

  @Test
  fun `other whole-number fields are read as before so only the version is strict`() {
    // Given a node whose size an editor wrote with decimals, in a workflow with an integer version
    val json = """
      {"version": 1, "name": "flows/demo.cwf", "edges": [], "nodes": [
        {"id": "n1", "type": "BaseNode", "position": {"x": 0.0, "y": 0.0},
         "data": {"description": "d", "title": "t", "nodeModel": "m"},
         "width": 250.0, "height": 120.7, "selected": false}
      ]}
    """.trimIndent()

    // When it is read
    val node = read(json = json).nodes.single()

    // Then the node's width and height are read as they always were: the strict reader is not applied to them
    assertEquals(250, node.width)
    assertEquals(120, node.height)
  }

  // --- What the platform writes always passes the strict reader ---

  @Test
  fun `the platform writes the version as a JSON integer so its own output reads back`() {
    // Given a workflow read from a body with an integer version
    val workflow = read(json = workflowJson(versionToken = "1"))

    // When it is written, as it is for the Temporal payload and the stored snapshots
    val written = objectMapper.writeValueAsString(workflow)
    val versionNode = objectMapper.readTree(written).get("version")

    // Then the version is an integer token (not 1.0 and not "1")
    assertNotNull(versionNode)
    assertTrue(versionNode.isIntegralNumber, written)

    // And the written form is read back by the strict reader unchanged
    assertEquals(workflow.version, read(json = written).version)
  }
}
