package org.projectcontinuum.core.orchestration.workflow

import io.temporal.api.enums.v1.EventType
import io.temporal.client.WorkflowFailedException
import io.temporal.failure.ApplicationFailure
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.NodeStatus
import org.projectcontinuum.core.commons.model.ExecutionStatus
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.workflow.fixtures.LoopWorkflowBuilder
import org.projectcontinuum.core.orchestration.workflow.fixtures.PartialWorkflowEnv
import org.projectcontinuum.core.orchestration.workflow.fixtures.ScriptedLoopConditionEvaluator
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A partial run executes only the target and the ancestors it needs, reuses the outputs it is given, leaves everything
 * else untouched and rejects a request that cannot be honoured, all inside one Temporal test environment with fake
 * node activities that record what they were dispatched with.
 */
class PartialWorkflowTest {

  private fun data(value: String): PortData =
    PortData(status = PortDataStatus.SUCCESS, contentType = "text/plain", tableSpec = emptyList(), data = value)

  /** A cached output in the shape every test node produces: one `out` port. */
  private fun cached(value: String): Map<String, PortData> = mapOf("out" to data(value = value))

  /** A→B→C and A→D. */
  private fun branching(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").step(id = "B").step(id = "C").step(id = "D")
    .edge(from = "A", to = "B").edge(from = "B", to = "C").edge(from = "A", to = "D")
    .build()

  /** A→B→C→D, a plain chain. */
  private fun chain(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").step(id = "B").step(id = "C").step(id = "D")
    .edge(from = "A", to = "B").edge(from = "B", to = "C").edge(from = "C", to = "D")
    .build()

  /** A→loop L { m1→m2 }→Z, with the edges attached to the members as the editor stores them. */
  private fun loopChain(): ContinuumWorkflowModel = LoopWorkflowBuilder()
    .source(id = "A").loop(id = "L").step(id = "m1", parent = "L").step(id = "m2", parent = "L").step(id = "Z")
    .edge(from = "A", to = "m1").edge(from = "m1", to = "m2").edge(from = "m2", to = "Z")
    .build()

  /** Every plain node returns one `out` port carrying its own id, unless a test configured something else. */
  private fun PartialWorkflowEnv.defaultOutputsFor(model: ContinuumWorkflowModel) {
    model.nodes.forEach { node -> fakeNodeActivity.successOutputs.putIfAbsent(node.id, cached(value = node.id)) }
  }

  /** The outcome of one run: the returned outputs, or the failure the run ended with. */
  private class Outcome(val outputs: Map<String, Map<String, PortData>>?, val failure: ApplicationFailure?)

  private fun PartialWorkflowEnv.run(
    model: ContinuumWorkflowModel,
    cachedOutputs: Map<String, Map<String, PortData>>,
    target: String
  ): Outcome {
    defaultOutputsFor(model = model)
    val started = startPartial(model = model, cachedOutputs = cachedOutputs, targetNodeId = target)
    return try {
      Outcome(outputs = started.result.get(15, TimeUnit.SECONDS), failure = null)
    } catch (failure: ExecutionException) {
      val workflowFailure = failure.cause as WorkflowFailedException
      Outcome(outputs = null, failure = workflowFailure.cause as ApplicationFailure)
    }
  }

  /** Asserts the run was rejected as an invalid request, with a message that names every given node. */
  private fun assertRejected(env: PartialWorkflowEnv, outcome: Outcome, vararg namedNodes: String) {
    val failure = assertNotNull(actual = outcome.failure, message = "the run should have failed")
    assertEquals(expected = "INVALID_PARTIAL_REQUEST", actual = failure.type)
    assertTrue(actual = failure.isNonRetryable)
    namedNodes.forEach { nodeId ->
      assertTrue(
        actual = failure.originalMessage.contains(other = nodeId),
        message = "message names $nodeId: ${failure.originalMessage}"
      )
    }
    // Nothing was dispatched, resolved or published
    assertTrue(actual = env.fakeNodeActivity.invokedNodeIds.isEmpty())
    assertTrue(actual = env.fakeInitializeActivity.requestedNodeIds.isEmpty())
    assertTrue(actual = env.events.isEmpty())
  }

  @Test
  fun `a target whose ancestors are not cached is rejected before anything is dispatched`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A→B→C and A→D with nothing cached, When the target is C
      val outcome = env.run(model = branching(), cachedOutputs = emptyMap(), target = "C")

      // Then the request fails and no node is dispatched
      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("A", "B"))
    }
  }

  @Test
  fun `cached ancestors are reused so only the target runs and it receives the cached data and variables`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A and B cached, B carrying a flow variable on its variable port
      val cachedB = cached(value = "cached-B") + ("\$variable" to FlowVariables.toPortData(variables = mapOf("threshold" to 7)))
      val outcome = env.run(
        model = branching(),
        cachedOutputs = mapOf("A" to cached(value = "cached-A"), "B" to cachedB),
        target = "C"
      )

      // Then only C was dispatched, with B's cached data and B's flow variable
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("C"), actual = env.fakeNodeActivity.invokedNodeIds)
      val inputs = env.fakeNodeActivity.receivedInputs.getValue(key = "C")
      assertEquals(expected = data(value = "cached-B"), actual = inputs["in"])
      assertEquals(expected = 7, actual = FlowVariables.extract(ports = inputs)["threshold"])
      // And the reused nodes show SUCCESS, with their cached output kept in the result
      assertEquals(expected = NodeStatus.SUCCESS, actual = env.lastStatuses()["A"])
      assertEquals(expected = NodeStatus.SUCCESS, actual = env.lastStatuses()["B"])
      assertEquals(expected = data(value = "cached-A"), actual = outcome.outputs!!.getValue(key = "A")["out"])
    }
  }

  @Test
  fun `a missing cached ancestor is rejected even when its parent is cached`() {
    PartialWorkflowEnv.create().use { env ->
      val outcome = env.run(model = branching(), cachedOutputs = mapOf("A" to cached(value = "cached-A")), target = "C")

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("B"))
    }
  }

  @Test
  fun `a node downstream of the target without output is not requested and never dispatched`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A→B→C→D, When the target is C
      val outcome = env.run(
        model = chain(),
        cachedOutputs = mapOf("A" to cached(value = "A"), "B" to cached(value = "B")),
        target = "C"
      )

      // Then D is not requested, has no output and was never dispatched
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = NodeStatus.NOT_REQUESTED, actual = env.lastStatuses()["D"])
      assertFalse(actual = outcome.outputs!!.containsKey(key = "D"))
      assertFalse(actual = env.fakeNodeActivity.invokedNodeIds.contains(element = "D"))
    }
  }

  @Test
  fun `a target that already has an output is rejected before anything is dispatched`() {
    PartialWorkflowEnv.create().use { env ->
      val outcome = env.run(model = chain(), cachedOutputs = mapOf("C" to cached(value = "old-C")), target = "C")

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("C"))
    }
  }

  @Test
  fun `an output downstream of the target is rejected and the message names that node`() {
    PartialWorkflowEnv.create().use { env ->
      val outcome = env.run(model = chain(), cachedOutputs = mapOf("D" to cached(value = "old-D")), target = "C")

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("C", "D"))
    }
  }

  @Test
  fun `a cached unrelated node is not re-run, keeps its output in the result and its descendants are not requested`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A→B→C (target) and A→X→Y with X cached
      val model = LoopWorkflowBuilder()
        .source(id = "A").step(id = "B").step(id = "C").step(id = "X").step(id = "Y")
        .edge(from = "A", to = "B").edge(from = "B", to = "C").edge(from = "A", to = "X").edge(from = "X", to = "Y")
        .build()
      val outcome = env.run(
        model = model,
        cachedOutputs = mapOf(
          "A" to cached(value = "cached-A"),
          "B" to cached(value = "cached-B"),
          "X" to cached(value = "cached-X")
        ),
        target = "C"
      )

      // Then X and Y are not requested, X was not dispatched and its output is still in the result
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("C"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = NodeStatus.NOT_REQUESTED, actual = env.lastStatuses()["X"])
      assertEquals(expected = NodeStatus.NOT_REQUESTED, actual = env.lastStatuses()["Y"])
      assertEquals(expected = data(value = "cached-X"), actual = outcome.outputs!!.getValue(key = "X")["out"])
    }
  }

  @Test
  fun `a cached output for an id that is not a node is rejected`() {
    PartialWorkflowEnv.create().use { env ->
      val outcome = env.run(model = chain(), cachedOutputs = mapOf("ghost" to cached(value = "x")), target = "C")

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("ghost"))
    }
  }

  /** Reads the `Continuum:ExecutionStatus` values the run upserted, in order. */
  private fun PartialWorkflowEnv.executionStatusUpserts(workflowId: String): List<String> =
    client.fetchHistory(workflowId).history.eventsList
      .filter { event -> event.eventType == EventType.EVENT_TYPE_UPSERT_WORKFLOW_SEARCH_ATTRIBUTES }
      .map { event ->
        event.upsertWorkflowSearchAttributesEventAttributes.searchAttributes
          .getIndexedFieldsOrThrow("Continuum:ExecutionStatus").data.toStringUtf8().trim()
      }

  @Test
  fun `a rejected request marks the execution status attribute FAILED and nothing else`() {
    PartialWorkflowEnv.create().use { env ->
      // Given a request that is rejected (the target already has an output)
      val started = env.startPartial(
        model = chain().also { model -> env.defaultOutputsFor(model = model) },
        cachedOutputs = mapOf("A" to cached(value = "a"), "B" to cached(value = "b")),
        targetNodeId = "B"
      )
      assertFailsWith<ExecutionException>(block = { started.result.get(15, TimeUnit.SECONDS) })

      // Then the only upsert is FAILED, so a run list never shows the rejected run as UNKNOWN
      assertEquals(
        expected = listOf(ExecutionStatus.WORKFLOW_EXECUTION_FAILED.value.toString()),
        actual = env.executionStatusUpserts(workflowId = started.workflowId)
      )
    }
  }

  @Test
  fun `a cached node whose ancestor has no output is rejected naming both before anything is dispatched`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A→B→C→D with only B cached (A, its ancestor, is not), When the target is D
      val outcome = env.run(model = chain(), cachedOutputs = mapOf("B" to cached(value = "b")), target = "D")

      // Then the request is rejected naming the missing ancestors A and C
      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("A", "C"))
    }
  }

  @Test
  fun `a cached node in a loop whose outside ancestor has no output is rejected`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      // Given a loop member cached while A, which feeds the loop, is not, When the target is Z
      val outcome = env.run(model = loopChain(), cachedOutputs = mapOf("m1" to cached(value = "old-m1")), target = "Z")

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("A"))
    }
  }

  @Test
  fun `an unknown target fails at once and dispatches nothing`() {
    PartialWorkflowEnv.create().use { env ->
      val outcome = env.run(model = chain(), cachedOutputs = emptyMap(), target = "nope")

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("nope"))
    }
  }

  @Test
  fun `a failed cached ancestor is rejected before the target is dispatched`() {
    PartialWorkflowEnv.create().use { env ->
      // Given B has a failed cached result
      val failedB = mapOf(
        "\$error" to PortData(status = PortDataStatus.FAILED, contentType = "text/plain", tableSpec = emptyList(), data = "boom")
      )

      val outcome = env.run(
        model = branching(),
        cachedOutputs = mapOf("A" to cached(value = "cached-A"), "B" to failedB),
        target = "C"
      )

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("B"))
    }
  }

  @Test
  fun `the run is at 100 percent when it ends although most nodes were not requested`() {
    PartialWorkflowEnv.create().use { env ->
      env.run(model = branching(), cachedOutputs = mapOf("A" to cached(value = "A")), target = "B")

      assertEquals(expected = 100, actual = env.events.last().data.progressPercentage)
    }
  }

  @Test
  fun `the execution status attribute goes from started to completed for an accepted request`() {
    PartialWorkflowEnv.create().use { env ->
      // Given an accepted partial run
      val started = env.startPartial(
        model = chain().also { model -> env.defaultOutputsFor(model = model) },
        cachedOutputs = mapOf("A" to cached(value = "cached-A")),
        targetNodeId = "B"
      )
      started.result.get(15, TimeUnit.SECONDS)

      // When the search attribute upserts are read from the history
      val upserts = env.client.fetchHistory(started.workflowId).history.eventsList
        .filter { event -> event.eventType == EventType.EVENT_TYPE_UPSERT_WORKFLOW_SEARCH_ATTRIBUTES }
        .map { event ->
          event.upsertWorkflowSearchAttributesEventAttributes.searchAttributes
            .getIndexedFieldsOrThrow("Continuum:ExecutionStatus").data.toStringUtf8().trim()
        }

      // Then it was set to STARTED first and COMPLETED last
      assertEquals(
        expected = listOf(
          ExecutionStatus.WORKFLOW_EXECUTION_STARTED.value.toString(),
          ExecutionStatus.WORKFLOW_EXECUTION_COMPLETED.value.toString()
        ),
        actual = upserts
      )
    }
  }

  @Test
  fun `a target inside a loop with an output anywhere in that loop is rejected`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      val outcome = env.run(model = loopChain(), cachedOutputs = mapOf("A" to cached(value = "cached-A"), "m1" to cached(value = "old-m1")), target = "m2")

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("m2", "m1"))
    }
  }

  @Test
  fun `a loop downstream of the target with an output is rejected`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      val outcome = env.run(model = loopChain(), cachedOutputs = mapOf("m2" to cached(value = "old-m2")), target = "A")

      assertRejected(env = env, outcome = outcome, namedNodes = arrayOf("A", "m2"))
    }
  }

  @Test
  fun `a target inside a loop without outputs runs the whole enclosing loop and nothing after it`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      val outcome = env.run(model = loopChain(), cachedOutputs = mapOf("A" to cached(value = "cached-A")), target = "m1")

      // Then both loop members ran (the loop is the unit), A was reused, and Z did not run
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("m1", "m2"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = NodeStatus.NOT_REQUESTED, actual = env.lastStatuses()["Z"])
    }
  }

  @Test
  fun `a required loop re-runs fully and its stale cached outputs are replaced`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      // Given A and a stale m1 cached, and the target Z after the loop
      val outcome = env.run(
        model = loopChain(),
        cachedOutputs = mapOf("A" to cached(value = "cached-A"), "m1" to cached(value = "stale-m1")),
        target = "Z"
      )

      // Then A is reused, the loop members and Z ran, and m1's output is the fresh one
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("m1", "m2", "Z"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = data(value = "m1"), actual = outcome.outputs!!.getValue(key = "m1")["out"])
    }
  }

  @Test
  fun `a loop that is not required never starts even though its input is delivered`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      // Given A→B (target) and A→loop L { m1 }: A's output feeds the loop, but the loop is not needed
      val model = LoopWorkflowBuilder()
        .source(id = "A").step(id = "B").loop(id = "L").step(id = "m1", parent = "L")
        .edge(from = "A", to = "B").edge(from = "A", to = "m1")
        .build()
      val outcome = env.run(model = model, cachedOutputs = mapOf("A" to cached(value = "cached-A")), target = "B")

      // Then the loop and its member are not requested and nothing of the loop was dispatched
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("B"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = NodeStatus.NOT_REQUESTED, actual = env.lastStatuses()["L"])
      assertEquals(expected = NodeStatus.NOT_REQUESTED, actual = env.lastStatuses()["m1"])
    }
  }
}
