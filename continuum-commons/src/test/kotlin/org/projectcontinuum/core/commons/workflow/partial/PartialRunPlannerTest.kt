package org.projectcontinuum.core.commons.workflow.partial

import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.workflow.fixtures.LoopWorkflowBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Backtracking rules of [PartialRunPlanner], as a pure function: no Temporal involved. */
@Suppress("LargeClass")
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

  private fun plan(model: ContinuumWorkflowModel, cached: Set<String>, target: String): PartialRunPlan = plan(model = model, outputs = cached.associateWith { nodeId -> mapOf("out" to output(nodeId = nodeId)) }, target = target)

  private fun plan(
    model: ContinuumWorkflowModel,
    outputs: Map<String, Map<String, PortData>>,
    target: String,
  ): PartialRunPlan = planner.plan(workflow = model, cachedOutputs = outputs, targetNodeId = target)

  private fun output(nodeId: String): PortData = PortData(
    status = PortDataStatus.SUCCESS,
    contentType = "application/parquet",
    tableSpec = emptyList(),
    data = "{remote}source/$nodeId/folder/output.out.parquet",
  )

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
    // Given the loop is an ancestor of the target Z and only its member m1 has a cached output
    val plan = plan(model = loopWorkflow(), cached = setOf("A", "m1"), target = "Z")

    // Then A is reused, the loop and all its members execute, and the loop's cached entry is dropped
    assertEquals(expected = listOf("A"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("L", "m1", "m2", "Z"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("m1"), actual = plan.droppedLoopSeedIds)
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
      actual = plan(model = model, cached = setOf("A"), target = "Z"),
    )
  }

  @Test
  fun `an unknown target is a programming error for the planner`() {
    assertFailsWith<IllegalArgumentException>(block = {
      plan(model = branchingWorkflow(), cached = emptySet(), target = "nope")
    })
  }

  @Test
  fun `a cached ancestor missing the port a running node reads is re-run`() {
    // Given A→B→C with A cached normally and B cached with only an unrelated port
    val outputs = mapOf(
      "A" to mapOf("out" to output(nodeId = "A")),
      "B" to mapOf("other" to output(nodeId = "B")),
    )

    // When the target is C
    val plan = plan(model = branchingWorkflow(), outputs = outputs, target = "C")

    // Then B runs again (C needs its 'out' port) but A is still reused (B reads 'out' from it, which exists)
    assertEquals(expected = listOf("A"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("B", "C"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("B"), actual = plan.droppedStaleOutputIds)
  }

  @Test
  fun `a re-run cascades upwards through several cached levels`() {
    // Given A→B→C with A and B both cached with only an unrelated port (the request validator rejects this cache,
    // so this is only reachable by calling the planner directly)
    val outputs = mapOf(
      "A" to mapOf("other" to output(nodeId = "A")),
      "B" to mapOf("other" to output(nodeId = "B")),
    )

    val plan = plan(model = branchingWorkflow(), outputs = outputs, target = "C")

    // Then C needs B's 'out', so B runs; B then needs A's 'out', so A runs as well
    assertEquals(expected = listOf("A", "B", "C"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("A", "B"), actual = plan.droppedStaleOutputIds)
  }

  @Test
  fun `a cached ancestor whose needed port is FAILED is re-run`() {
    val failed = output(nodeId = "A").copy(status = PortDataStatus.FAILED)
    val plan = plan(model = branchingWorkflow(), outputs = mapOf("A" to mapOf("out" to failed)), target = "B")

    assertEquals(expected = emptyList(), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("A", "B"), actual = plan.executeNodeIds)
  }

  @Test
  fun `an uncached ancestor above a reused one still runs`() {
    // Given only B cached (A has no cache), target C: A runs because it is an uncached ancestor and B is reused as
    // given. The request validator rejects this cache (B's provider A is not cached), so this shape is only reachable
    // by calling the planner directly
    val plan = plan(model = branchingWorkflow(), cached = setOf("B"), target = "C")

    assertEquals(expected = listOf("B"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("A", "C"), actual = plan.executeNodeIds)
  }

  @Test
  fun `a cached member of a required loop makes a cached provider without its port re-run`() {
    // Given A → L { m1 → m2 } → Z with A cached under an unrelated port only and the loop member m1 cached
    val outputs = mapOf(
      "A" to mapOf("other" to output(nodeId = "A")),
      "m1" to mapOf("out" to output(nodeId = "m1")),
    )

    // When the target is Z, so the loop is required and re-runs fully, reading A's 'out' port again
    val plan = plan(model = loopWorkflow(), outputs = outputs, target = "Z")

    // Then A cannot be reused (it lacks 'out'), runs again and its stale entry is dropped; the member's is too.
    // The request validator rejects this cache, so it is only reachable by calling the planner directly
    assertEquals(expected = listOf("A", "L", "m1", "m2", "Z"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("A"), actual = plan.droppedStaleOutputIds)
    assertEquals(expected = listOf("m1"), actual = plan.droppedLoopSeedIds)
  }

  /** A → L1 { a1 } → L2 { b1 } → Z: two serial loops, edges attached to the members. */
  private fun serialLoopsWorkflow(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").loop(id = "L1").step(id = "a1", parent = "L1").loop(id = "L2").step(id = "b1", parent = "L2")
    .step(id = "Z")
    .edge(from = "A", to = "a1").edge(from = "a1", to = "b1").edge(from = "b1", to = "Z")
    .build()

  /** A → L { m1, N { n1 } } → Z: a loop with a nested loop; m1 feeds n1. */
  private fun nestedLoopWorkflow(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").loop(id = "L").step(id = "m1", parent = "L").loop(id = "N", parent = "L")
    .step(id = "n1", parent = "N").step(id = "Z")
    .edge(from = "A", to = "m1").edge(from = "m1", to = "n1").edge(from = "n1", to = "Z")
    .build()

  @Test
  fun `a required loop whose node and members are all cached is reused whole`() {
    // Given A → L { m1 → m2 } → Z with A, the loop node and both members cached
    val plan = plan(model = loopWorkflow(), cached = setOf("A", "L", "m1", "m2"), target = "Z")

    // Then only the target runs; the loop is reused with its members and nothing is dropped
    assertEquals(expected = listOf("A", "L", "m1", "m2"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("Z"), actual = plan.executeNodeIds)
    assertEquals(expected = emptyList(), actual = plan.droppedLoopSeedIds)
    assertEquals(expected = emptyList(), actual = plan.droppedStaleOutputIds)
  }

  @Test
  fun `a required loop with only its members cached is reused because the loop node entry is optional`() {
    // Given A and both members cached but no entry for the loop node itself (a loop without variables has none)
    val plan = plan(model = loopWorkflow(), cached = setOf("A", "m1", "m2"), target = "Z")

    // Then the loop is reused with its members and only Z runs
    assertEquals(expected = listOf("A", "L", "m1", "m2"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("Z"), actual = plan.executeNodeIds)
    assertEquals(expected = emptyList(), actual = plan.droppedLoopSeedIds)
  }

  @Test
  fun `a required loop missing the result of a member runs fully`() {
    // Given the member m2 has no cached result, with and without a loop node entry
    val withoutLoopEntry = plan(model = loopWorkflow(), cached = setOf("A", "m1"), target = "Z")
    val withLoopEntry = plan(model = loopWorkflow(), cached = setOf("A", "L", "m1"), target = "Z")

    // Then in both the loop runs fully and the cached entries inside it are dropped
    assertEquals(expected = listOf("L", "m1", "m2", "Z"), actual = withoutLoopEntry.executeNodeIds)
    assertEquals(expected = listOf("m1"), actual = withoutLoopEntry.droppedLoopSeedIds)
    assertEquals(expected = listOf("L", "m1", "m2", "Z"), actual = withLoopEntry.executeNodeIds)
    assertEquals(expected = listOf("L", "m1"), actual = withLoopEntry.droppedLoopSeedIds)
  }

  @Test
  fun `a loop with no node inside it runs`() {
    // Given A → L {} → Z with A cached
    val model = LoopWorkflowBuilder().source(id = "A").loop(id = "L").step(id = "Z").edge(from = "L", to = "Z").build()
    val plan = plan(model = model, cached = setOf("A"), target = "Z")

    // Then the empty loop is not "fully cached": it runs
    assertEquals(expected = listOf("L", "Z"), actual = plan.executeNodeIds)
  }

  @Test
  fun `a failed loop node result does not make the loop reusable`() {
    // Given every entry cached, but the loop node's only port is FAILED
    val outputs = mapOf(
      "A" to mapOf("out" to output(nodeId = "A")),
      "L" to mapOf("out" to output(nodeId = "L").copy(status = PortDataStatus.FAILED)),
      "m1" to mapOf("out" to output(nodeId = "m1")),
      "m2" to mapOf("out" to output(nodeId = "m2")),
    )

    // Then the loop runs fully
    val plan = plan(model = loopWorkflow(), outputs = outputs, target = "Z")
    assertEquals(expected = listOf("L", "m1", "m2", "Z"), actual = plan.executeNodeIds)
  }

  @Test
  fun `an uncached provider forces a fully cached loop to run`() {
    // Given the loop fully cached but its provider A not cached
    val plan = plan(model = loopWorkflow(), cached = setOf("L", "m1", "m2"), target = "Z")

    // Then A runs and the loop runs with it; its cached members are dropped
    assertEquals(expected = listOf("A", "L", "m1", "m2", "Z"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("L", "m1", "m2"), actual = plan.droppedLoopSeedIds)
  }

  @Test
  fun `a cached provider without the port the loop reads forces the loop to run and the provider to re-run`() {
    // Given the loop fully cached and A cached under an unrelated port only
    val outputs = mapOf(
      "A" to mapOf("other" to output(nodeId = "A")),
      "L" to mapOf("out" to output(nodeId = "L")),
      "m1" to mapOf("out" to output(nodeId = "m1")),
      "m2" to mapOf("out" to output(nodeId = "m2")),
    )

    // When the target is Z
    val plan = plan(model = loopWorkflow(), outputs = outputs, target = "Z")

    // Then A re-runs, the loop runs fully and the stale loop entries are dropped
    assertEquals(expected = listOf("A", "L", "m1", "m2", "Z"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("A"), actual = plan.droppedStaleOutputIds)
    assertEquals(expected = listOf("L", "m1", "m2"), actual = plan.droppedLoopSeedIds)
  }

  @Test
  fun `a node after a reused loop that needs a port a member lacks makes the whole loop run`() {
    // Given the loop fully cached, but m2 only has an unrelated port while Z reads its 'out'
    val outputs = mapOf(
      "A" to mapOf("out" to output(nodeId = "A")),
      "L" to mapOf("out" to output(nodeId = "L")),
      "m1" to mapOf("out" to output(nodeId = "m1")),
      "m2" to mapOf("other" to output(nodeId = "m2")),
    )

    // When the target is Z
    val plan = plan(model = loopWorkflow(), outputs = outputs, target = "Z")

    // Then the loop cannot be reused: it runs fully (m2 as a stale re-run, the others as loop seeds)
    assertEquals(expected = listOf("L", "m1", "m2", "Z"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("m2"), actual = plan.droppedStaleOutputIds)
    assertEquals(expected = listOf("L", "m1"), actual = plan.droppedLoopSeedIds)
    assertEquals(expected = listOf("A"), actual = plan.cachedRequiredNodeIds)
  }

  @Test
  fun `serial loops are decided one by one`() {
    // Given the first loop fully cached and the second one without the result of its member
    val plan = plan(model = serialLoopsWorkflow(), cached = setOf("A", "L1", "a1", "L2"), target = "Z")

    // Then the first loop is reused and the second runs
    assertEquals(expected = listOf("A", "L1", "a1"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("L2", "b1", "Z"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("L2"), actual = plan.droppedLoopSeedIds)
  }

  @Test
  fun `a running loop forces a fully cached loop after it to run`() {
    // Given the first loop missing the result of its member and the second fully cached
    val plan = plan(model = serialLoopsWorkflow(), cached = setOf("A", "L1", "L2", "b1"), target = "Z")

    // Then the second loop reads a loop that runs, so it runs too and its cached entries are dropped
    assertEquals(expected = listOf("A"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("L1", "a1", "L2", "b1", "Z"), actual = plan.executeNodeIds)
    assertEquals(expected = listOf("L1", "L2", "b1"), actual = plan.droppedLoopSeedIds)
  }

  @Test
  fun `a nested loop is reused only when every work node of the outer loop including the nested one is cached`() {
    // Given the whole nested structure cached
    val all = setOf("A", "m1", "n1")
    val reused = plan(model = nestedLoopWorkflow(), cached = all, target = "Z")
    // And, in another request, the inner member n1 without a result
    val partial = plan(model = nestedLoopWorkflow(), cached = all - "n1", target = "Z")

    // Then the first reuses everything and the second runs the whole outer loop
    assertEquals(expected = listOf("A", "L", "m1", "N", "n1"), actual = reused.cachedRequiredNodeIds)
    // And a failed entry for the inner loop node alone makes the outer loop run
    val innerFailed = plan(
      model = nestedLoopWorkflow(),
      outputs = all.associateWith { nodeId -> mapOf("out" to output(nodeId = nodeId)) } +
        ("N" to mapOf("out" to output(nodeId = "N").copy(status = PortDataStatus.FAILED))),
      target = "Z",
    )
    assertEquals(expected = listOf("L", "m1", "N", "n1", "Z"), actual = innerFailed.executeNodeIds)
    assertEquals(expected = listOf("Z"), actual = reused.executeNodeIds)
    assertEquals(expected = listOf("L", "m1", "N", "n1", "Z"), actual = partial.executeNodeIds)
    assertEquals(expected = listOf("m1"), actual = partial.droppedLoopSeedIds)
  }

  @Test
  fun `a loop that holds the target always runs even when it is fully cached`() {
    // Given every node of the loop cached, and a target inside it
    val plan = plan(model = loopWorkflow(), cached = setOf("A", "L", "m1", "m2"), target = "m2")

    // Then the loop runs fully; only the provider A is reused
    assertEquals(expected = listOf("A"), actual = plan.cachedRequiredNodeIds)
    assertEquals(expected = listOf("L", "m1", "m2"), actual = plan.executeNodeIds)
  }
}
