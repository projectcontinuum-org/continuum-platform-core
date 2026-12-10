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
@Suppress("LargeClass")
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

  private fun validate(model: ContinuumWorkflowModel, cached: Set<String>, target: String): List<String> = validate(
    model = model,
    outputs = cached.associateWith { nodeId -> mapOf("out" to output(nodeId = nodeId)) },
    target = target,
  )

  /** Validates a concrete output map. */
  private fun validate(
    model: ContinuumWorkflowModel,
    outputs: Map<String, Map<String, PortData>>,
    target: String,
  ): List<String> = validator.validate(workflow = model, nodeToOutputsMap = outputs, targetNodeId = target)

  /** A successful cached table output for [nodeId]. */
  private fun output(nodeId: String): PortData = PortData(
    status = PortDataStatus.SUCCESS,
    contentType = "application/parquet",
    tableSpec = emptyList(),
    data = "{remote}source/$nodeId/folder/output.out.parquet",
  )

  @Test
  fun `cached ancestors only are valid`() {
    assertEquals(expected = emptyList(), actual = validate(model = chain(), cached = setOf("A", "B"), target = "C"))
  }

  @Test
  fun `a target whose ancestors have no cache is valid because they run in the same run`() {
    assertEquals(expected = emptyList(), actual = validate(model = chain(), cached = emptySet(), target = "D"))
  }

  @Test
  fun `a root target needs no cached ancestors`() {
    assertEquals(expected = emptyList(), actual = validate(model = chain(), cached = emptySet(), target = "A"))
  }

  @Test
  fun `an empty cached node map is not a reusable result`() {
    val violations = validate(model = chain(), outputs = mapOf("A" to emptyMap()), target = "B")

    // The malformed entry is still reported; the missing ancestor result itself is not
    assertEquals(expected = listOf("Cached output(s) of node(s) [A] contain no reusable result"), actual = violations)
  }

  @Test
  fun `a cached ancestor without the needed source port is valid because it runs again`() {
    val violations = validate(
      model = chain(),
      outputs = mapOf("A" to mapOf("unconnected" to output(nodeId = "A"))),
      target = "B",
    )

    assertEquals(expected = emptyList(), actual = violations)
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

    assertEquals(
      expected = listOf("Cached output(s) for [ghost] do not belong to a node of the workflow"),
      actual = violations,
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

    // Then the downstream output is named
    assertContains(
      iterable = violations,
      element = "Target 'C' cannot run: node(s) [D] downstream of it already have outputs",
    )
  }

  @Test
  fun `several downstream cached nodes are all named`() {
    val violations = validate(model = chain(), cached = setOf("C", "D"), target = "B")

    assertContains(
      iterable = violations,
      element = "Target 'B' cannot run: node(s) [C, D] downstream of it already have outputs",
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
      actual = validate(model = loopWorkflow(), cached = setOf("A", "m1", "m2"), target = "Z"),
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
      element = "Target 'B' cannot run: node(s) [m1] downstream of it already have outputs",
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
  fun `a cached node whose own ancestor is missing from the map is rejected and names both`() {
    // Given A→B→C→D with C cached but its parent B not, When the target is D
    val violations = validate(model = chain(), cached = setOf("A", "C"), target = "D")

    // Then C is rejected, naming the missing provider B
    assertEquals(
      expected = listOf("Cached output of node 'C' cannot be reused: its upstream node(s) [B] have no reusable cached result"),
      actual = violations,
    )
  }

  @Test
  fun `a cached node whose ancestor is cached is accepted`() {
    assertEquals(expected = emptyList(), actual = validate(model = chain(), cached = setOf("A", "B", "C"), target = "D"))
  }

  @Test
  fun `a cached node whose ancestor only has a failed port is rejected`() {
    val failed = output(nodeId = "A").copy(status = PortDataStatus.FAILED)
    val violations = validate(
      model = chain(),
      outputs = mapOf("A" to mapOf("out" to failed), "B" to mapOf("out" to output(nodeId = "B"))),
      target = "C",
    )

    // The malformed ancestor entry is reported as well as the node that depended on it
    assertContains(
      iterable = violations,
      element = "Cached output of node 'B' cannot be reused: its upstream node(s) [A] have no reusable cached result",
    )
  }

  @Test
  fun `a cached ancestor that lacks the port the cached node reads is rejected`() {
    val violations = validate(
      model = chain(),
      outputs = mapOf(
        "A" to mapOf("unconnected" to output(nodeId = "A")),
        "B" to mapOf("out" to output(nodeId = "B")),
      ),
      target = "C",
    )

    assertEquals(
      expected = listOf("Cached output of node 'B' cannot be reused: its upstream node(s) [A] have no reusable cached result"),
      actual = violations,
    )
  }

  @Test
  fun `uncached nodes with uncached ancestors are accepted`() {
    // Only A is cached; B and C are uncached and run, nothing cached sits below a gap
    assertEquals(expected = emptyList(), actual = validate(model = chain(), cached = setOf("A"), target = "D"))
    assertEquals(expected = emptyList(), actual = validate(model = chain(), cached = emptySet(), target = "D"))
  }

  @Test
  fun `a cached node on another branch without its own ancestors is rejected`() {
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "X").step(id = "Y")
      .edge(from = "A", to = "B").edge(from = "A", to = "X").edge(from = "X", to = "Y")
      .build()

    val violations = validate(model = model, cached = setOf("Y"), target = "B")

    assertEquals(
      expected = listOf("Cached output of node 'Y' cannot be reused: its upstream node(s) [X] have no reusable cached result"),
      actual = violations,
    )
  }

  @Test
  fun `a cached loop member without the cached ancestors of the loop is rejected`() {
    val violations = validate(model = loopWorkflow(), cached = setOf("m2"), target = "Z")

    assertEquals(
      expected = listOf("Cached output of node 'm2' cannot be reused: its upstream node(s) [A] have no reusable cached result"),
      actual = violations,
    )
  }

  @Test
  fun `a cached loop member with the cached ancestors of the loop is accepted`() {
    assertEquals(
      expected = emptyList(),
      actual = validate(model = loopWorkflow(), cached = setOf("A", "m2"), target = "Z"),
    )
  }

  @Test
  fun `a cached downstream node is reported once, not also as a closure violation`() {
    // C is the target and D is cached while C is not: only the downstream rule speaks
    val violations = validate(model = chain(), cached = setOf("A", "B", "D"), target = "C")

    assertEquals(
      expected = listOf("Target 'C' cannot run: node(s) [D] downstream of it already have outputs"),
      actual = violations,
    )
  }

  /** A → loop L { m1 → m2 } → N → Z. */
  private fun loopThenNode(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").loop(id = "L").step(id = "m1", parent = "L").step(id = "m2", parent = "L")
    .step(id = "N").step(id = "Z")
    .edge(from = "A", to = "m1").edge(from = "m1", to = "m2").edge(from = "m2", to = "N").edge(from = "N", to = "Z")
    .build()

  @Test
  fun `a cached node below a loop the target needs is rejected because the loop runs again`() {
    // Given the loop is required by target Z and N (below it) is cached, together with A and a loop member
    val violations = validate(model = loopThenNode(), cached = setOf("A", "m2", "N"), target = "Z")

    // Then only N is rejected, naming the loop. m2 is not reported because its only outside input, A, is cached and
    // reused (this test does not depend on the required-loop exemption; the serial-loop tests below do)
    assertEquals(
      expected = listOf("Cached output of node 'N' cannot be reused: its upstream loop(s) [L] run again"),
      actual = violations,
    )
  }

  @Test
  fun `a cached node below a loop the target does not need is accepted`() {
    // Given an extra target branch A→T that does not use the loop at all
    val model = LoopWorkflowBuilder()
      .source(id = "A").loop(id = "L").step(id = "m1", parent = "L").step(id = "N").step(id = "T")
      .edge(from = "A", to = "m1").edge(from = "m1", to = "N").edge(from = "A", to = "T")
      .build()

    // When the target is T, the loop does not run, so its cached members and N stay consistent
    assertEquals(expected = emptyList(), actual = validate(model = model, cached = setOf("A", "m1", "N"), target = "T"))
  }

  /** X → C, X → R, C → T, R → T where the X→R edge reads port `p` and X→C reads port `q`. */
  private fun portModel(): ContinuumWorkflowModel {
    val base = LoopWorkflowBuilder()
      .source(id = "X").step(id = "C").step(id = "R").step(id = "T")
      .edge(from = "X", to = "C").edge(from = "X", to = "R").edge(from = "C", to = "T").edge(from = "R", to = "T")
      .build()
    return base.copy(
      edges = base.edges.map { edge ->
        when (edge.id) {
          "X-C" -> edge.copy(sourceHandle = "q")
          "X-R" -> edge.copy(sourceHandle = "p")
          else -> edge
        }
      },
    )
  }

  @Test
  fun `a cached node is rejected when its provider re-runs because a running node reads another port of it`() {
    // Given X cached with only port q, C cached (reads X.q), R uncached (reads X.p), target T
    val outputs = mapOf(
      "X" to mapOf("q" to output(nodeId = "X")),
      "C" to mapOf("out" to output(nodeId = "C")),
    )

    val violations = validate(model = portModel(), outputs = outputs, target = "T")

    // Then X must run again for R, so reusing C would be inconsistent
    assertEquals(
      expected = listOf(
        "Cached output of node 'C' cannot be reused: its upstream node(s) [X] run again, " +
          "because a node that has to run reads a source port of them that is not cached",
      ),
      actual = violations,
    )
  }

  @Test
  fun `a cached provider that has every port a running node reads is accepted`() {
    val outputs = mapOf(
      "X" to mapOf("q" to output(nodeId = "X"), "p" to output(nodeId = "X")),
      "C" to mapOf("out" to output(nodeId = "C")),
    )

    assertEquals(expected = emptyList(), actual = validate(model = portModel(), outputs = outputs, target = "T"))
  }

  @Test
  fun `a diamond with a cached branch and cached root is accepted and one with an uncached root is rejected`() {
    // Given A→B, A→C, B→D, C→D and target D
    val diamond = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "C").step(id = "D")
      .edge(from = "A", to = "B").edge(from = "A", to = "C").edge(from = "B", to = "D").edge(from = "C", to = "D")
      .build()

    // B cached with A cached: C runs, nothing inconsistent
    assertEquals(expected = emptyList(), actual = validate(model = diamond, cached = setOf("A", "B"), target = "D"))

    // B cached without A: B was computed from an A that would run again
    assertEquals(
      expected = listOf("Cached output of node 'B' cannot be reused: its upstream node(s) [A] have no reusable cached result"),
      actual = validate(model = diamond, cached = setOf("B"), target = "D"),
    )
  }

  @Test
  fun `the target's own missing providers are not a closure violation`() {
    // A cached target is rejected on its own; its uncached ancestors add no second message
    assertEquals(
      expected = listOf("Target 'C' cannot run: it already has an output"),
      actual = validate(model = chain(), cached = setOf("C"), target = "C"),
    )
  }

  @Test
  fun `serial loops with cached members are accepted because a required loop drops its member outputs`() {
    // Given A → L1 { a1 } → L2 { b1 } → Z, with the members cached and target Z: both loops re-run fully
    val model = LoopWorkflowBuilder()
      .source(id = "A").loop(id = "L1").step(id = "a1", parent = "L1")
      .loop(id = "L2").step(id = "b1", parent = "L2").step(id = "Z")
      .edge(from = "A", to = "a1").edge(from = "a1", to = "b1").edge(from = "b1", to = "Z")
      .build()

    // Then b1 reads from a loop that runs again, yet it is not reused (its output is dropped), so nothing is wrong
    assertEquals(expected = emptyList(), actual = validate(model = model, cached = setOf("A", "a1", "b1"), target = "Z"))
  }

  /** Edges X.p -> reader and X.q -> R, with R and the reader both feeding Z; the reader is a plain node or a loop member. */
  private fun forcedRerunModel(readerInLoop: Boolean): ContinuumWorkflowModel {
    val builder = LoopWorkflowBuilder().source(id = "A").step(id = "R")
    if (readerInLoop) builder.loop(id = "L").step(id = "m1", parent = "L") else builder.step(id = "m1")
    val base = builder.step(id = "Z")
      .edge(from = "A", to = "R").edge(from = "A", to = "m1").edge(from = "m1", to = "Z").edge(from = "R", to = "Z")
      .build()
    return base.copy(
      edges = base.edges.map { edge ->
        when (edge.id) {
          "A-R" -> edge.copy(sourceHandle = "q")
          "A-m1" -> edge.copy(sourceHandle = "p")
          else -> edge
        }
      },
    )
  }

  @Test
  fun `a loop member reading a provider that must re-run for another port is accepted`() {
    // Given A cached with only port p, R (uncached) reading A.q, loop L { m1 } reading A.p, and Z reading m1 and R
    val outputs = mapOf(
      "A" to mapOf("p" to output(nodeId = "A")),
      "m1" to mapOf("out" to output(nodeId = "m1")),
    )

    // Then A must run again for R, but m1 sits in a required loop and its output is dropped, so it is accepted
    assertEquals(
      expected = emptyList(),
      actual = validate(model = forcedRerunModel(readerInLoop = true), outputs = outputs, target = "Z"),
    )
  }

  @Test
  fun `a plain node reading a provider that must re-run for another port is rejected`() {
    // Given the same shape with a plain node in place of the loop member
    val outputs = mapOf(
      "A" to mapOf("p" to output(nodeId = "A")),
      "m1" to mapOf("out" to output(nodeId = "m1")),
    )

    assertEquals(
      expected = listOf(
        "Cached output of node 'm1' cannot be reused: its upstream node(s) [A] run again, " +
          "because a node that has to run reads a source port of them that is not cached",
      ),
      actual = validate(model = forcedRerunModel(readerInLoop = false), outputs = outputs, target = "Z"),
    )
  }

  @Test
  fun `a cached node reading a loop member that is not cached is rejected naming the member`() {
    // Given A → L { m1 → m2 } → N with A and N cached, m2 not
    val violations = validate(model = loopThenNode(), cached = setOf("A", "N"), target = "Z")

    assertEquals(
      expected = listOf("Cached output of node 'N' cannot be reused: its upstream node(s) [m2] have no reusable cached result"),
      actual = violations,
    )
  }

  @Test
  fun `one cached node with several offending providers names them all, sorted`() {
    // Given A→B, A→C, B→D, C→D, D→E and target E
    val diamond = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "C").step(id = "D").step(id = "E")
      .edge(from = "A", to = "B").edge(from = "A", to = "C").edge(from = "B", to = "D").edge(from = "C", to = "D")
      .edge(from = "D", to = "E")
      .build()

    assertEquals(
      expected = listOf("Cached output of node 'D' cannot be reused: its upstream node(s) [B, C] have no reusable cached result"),
      actual = validate(model = diamond, cached = setOf("D"), target = "E"),
    )
    // With A and B cached, only C is still missing; B itself is fine
    assertEquals(
      expected = listOf("Cached output of node 'D' cannot be reused: its upstream node(s) [C] have no reusable cached result"),
      actual = validate(model = diamond, cached = setOf("A", "B", "D"), target = "E"),
    )
  }

  /** The same model with the given edge ids read from the given source ports instead of `out`. */
  private fun withSourceHandles(model: ContinuumWorkflowModel, handles: Map<String, String>): ContinuumWorkflowModel = model.copy(edges = model.edges.map { edge -> edge.copy(sourceHandle = handles[edge.id] ?: edge.sourceHandle) })

  @Test
  fun `providers inside one message are sorted although they were added unsorted`() {
    // Given edges added as A→C, A→B, C→D, B→D, D→E, so D's providers C and B are met in unsorted order
    val model = LoopWorkflowBuilder()
      .source(id = "A").step(id = "B").step(id = "C").step(id = "D").step(id = "E")
      .edge(from = "A", to = "C").edge(from = "A", to = "B").edge(from = "C", to = "D").edge(from = "B", to = "D")
      .edge(from = "D", to = "E")
      .build()

    // Then the message lists them sorted
    assertEquals(
      expected = listOf("Cached output of node 'D' cannot be reused: its upstream node(s) [B, C] have no reusable cached result"),
      actual = validate(model = model, cached = setOf("D"), target = "E"),
    )
  }

  @Test
  fun `messages follow the node order and the kinds of one node follow the declaration order`() {
    // Given nodes in the order X, L { m, m2 }, D2, D1, T; D1 reads the uncached X and the loop member m, D2 reads X.
    // The loop member m2 is never cached, so the loop is not fully cached and runs
    val model = LoopWorkflowBuilder()
      .source(id = "X").loop(id = "L").step(id = "m", parent = "L").step(id = "m2", parent = "L").step(id = "D2").step(id = "D1").step(id = "T")
      .edge(from = "X", to = "D1").edge(from = "m", to = "D1").edge(from = "X", to = "D2")
      .edge(from = "m", to = "T").edge(from = "D1", to = "T").edge(from = "D2", to = "T")
      .build()

    // When m, D1 and D2 are cached and the target is T (m is cached so it is not reported itself)
    val violations = validate(model = model, cached = setOf("m", "D1", "D2"), target = "T")

    // Then D2 comes before D1 (the order of `nodes`, not of the ids), and for D1 the missing-result message comes
    // before the loop-runs-again one
    assertEquals(
      expected = listOf(
        "Cached output of node 'D2' cannot be reused: its upstream node(s) [X] have no reusable cached result",
        "Cached output of node 'D1' cannot be reused: its upstream node(s) [X] have no reusable cached result",
        "Cached output of node 'D1' cannot be reused: its upstream loop(s) [L] run again",
      ),
      actual = violations,
    )
  }

  @Test
  fun `a cached member of a loop the target does not need is not exempt from the re-run rule`() {
    // Given A, R, L { m1 }, Z with A→R reading port q, A→m1 reading port p, R→Z; the loop is not needed by target Z
    val base = LoopWorkflowBuilder()
      .source(id = "A").step(id = "R").loop(id = "L").step(id = "m1", parent = "L").step(id = "Z")
      .edge(from = "A", to = "R").edge(from = "A", to = "m1").edge(from = "R", to = "Z")
      .build()
    val model = withSourceHandles(model = base, handles = mapOf("A-R" to "q", "A-m1" to "p"))

    // When A is cached with only p and m1 is cached: R must run and needs A.q, so A runs again
    val outputs = mapOf(
      "A" to mapOf("p" to output(nodeId = "A")),
      "m1" to mapOf("out" to output(nodeId = "m1")),
    )

    // Then m1 is kept (the loop does not run, so its output is not dropped) on top of an A that runs again: rejected
    assertEquals(
      expected = listOf(
        "Cached output of node 'm1' cannot be reused: its upstream node(s) [A] run again, " +
          "because a node that has to run reads a source port of them that is not cached",
      ),
      actual = validate(model = model, outputs = outputs, target = "Z"),
    )
  }

  @Test
  fun `a node below a fully cached loop is accepted because the loop is reused and does not run again`() {
    // Given A → L { m1 → m2 } → N → Z with A, both members and N cached (the loop node has no entry), target Z
    val violations = validate(model = loopThenNode(), cached = setOf("A", "m1", "m2", "N"), target = "Z")

    // Then nothing is inconsistent: only Z runs
    assertEquals(expected = emptyList(), actual = violations)
  }

  @Test
  fun `a node below a loop with a member that is not cached is still rejected`() {
    // Given m1 has no cached result, so the loop is not reusable and runs again
    val violations = validate(model = loopThenNode(), cached = setOf("A", "m2", "N"), target = "Z")

    // Then N is rejected because the loop it reads from runs again
    assertEquals(
      expected = listOf("Cached output of node 'N' cannot be reused: its upstream loop(s) [L] run again"),
      actual = violations,
    )
  }

  @Test
  fun `a fully cached loop whose provider has no cached result is rejected for its cached members`() {
    // Given the loop fully cached but A not cached
    val violations = validate(model = loopWorkflow(), cached = setOf("L", "m1", "m2"), target = "Z")

    // Then every cached node of the loop unit is rejected: its upstream data is not cached
    assertEquals(
      expected = listOf("L", "m1", "m2").map { nodeId ->
        "Cached output of node '$nodeId' cannot be reused: its upstream node(s) [A] have no reusable cached result"
      },
      actual = violations,
    )
  }

  @Test
  fun `serial loops are accepted when the first is reused and the second runs, and rejected when the first runs under a cached second`() {
    // Given A → L1 { a1 } → L2 { b1 } → Z
    val model = LoopWorkflowBuilder()
      .source(id = "A").loop(id = "L1").step(id = "a1", parent = "L1").loop(id = "L2").step(id = "b1", parent = "L2")
      .step(id = "Z")
      .edge(from = "A", to = "a1").edge(from = "a1", to = "b1").edge(from = "b1", to = "Z")
      .build()

    // Then a reused first loop with an uncached second one is valid
    assertEquals(expected = emptyList(), actual = validate(model = model, cached = setOf("A", "L1", "a1"), target = "Z"))
    // But a second loop cached below a first one without a cached member reads uncached upstream data
    assertEquals(
      expected = listOf("L2", "b1").map { nodeId ->
        "Cached output of node '$nodeId' cannot be reused: its upstream node(s) [a1] have no reusable cached result"
      },
      actual = validate(model = model, cached = setOf("A", "L1", "L2", "b1"), target = "Z"),
    )
  }
}
