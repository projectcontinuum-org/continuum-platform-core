package org.projectcontinuum.core.commons.workflow.flowvariable

import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity.NodeOutputSystemPort
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.workflow.fixtures.LoopWorkflowBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The flow-variable answer the api-server's endpoint serves to the workbench, for both the CEL picker (what a node
 * could read as input, before it has run) and the Node Outputs Flow Variables tab (what a node has, after running:
 * its own values plus what it inherited, told apart).
 */
@Suppress("LargeClass")
class FlowVariableAvailabilityTest {

  private val dataPort = PortData(status = PortDataStatus.SUCCESS, contentType = "text/plain", tableSpec = emptyList(), data = "x")

  /** Completed outputs of a node: one data port, plus `$variable` when it set any. */
  private fun completed(ownVariables: Map<String, Any> = emptyMap()): Map<String, PortData> {
    if (ownVariables.isEmpty()) return mapOf("out" to dataPort)
    return mapOf("out" to dataPort, NodeOutputSystemPort.VARIABLE.key to FlowVariables.toPortData(variables = ownVariables))
  }

  private fun scopesByName(variables: List<FlowVariableAvailability.AvailableVariable>) = variables.associate { variable -> variable.name to variable.scope }

  @Test
  fun `a grandparent's variable reaches a node through a parent that never produced outputs`() {
    // Given: A -> B -> C, where B has not run yet (not in the outputs map at all).
    val workflow = LoopWorkflowBuilder().source(id = "A").step(id = "B").step(id = "C").edge(from = "A", to = "B").edge(from = "B", to = "C").build()
    val outputs = mapOf("A" to completed(mapOf("x" to 1)))

    // When: asking what C can read (C has not run itself either, so this is the CEL-picker use case).
    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "C", nodeToOutputsMap = outputs)

