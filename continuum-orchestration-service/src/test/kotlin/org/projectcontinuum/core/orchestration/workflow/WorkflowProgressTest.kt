package org.projectcontinuum.core.orchestration.workflow

import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.NodeStatus
import org.projectcontinuum.core.commons.workflow.fixtures.LoopWorkflowBuilder
import kotlin.test.assertEquals

/** [WorkflowProgress] counts every node that will never run in this run as done. */
class WorkflowProgressTest {

  private fun threeNodes() = LoopWorkflowBuilder()
    .source(id = "A").step(id = "B").step(id = "C")
    .edge(from = "A", to = "B").edge(from = "B", to = "C")
    .build()

  @Test
  fun `a not requested node counts as done`() {
    // Given three nodes, one of them not requested
    val model = threeNodes()
    model.nodes.first { it.id == "C" }.data.status = NodeStatus.NOT_REQUESTED

    // When progress is computed with no outputs at all
    val percentage = WorkflowProgress.percentage(nodes = model.nodes, nodeToOutputsMap = emptyMap(), nodeErrorsMap = emptyMap())

    // Then that one node is a third of the work
    assertEquals(expected = 33, actual = percentage)
  }

  @Test
  fun `a partial run where every other node is not requested ends at 100 percent`() {
    val model = threeNodes()
    model.nodes.forEach { node -> node.data.status = NodeStatus.NOT_REQUESTED }

    assertEquals(
      expected = 100,
      actual = WorkflowProgress.percentage(nodes = model.nodes, nodeToOutputsMap = emptyMap(), nodeErrorsMap = emptyMap()),
    )
  }

  @Test
  fun `a skipped node still counts as done`() {
    val model = threeNodes()
    model.nodes.first { it.id == "B" }.data.status = NodeStatus.SKIPPED

    assertEquals(
      expected = 33,
      actual = WorkflowProgress.percentage(nodes = model.nodes, nodeToOutputsMap = emptyMap(), nodeErrorsMap = emptyMap()),
    )
  }

  @Test
  fun `a node without status or output does not count`() {
    assertEquals(
      expected = 0,
      actual = WorkflowProgress.percentage(
        nodes = threeNodes().nodes,
        nodeToOutputsMap = emptyMap(),
        nodeErrorsMap = emptyMap(),
      ),
    )
  }
}
