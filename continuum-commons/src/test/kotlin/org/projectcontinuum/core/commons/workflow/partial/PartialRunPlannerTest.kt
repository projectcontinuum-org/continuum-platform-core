package org.projectcontinuum.core.commons.workflow.partial

import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.workflow.fixtures.LoopWorkflowBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Backtracking rules of [PartialRunPlanner], as a pure function: no Temporal involved. */
class PartialRunPlannerTest {

  private val planner = PartialRunPlanner()

  /** A→B→C and A→D. */
  private fun branchingWorkflow(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").step(id = "B").step(id = "C").step(id = "D")
    .edge(from = "A", to = "B").edge(from = "B", to = "C").edge(from = "A", to = "D")
    .build()

  /** A → loop L { m1 → m2 } → Z; the edges attach straight to the members, as the editor stores them. */
  private fun loopWorkflow(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").loop(id = "L").step(id = "m1", parent = "L").step(id = "m2", parent = "L").step(id = "Z")
    .edge(from = "A", to = "m1").edge(from = "m1", to = "m2").edge(from = "m2", to = "Z")
    .build()

  private fun plan(model: ContinuumWorkflowModel, cached: Set<String>, target: String): PartialRunPlan =
    planner.plan(workflow = model, cachedNodeIds = cached, targetNodeId = target)

  @Test
  fun `nothing cached runs the target and all its ancestors and leaves the other branch out`() {
    // Given A→B→C and A→D with no cache, When the target is C
    val plan = plan(model = branchingWorkflow(), cached = emptySet(), target = "C")

    // Then A, B, C execute in model order and D is not requested
    assertEquals(expected = listOf("A", "B", "C"), actual = plan.requiredNodeIds)
    assertEquals(expected = listOf("A", "B", "C"), actual = plan.executeNodeIds)
    assertEquals(expected = emptyList(), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("D"), actual = plan.notRequestedNodeIds)
  }

  @Test
  fun `cached ancestors are reused and only the rest executes`() {
    val plan = plan(model = branchingWorkflow(), cached = setOf("A", "B"), target = "C")

    assertEquals(expected = listOf("A", "B"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("C"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("D"), actual = plan.notRequestedNodeIds)
    assertEquals(expected = emptyList(), actual = plan.preservedOutputIds)
  }

  @Test
  fun `only the first ancestor cached makes the following ancestors execute`() {
    val plan = plan(model = branchingWorkflow(), cached = setOf("A"), target = "C")

    assertEquals(expected = listOf("A"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("B", "C"), actual = plan.executeNodeIds)
  }

  @Test
  fun `a diamond requires both branches of the join`() {
    val diamond = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "C").step(id = "D")
      .edge(from = "A", to = "B").edge(from = "A", to = "C").edge(from = "B", to = "D").edge(from = "C", to = "D")
      .build()

    val plan = plan(model = diamond, cached = emptySet(), target = "D")

    assertEquals(expected = listOf("A", "B", "C", "D"), actual = plan.requiredNodeIds)
  }

  @Test
  fun `a node downstream of the target is not requested`() {
    val chain = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "C")
      .edge(from = "A", to = "B").edge(from = "B", to = "C")
      .build()

    val plan = plan(model = chain, cached = emptySet(), target = "B")

    assertEquals(expected = listOf("A", "B"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("C"), actual = plan.notRequestedNodeIds)
  }

  @Test
  fun `an unrelated cached node is not requested but its output is preserved`() {
    // Given A→B→C and A→X→Y with X cached, target C
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "C").step(id = "X").step(id = "Y")
      .edge(from = "A", to = "B").edge(from = "B", to = "C").edge(from = "A", to = "X").edge(from = "X", to = "Y")
      .build()

    val plan = plan(model = model, cached = setOf("X"), target = "C")

    // Then X and Y are not requested, and X's output is carried through
    assertEquals(expected = listOf("X", "Y"), actual = plan.notRequestedNodeIds)
    assertEquals(expected = listOf("X"), actual = plan.preservedOutputIds)
    assertEquals(expected = listOf("A", "B", "C"), actual = plan.executeNodeIds)
  }

  @Test
  fun `a target inside a loop makes the whole loop required and everything after it not requested`() {
    val plan = plan(model = loopWorkflow(), cached = emptySet(), target = "m2")

    assertEquals(expected = listOf("A", "L", "m1", "m2"), actual = plan.requiredNodeIds)
    assertEquals(expected = listOf("A", "L", "m1", "m2"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("Z"), actual = plan.notRequestedNodeIds)
  }

  @Test
  fun `a required loop with cached outputs re-runs fully and its stale outputs are dropped`() {
    // Given the loop is an ancestor of the target Z and its members have cached outputs
    val plan = plan(model = loopWorkflow(), cached = setOf("A", "m1", "m2"), target = "Z")

    // Then A is reused, the loop and all its members execute, and the loop's cached entries are dropped
    assertEquals(expected = listOf("A"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("L", "m1", "m2", "Z"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("m1", "m2"), actual = plan.droppedLoopSeedIds)
    assertEquals(expected = emptyList(), actual = plan.preservedOutputIds)
  }

  @Test
  fun `an unrelated loop keeps the cached outputs of all its members`() {
    // Given A→B and A→loop L; L's members are cached, target B
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").loop(id = "L").step(id = "m1", parent = "L").step(id = "m2", parent = "L")
      .edge(from = "A", to = "B").edge(from = "A", to = "m1").edge(from = "m1", to = "m2")
      .build()

    val plan = plan(model = model, cached = setOf("m1", "m2"), target = "B")

    assertEquals(expected = listOf("L", "m1", "m2"), actual = plan.notRequestedNodeIds)
    assertEquals(expected = listOf("m1", "m2"), actual = plan.preservedOutputIds)
    assertEquals(expected = emptyList(), actual = plan.droppedLoopSeedIds)
  }

  @Test
  fun `a target inside a nested loop requires the outermost loop`() {
    // Given loop O holds loop I (holding x) and y; x→y, then y→Z
    val model = LoopWorkflowBuilder()
      .source(id = "A").loop(id = "O").loop(id = "I", parent = "O")
      .step(id = "x", parent = "I").step(id = "y", parent = "O").step(id = "Z")
      .edge(from = "A", to = "x").edge(from = "x", to = "y").edge(from = "y", to = "Z")
      .build()

    val plan = plan(model = model, cached = emptySet(), target = "x")

    assertEquals(expected = listOf("A", "O", "I", "x", "y"), actual = plan.requiredNodeIds)
    assertEquals(expected = listOf("Z"), actual = plan.notRequestedNodeIds)
  }

  @Test
  fun `every node lands in exactly one of execute, cached and not requested`() {
    val model = branchingWorkflow()
    val plan = plan(model = model, cached = setOf("A"), target = "B")

    val everyNode = plan.executeNodeIds + plan.cachedRequiredNodeIds + plan.notRequestedNodeIds
    assertEquals(expected = model.nodes.map { it.id }.sorted(), actual = everyNode.sorted())
  }

  @Test
  fun `the plan is the same for the same input`() {
    val model = loopWorkflow()
    assertEquals(
      expected = plan(model = model, cached = setOf("A"), target = "Z"),
      actual = plan(model = model, cached = setOf("A"), target = "Z")
    )
  }

  @Test
  fun `an unknown target is a programming error for the planner`() {
    assertFailsWith<IllegalArgumentException>(block = {
      plan(model = branchingWorkflow(), cached = emptySet(), target = "nope")
    })
  }
}