    // Then: "x" is still visible, attributed to A, with upstream scope and inherited origin.
    assertEquals(
      listOf(
        FlowVariableAvailability.AvailableVariable(
          name = "x",
          value = 1,
          sourceNodeId = "A",
          scope = FlowVariableAvailability.VariableScope.UPSTREAM,
          origin = FlowVariableAvailability.VariableOrigin.INHERITED,
        ),
      ),
      result.variables,
    )
    assertEquals(emptyList(), result.conflicts)
    assertFalse(result.onlyBuiltIn)
    // B never produced an output: it is a parent of C and has no entry in the map.
    assertTrue(result.someAncestorNotRun)
  }

  @Test
  fun `a diamond conflict keeps the lower input port's value and is also reported separately`() {
    // Given: A feeds both B and C; D reads B on its first port and C on its second; both set "k" differently.
    val workflow = ContinuumWorkflowModel(
      version = WORKFLOW_SUPPORTED_VERSION_MAX,
      name = "diamond",
      nodes = listOf(
        node(id = "A", inputPortIds = emptyList()),
        node(id = "B", inputPortIds = listOf("in")),
        node(id = "C", inputPortIds = listOf("in")),
        node(id = "D", inputPortIds = listOf("first", "second")),
      ),
      edges = listOf(
        edge(source = "A", target = "B"),
        edge(source = "A", target = "C"),
        edge(source = "B", target = "D", targetHandle = "first"),
        edge(source = "C", target = "D", targetHandle = "second"),
      ),
    )
    val outputs = mapOf("A" to completed(), "B" to completed(mapOf("k" to "from-B")), "C" to completed(mapOf("k" to "from-C")))

    // When: asking what D can read.
    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "D", nodeToOutputsMap = outputs)

    // Then: the value list silently prefers the lowest input port's value, matching a real run's fan-in rule...
    assertEquals(
      listOf(
        FlowVariableAvailability.AvailableVariable(
          name = "k",
          value = "from-B",
          sourceNodeId = "B",
          scope = FlowVariableAvailability.VariableScope.UPSTREAM,
          origin = FlowVariableAvailability.VariableOrigin.INHERITED,
        ),
      ),
      result.variables,
    )
    // ... while the conflict itself is still surfaced, for a UI that wants to explain the choice (as the Node
    // Outputs tab does with an info banner).
    assertEquals(
      listOf(FlowVariableAvailability.VariableConflict(name = "k", keptFromNodeId = "B", ignoredFromNodeId = "C")),
      result.conflicts,
    )
    // Every ancestor of D (A, B, C) is cached, so nothing is missing.
    assertFalse(result.someAncestorNotRun)
  }

  @Test
  fun `a member inside a loop sees what an earlier member carried out plus the builtin iteration counter`() {
    // Given: seed -> [fetch -> append] inside loop L.
    val workflow = LoopWorkflowBuilder()
      .source(id = "seed")
      .loop(id = "L")
      .step(id = "fetch", parent = "L")
      .step(id = "append", parent = "L")
      .edge(from = "seed", to = "fetch")
      .edge(from = "fetch", to = "append")
      .build()
    // "fetch" already produced "total" in the one cached snapshot the editor has.
    val outputs = mapOf("fetch" to completed(mapOf("total" to 5)))

    // When: asking what "append" (the second member, not itself an entry member, and not run itself) can read.
    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "append", nodeToOutputsMap = outputs)

    // Then: "total" arrives as an upstream value from "fetch" (append is not an entry member, so no carry override
    // applies to it directly), and the builtin iteration counter (a static placeholder, since append has not itself
    // run) is always offered inside a loop.
    assertEquals(
      mapOf("total" to FlowVariableAvailability.VariableScope.UPSTREAM, "iteration" to FlowVariableAvailability.VariableScope.BUILTIN),
      scopesByName(result.variables),
    )
    val iteration = result.variables.single { variable -> variable.name == "iteration" }
    assertEquals(1, iteration.value)
    assertEquals("L", iteration.sourceNodeId)
    assertEquals(FlowVariableAvailability.VariableOrigin.INHERITED, iteration.origin)
  }

  @Test
  fun `the entry member of a loop sees the loop's own carried variables, approximated from one cached snapshot`() {
    // Given: seed -> [fetch -> append] inside loop L; "append" set "total" in the one cached iteration, which the
    // approximation treats as what is carried into the next iteration (the loop itself has no cached output yet).
    val workflow = LoopWorkflowBuilder()
      .source(id = "seed")
      .loop(id = "L")
      .step(id = "fetch", parent = "L")
      .step(id = "append", parent = "L")
      .edge(from = "seed", to = "fetch")
      .edge(from = "fetch", to = "append")
      .build()
    val outputs = mapOf("append" to completed(mapOf("total" to 9)))

    // When: asking what "fetch" (the loop's entry member) can read.
    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "fetch", nodeToOutputsMap = outputs)

    // Then: "total" is offered with loop-carried scope, attributed to the loop itself.
    val total = result.variables.single { variable -> variable.name == "total" }
    assertEquals(9, total.value)
    assertEquals("L", total.sourceNodeId)
    assertEquals(FlowVariableAvailability.VariableScope.LOOP_CARRIED, total.scope)
  }

  @Test
  fun `a finished loop's own stored carried output is preferred over the one-iteration approximation`() {
    // Given: a loop that has actually run several iterations; its own node output already holds the real, final
    // carried set ("total": 42), which is NOT what a one-iteration replay from "append"'s last snapshot would be.
    val workflow = LoopWorkflowBuilder()
      .source(id = "seed")
      .loop(id = "L")
      .step(id = "fetch", parent = "L")
      .step(id = "append", parent = "L")
      .edge(from = "seed", to = "fetch")
      .edge(from = "fetch", to = "append")
      .build()
    val outputs = mapOf(
      "append" to completed(mapOf("total" to 9)), // what the last iteration's member set
      "L" to completed(mapOf("total" to 42)), // the loop's own stored, ground-truth carried output
    )

    // When: asking what "fetch" (the loop's entry member) can read.
    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "fetch", nodeToOutputsMap = outputs)

    // Then: the ground truth (42) is used, not the approximation that would have been derived from "append" (9).
    val total = result.variables.single { variable -> variable.name == "total" }
    assertEquals(42, total.value)
    assertEquals("L", total.sourceNodeId)
  }

  @Test
  fun `a loop node's own condition reads the loop's end-of-iteration variables`() {
    // Given: a loop whose only member sets "count"; the target is the loop node itself (authoring its condition).
    val workflow = LoopWorkflowBuilder()
      .source(id = "seed")
      .loop(id = "L")
      .step(id = "member", parent = "L")
      .edge(from = "seed", to = "member")
      .build()
    val outputs = mapOf("member" to completed(mapOf("count" to 3)))

    // When: asking what the loop node "L" can read for its own condition.
    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "L", nodeToOutputsMap = outputs)

    // Then: "count" is visible (fed in by the member, carried as the end-of-iteration result) and "iteration" is
    // offered too, attributed to the loop itself since the target is the loop.
    assertEquals(3, result.variables.single { variable -> variable.name == "count" }.value)
    val iteration = result.variables.single { variable -> variable.name == "iteration" }
    assertEquals("L", iteration.sourceNodeId)
    assertEquals(FlowVariableAvailability.VariableScope.BUILTIN, iteration.scope)
  }

  @Test
  fun `a node at the top level never gets the builtin iteration counter, and reports only builtin when nothing is known`() {
    val workflow = LoopWorkflowBuilder().source(id = "A").step(id = "B").edge(from = "A", to = "B").build()

    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "B", nodeToOutputsMap = emptyMap())

    assertEquals(emptyList(), result.variables)
    assertNull(result.variables.find { variable -> variable.name == "iteration" })
    assertTrue(result.onlyBuiltIn)
    assertTrue(result.someAncestorNotRun) // A has not run either.
  }

  @Test
  fun `the Node Outputs tab view, a node's own output overriding an inherited value`() {
    // Given: A -> B; A sets "x" and "keep"; B has itself already run, keeping "x" (its own, different value) and
    // adding "mine" (never inherited at all).
    val workflow = LoopWorkflowBuilder().source(id = "A").step(id = "B").edge(from = "A", to = "B").build()
    val outputs = mapOf(
      "A" to completed(mapOf("x" to 1, "keep" to "a")),
      "B" to completed(mapOf("x" to 10, "mine" to true)),
    )

    // When: asking what B has (the Node Outputs tab's point of view: B has already run).
    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "B", nodeToOutputsMap = outputs)

    val byName = result.variables.associateBy { variable -> variable.name }
    // "x": B overrode what it inherited; both values are kept so the UI can show "overrides inherited: 1".
    assertEquals(10, byName.getValue("x").value)
    assertEquals(1, byName.getValue("x").inheritedValue)
    assertEquals(FlowVariableAvailability.VariableOrigin.OVERRIDDEN, byName.getValue("x").origin)
    assertEquals(FlowVariableAvailability.VariableScope.OWN, byName.getValue("x").scope)
    // "keep": inherited only, B did not touch it.
    assertEquals("a", byName.getValue("keep").value)
    assertEquals(FlowVariableAvailability.VariableOrigin.INHERITED, byName.getValue("keep").origin)
    // "mine": B set it itself, nothing with that name was ever inherited.
    assertEquals(true, byName.getValue("mine").value)
    assertEquals(FlowVariableAvailability.VariableOrigin.SET, byName.getValue("mine").origin)
    assertNull(byName.getValue("mine").inheritedValue)
  }

  @Test
  fun `a loop member that has actually run shows its own real iteration count, not the static placeholder`() {
    // Given: a loop member that ran its third iteration, with "iteration" stored on its own output like every member's
    // output the orchestrator completes (the worker's default variable for a loop run).
    val workflow = LoopWorkflowBuilder().source(id = "seed").loop(id = "L").step(id = "member", parent = "L").edge(from = "seed", to = "member").build()
    val outputs = mapOf("member" to completed(mapOf("count" to 1, FlowVariables.ITERATION to 3)))

    // When: asking what "member" has (Node Outputs tab, after it ran).
    val result = FlowVariableAvailability.of(workflow = workflow, targetNodeId = "member", nodeToOutputsMap = outputs)

    val iteration = result.variables.single { variable -> variable.name == "iteration" }
    assertEquals(3, iteration.value)
    assertEquals("member", iteration.sourceNodeId)
    assertEquals(FlowVariableAvailability.VariableOrigin.SET, iteration.origin)
    assertEquals(FlowVariableAvailability.VariableScope.BUILTIN, iteration.scope)
  }

  private val textPort = ContinuumWorkflowModel.NodePort(name = "table", contentType = "text/plain")

  private fun node(id: String, inputPortIds: List<String>) = ContinuumWorkflowModel.Node(
    id = id,
    type = "BaseNode",
    position = ContinuumWorkflowModel.Position(x = 0.0, y = 0.0),
    data = ContinuumWorkflowModel.NodeData(
      description = id,
      title = id,
      nodeModel = "test.node.$id",
      inputs = inputPortIds.associateWith { textPort }.ifEmpty { null },
      outputs = mapOf("out" to textPort),
    ),
    width = 1,
    height = 1,
    selected = false,
  )

  private fun edge(source: String, target: String, targetHandle: String = "in") = ContinuumWorkflowModel.Edge(
    id = "$source-$target-$targetHandle",
    source = source,
    target = target,
    sourceHandle = "out",
    targetHandle = targetHandle,
  )
}
