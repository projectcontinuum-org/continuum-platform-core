package org.projectcontinuum.core.api.server.service

import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.workflow.partial.PartialRunRequestValidator
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Tests that the checker reports exactly what the shared partial-run rules report, and nothing of its own. */
class PartialRunRequestCheckerTest {

  private fun node(id: String) = ContinuumWorkflowModel.Node(
    id = id,
    type = "default",
    position = ContinuumWorkflowModel.Position(x = 0.0, y = 0.0),
    width = 1,
    height = 1,
    selected = false,
    data = ContinuumWorkflowModel.NodeData(description = "", title = id, nodeModel = "org.test.Step")
  )

  private fun edge(source: String, target: String) = ContinuumWorkflowModel.Edge(
    id = "$source-$target", source = source, target = target, sourceHandle = "out", targetHandle = "in"
  )

  /** A -> B -> C */
  private val chain = ContinuumWorkflowModel(
    version = WORKFLOW_SUPPORTED_VERSION_MAX,
    name = "wf.cwf",
    nodes = listOf(node(id = "A"), node(id = "B"), node(id = "C")),
    edges = listOf(edge(source = "A", target = "B"), edge(source = "B", target = "C"))
  )

  private val checker = PartialRunRequestChecker()

  /** Successful cached outputs for the given nodes on the connected `out` port. */
  private fun cachedOutputs(vararg nodeIds: String): Map<String, Map<String, PortData>> =
    nodeIds.associateWith { nodeId ->
      mapOf(
        "out" to PortData(
          status = PortDataStatus.SUCCESS,
          contentType = "application/parquet",
          tableSpec = emptyList(),
          data = "{remote}source/$nodeId/folder/output.out.parquet"
        )
      )
    }

  @Test
  fun `a valid request has no issues`() {
    // Given the complete ancestor chain cached and C as target, then nothing is wrong
    val cached = cachedOutputs("A", "B")
    val issues = checker.check(workflow = chain, nodeToOutputsMap = cached, targetNodeId = "C")

    assertTrue(actual = issues.isEmpty())
  }

  @Test
  fun `every violation becomes an issue carrying the shared validator's message`() {
    // Given a cached target and an unknown cached id
    val cached = cachedOutputs("C", "Z")
    val issues = checker.check(workflow = chain, nodeToOutputsMap = cached, targetNodeId = "C")

    // Then the issues are the validator's own messages, one each, in the same order
    val expected = PartialRunRequestValidator()
      .validate(workflow = chain, nodeToOutputsMap = cached, targetNodeId = "C")
    assertTrue(actual = expected.size >= 2)
    assertEquals(expected = expected, actual = issues.map { issue -> issue.message })
  }

  @Test
  fun `an unknown target is reported`() {
    val issues = checker.check(workflow = chain, nodeToOutputsMap = emptyMap(), targetNodeId = "nope")

    assertEquals(
      expected = listOf("Target 'nope' is not a node of the workflow"),
      actual = issues.map { issue -> issue.message }
    )
  }
}
