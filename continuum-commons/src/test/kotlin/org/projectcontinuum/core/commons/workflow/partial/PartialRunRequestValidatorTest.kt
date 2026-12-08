package org.projectcontinuum.core.commons.workflow.partial

import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.workflow.fixtures.LoopWorkflowBuilder
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Request rules of [PartialRunRequestValidator]; pure, no Temporal involved. */
class PartialRunRequestValidatorTest {

  private val validator = PartialRunRequestValidator()

  /** A→B→C→D. */
  private fun chain(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").step(id = "B").step(id = "C").step(id = "D")
    .edge(from = "A", to = "B").edge(from = "B", to = "C").edge(from = "C", to = "D")
    .build()

  /** A → loop L { m1 → m2 } → Z. */
  private fun loopWorkflow(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").loop(id = "L").step(id = "m1", parent = "L").step(id = "m2", parent = "L").step(id = "Z")
    .edge(from = "A", to = "m1").edge(from = "m1", to = "m2").edge(from = "m2", to = "Z")
    .build()

  private fun validate(model: ContinuumWorkflowModel, cached: Set<String>, target: String): List<String> =
    validate(
      model = model,
      outputs = cached.associateWith { nodeId -> mapOf("out" to output(nodeId = nodeId)) },
      target = target
    )

  /** Validates a concrete output map. */
  private fun validate(
    model: ContinuumWorkflowModel,
    outputs: Map<String, Map<String, PortData>>,
    target: String
  ): List<String> =
    validator.validate(workflow = model, nodeToOutputsMap = outputs, targetNodeId = target)

  /** A successful cached table output for [nodeId]. */
  private fun output(nodeId: String): PortData = PortData(
    status = PortDataStatus.SUCCESS,
    contentType = "application/parquet",
    tableSpec = emptyList(),
    data = "{remote}source/$nodeId/folder/output.out.parquet"
  )

  @Test
  fun `cached ancestors only are valid`() {
    assertEquals(expected = emptyList(), actual = validate(model = chain(), cached = setOf("A", "B"), target = "C"))
  }

  @Test
  fun `a target with ancestors requires cached results for every ancestor`() {
    assertEquals(
      expected = listOf("Target 'D' cannot run: ancestor unit(s) [A, B, C] have no cached result"),
      actual = validate(model = chain(), cached = emptySet(), target = "D")
    )
  }

  @Test
  fun `a root target needs no cached ancestors`() {
    assertEquals(expected = emptyList(), actual = validate(model = chain(), cached = emptySet(), target = "A"))
  }

  @Test
  fun `an empty cached node map is not a reusable result`() {
    val violations = validate(model = chain(), outputs = mapOf("A" to emptyMap()), target = "B")

    assertContains(iterable = violations, element = "Cached output(s) of node(s) [A] contain no reusable result")
    assertContains(
      iterable = violations,
      element = "Target 'B' cannot run: ancestor unit(s) [A] have no cached result"
    )
  }

  @Test
  fun `every required source port must be cached`() {
    val violations = validate(
      model = chain(),
      outputs = mapOf("A" to mapOf("unconnected" to output(nodeId = "A"))),
      target = "B"
    )

    assertContains(
      iterable = violations,
      element = "Required cached output 'out' of ancestor 'A' for node 'B' is missing"
    )
  }

  @Test
  fun `an unknown target is rejected and named`() {
    val violations = validate(model = chain(), cached = emptySet(), target = "nope")

    assertEquals(expected = 1, actual = violations.size)
    assertContains(charSequence = violations.single(), other = "'nope'")
  }

  @Test
  fun `a cached output of an unknown node is rejected and named`() {
    val violations = validate(model = chain(), cached = setOf("A", "ghost"), target = "C")

    assertContains(iterable = violations, element = "Cached output(s) for [ghost] do not belong to a node of the workflow")
    assertContains(
      iterable = violations,
      element = "Target 'C' cannot run: ancestor unit(s) [B] have no cached result"
    )
  }

  @Test
  fun `a target that already has an output is rejected and named`() {
    val violations = validate(model = chain(), cached = setOf("A", "B", "C"), target = "C")

    assertEquals(expected = listOf("Target 'C' cannot run: it already has an output"), actual = violations)
  }

  @Test
  fun `a cached node downstream of the target is rejected and named`() {
    // Given A→B→C and A→D, with D (not an ancestor-chain member of C) cached, When the target is C
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "C").step(id = "D")
      .edge(from = "A", to = "B").edge(from = "B", to = "C").edge(from = "C", to = "D")
      .build()
    val violations = validate(model = model, cached = setOf("A", "B", "D"), target = "C")

    // Then the downstream output is named (the missing ancestor C of D is reported as well)
    assertContains(
      iterable = violations,
      element = "Target 'C' cannot run: node(s) [D] downstream of it already have outputs"
    )
  }

  @Test
  fun `several downstream cached nodes are all named`() {
    val violations = validate(model = chain(), cached = setOf("C", "D"), target = "B")

    assertContains(
      iterable = violations,
      element = "Target 'B' cannot run: node(s) [C, D] downstream of it already have outputs"
    )
  }

  @Test
  fun `a cached unrelated node is valid`() {
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "X")
      .edge(from = "A", to = "B").edge(from = "A", to = "X")
      .build()

    assertEquals(expected = emptyList(), actual = validate(model = model, cached = setOf("A", "X"), target = "B"))
  }

  @Test
  fun `a target inside a loop with a cached member is rejected`() {
    val violations = validate(model = loopWorkflow(), cached = setOf("A", "m1"), target = "m2")

    assertEquals(expected = 1, actual = violations.size)
    assertContains(charSequence = violations.single(), other = "loop 'L'")
    assertContains(charSequence = violations.single(), other = "[m1]")
  }

  @Test
  fun `a target inside a loop with a cached loop node is rejected`() {
    val violations = validate(model = loopWorkflow(), cached = setOf("A", "L"), target = "m1")

    assertEquals(expected = 1, actual = violations.size)
    assertContains(charSequence = violations.single(), other = "[L]")
  }

  @Test
  fun `a target inside a loop with no cached loop output is valid`() {
    assertEquals(expected = emptyList(), actual = validate(model = loopWorkflow(), cached = setOf("A"), target = "m2"))
  }

  @Test
  fun `a required loop with cached outputs is not a violation`() {
    assertEquals(
      expected = emptyList(),
      actual = validate(model = loopWorkflow(), cached = setOf("A", "m1", "m2"), target = "Z")
    )
  }

  @Test
  fun `a downstream loop with a cached member is rejected`() {
    // Given A→B→loop L; the loop's member is cached, target B
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").loop(id = "L").step(id = "m1", parent = "L")
      .edge(from = "A", to = "B").edge(from = "B", to = "m1")
      .build()

    val violations = validate(model = model, cached = setOf("m1"), target = "B")

    assertContains(
      iterable = violations,
      element = "Target 'B' cannot run: node(s) [m1] downstream of it already have outputs"
    )
  }

  @Test
  fun `an unrelated loop with cached members is valid`() {
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").loop(id = "L").step(id = "m1", parent = "L")
      .edge(from = "A", to = "B").edge(from = "A", to = "m1")
      .build()

    assertEquals(expected = emptyList(), actual = validate(model = model, cached = setOf("A", "m1"), target = "B"))
  }

  @Test
  fun `a cached node whose ancestor has no output is rejected naming both`() {
    val violations = validate(model = chain(), cached = setOf("B", "C"), target = "D")

    // The target cannot run because the full ancestor chain is not present
    assertEquals(
      expected = listOf("Target 'D' cannot run: ancestor unit(s) [A] have no cached result"),
      actual = violations
    )
  }

  @Test
  fun `a gap in the middle of the cached ancestors is rejected`() {
    val violations = validate(model = chain(), cached = setOf("A", "C"), target = "D")

    assertEquals(
      expected = listOf("Target 'D' cannot run: ancestor unit(s) [B] have no cached result"),
      actual = violations
    )
  }

  @Test
  fun `a cached node on another branch needs its own ancestors cached`() {
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "X").step(id = "Y")
      .edge(from = "A", to = "B").edge(from = "A", to = "X").edge(from = "X", to = "Y")
      .build()

    assertEquals(expected = emptyList(), actual = validate(model = model, cached = setOf("A", "X"), target = "B"))
    val violations = validate(model = model, cached = setOf("Y"), target = "B")
    assertContains(
      iterable = violations,
      element = "Target 'B' cannot run: ancestor unit(s) [A] have no cached result"
    )
    assertContains(
      iterable = violations,
      element = "Cached output(s) of [Y] cannot be trusted: ancestor(s) [A, X] have no output"
    )
  }

  @Test
  fun `a cached loop member needs every ancestor of the whole loop cached`() {
    // A → loop L { m1 → m2 } → Z with a member cached but A not
    val violations = validate(model = loopWorkflow(), cached = setOf("m2"), target = "Z")

    assertEquals(
      expected = listOf("Target 'Z' cannot run: ancestor unit(s) [A] have no cached result"),
      actual = violations
    )
  }

  @Test
  fun `a node after a loop counts the loop as an ancestor with an output when any loop node has one`() {
    // Z cached, A cached and one loop member cached: the loop has an output, so the set is closed
    assertEquals(
      expected = emptyList(),
      actual = validate(model = loopWorkflow(), cached = setOf("A", "m1", "Z"), target = "A").filter { "trusted" in it }
    )
    // Z cached but nothing of the loop cached: the loop is the missing ancestor, named by its id
    assertEquals(
      expected = listOf("Cached output(s) of [Z] cannot be trusted: ancestor(s) [L] have no output"),
      actual = validate(model = loopWorkflow(), cached = setOf("A", "Z"), target = "A").filter { "trusted" in it }
    )
  }
}
