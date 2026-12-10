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
import org.projectcontinuum.core.commons.protocol.progress.NodeProgress
import org.projectcontinuum.core.commons.protocol.progress.StageStatus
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
@Suppress("LargeClass")
class PartialWorkflowTest {

  private fun data(value: String): PortData = PortData(status = PortDataStatus.SUCCESS, contentType = "text/plain", tableSpec = emptyList(), data = value)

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
    target: String,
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
        message = "message names $nodeId: ${failure.originalMessage}",
      )
    }
    // Nothing was dispatched, resolved or published
    assertTrue(actual = env.fakeNodeActivity.invokedNodeIds.isEmpty())
    assertTrue(actual = env.fakeInitializeActivity.requestedNodeIds.isEmpty())
    assertTrue(actual = env.events.isEmpty())
  }

  @Test
  fun `a target whose ancestors are not cached runs them in order and leaves the other branch out`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A→B→C and A→D with nothing cached, When the target is C
      val outcome = env.run(model = branching(), cachedOutputs = emptyMap(), target = "C")

      // Then A, B and C run in dependency order, D is never dispatched and stays NOT_REQUESTED
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("A", "B", "C"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = NodeStatus.NOT_REQUESTED, actual = env.lastStatuses()["D"])
      assertEquals(expected = NodeStatus.SUCCESS, actual = env.lastStatuses()["C"])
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
        target = "C",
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
  fun `a missing cached ancestor runs while its cached parent is reused`() {
    PartialWorkflowEnv.create().use { env ->
      val outcome = env.run(model = branching(), cachedOutputs = mapOf("A" to cached(value = "cached-A")), target = "C")

      // Then B and C run, receiving A's cached data; A is not re-run
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("B", "C"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = data(value = "cached-A"), actual = env.fakeNodeActivity.receivedInputs.getValue(key = "B")["in"])
    }
  }

  @Test
  fun `a node downstream of the target without output is not requested and never dispatched`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A→B→C→D, When the target is C
      val outcome = env.run(
        model = chain(),
        cachedOutputs = mapOf("A" to cached(value = "A"), "B" to cached(value = "B")),
        target = "C",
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
          "X" to cached(value = "cached-X"),
        ),
        target = "C",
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
  private fun PartialWorkflowEnv.executionStatusUpserts(workflowId: String): List<String> = client.fetchHistory(workflowId).history.eventsList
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
        targetNodeId = "B",
      )
      assertFailsWith<ExecutionException>(block = { started.result.get(15, TimeUnit.SECONDS) })

      // Then the only upsert is FAILED, so a run list never shows the rejected run as UNKNOWN
      assertEquals(
        expected = listOf(ExecutionStatus.WORKFLOW_EXECUTION_FAILED.value.toString()),
        actual = env.executionStatusUpserts(workflowId = started.workflowId),
      )
    }
  }

  @Test
  fun `a cached node whose own ancestor is not cached is rejected before anything runs`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A→B→C→D with only B cached (its parent A is missing), When the target is D
      val outcome = env.run(model = chain(), cachedOutputs = mapOf("B" to cached(value = "b")), target = "D")

      // Then the inconsistent cache is rejected naming B and A, and nothing is dispatched
      assertRejected(env = env, outcome = outcome, "B", "A")
    }
  }

  @Test
  fun `cached nodes whose ancestors are cached are reused and only the rest runs`() {
    PartialWorkflowEnv.create().use { env ->
      val outcome = env.run(
        model = chain(),
        cachedOutputs = mapOf("A" to cached(value = "a"), "B" to cached(value = "b")),
        target = "D",
      )

      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("C", "D"), actual = env.fakeNodeActivity.invokedNodeIds)
    }
  }

  @Test
  fun `a cached ancestor without the needed source port runs again`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A cached with only an unrelated port, When the target is B
      val outcome = env.run(
        model = chain(),
        cachedOutputs = mapOf("A" to mapOf("other" to data(value = "stale"))),
        target = "B",
      )

      // Then A runs again and its fresh output reaches B
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("A", "B"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = data(value = "A"), actual = outcome.outputs!!.getValue(key = "A")["out"])
    }
  }

  @Test
  fun `a cached loop member whose outside ancestor is not cached is rejected`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      val outcome = env.run(model = loopChain(), cachedOutputs = mapOf("m1" to cached(value = "old-m1")), target = "Z")

      // Then the loop's missing outside ancestor A is named and nothing runs
      assertRejected(env = env, outcome = outcome, "m1", "A")
    }
  }

  @Test
  fun `a cached node below a required loop is rejected because the loop runs again`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      // Given A → loop L { m1 → m2 } → N → Z with A, m2 and N cached, and Z as target (so L is required and re-runs)
      val model = LoopWorkflowBuilder()
        .source(id = "A").loop(id = "L").step(id = "m1", parent = "L").step(id = "m2", parent = "L")
        .step(id = "N").step(id = "Z")
        .edge(from = "A", to = "m1").edge(from = "m1", to = "m2").edge(from = "m2", to = "N").edge(from = "N", to = "Z")
        .build()
      val outcome = env.run(
        model = model,
        cachedOutputs = mapOf("A" to cached(value = "a"), "m2" to cached(value = "m2"), "N" to cached(value = "n")),
        target = "Z",
      )

      // Then the run ends INVALID_PARTIAL_REQUEST naming N and the loop, and nothing is dispatched
      assertRejected(env = env, outcome = outcome, "N", "L")
      assertTrue(actual = outcome.failure!!.originalMessage.contains(other = "run again"))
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
        "\$error" to PortData(status = PortDataStatus.FAILED, contentType = "text/plain", tableSpec = emptyList(), data = "boom"),
      )

      val outcome = env.run(
        model = branching(),
        cachedOutputs = mapOf("A" to cached(value = "cached-A"), "B" to failedB),
        target = "C",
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
        targetNodeId = "B",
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
          ExecutionStatus.WORKFLOW_EXECUTION_COMPLETED.value.toString(),
        ),
        actual = upserts,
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
        target = "Z",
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

  @Test
  fun `a fully cached required loop is reused so only the node after it runs and receives its cached data`() {
    val evaluator = ScriptedLoopConditionEvaluator()
    PartialWorkflowEnv.create(loopEvaluator = evaluator).use { env ->
      // Given A and both members cached (no entry for the loop node, as the editor sends it), target Z after the loop
      val outcome = env.run(
        model = loopChain(),
        cachedOutputs = mapOf(
          "A" to cached(value = "cached-A"),
          "m1" to cached(value = "cached-m1"),
          "m2" to cached(value = "cached-m2"),
        ),
        target = "Z",
      )

      // Then only Z was dispatched, with the cached output of the last loop member
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("Z"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = data(value = "cached-m2"), actual = env.fakeNodeActivity.receivedInputs.getValue(key = "Z")["in"])
      // And the loop and its members show SUCCESS with the cached outputs kept
      listOf("L", "m1", "m2").forEach { nodeId ->
        assertEquals(expected = NodeStatus.SUCCESS, actual = env.lastStatuses()[nodeId])
      }
      assertEquals(expected = data(value = "cached-m1"), actual = outcome.outputs!!.getValue(key = "m1")["out"])
      // And the loop never started: its condition was never even compiled, so it ran no iteration
      assertEquals(expected = emptyList(), actual = evaluator.compiledTexts)
    }
  }

  @Test
  fun `a fully cached nested loop is reused with its inner loop and feeds the node after it`() {
    val evaluator = ScriptedLoopConditionEvaluator()
    PartialWorkflowEnv.create(loopEvaluator = evaluator).use { env ->
      // Given A → L { m1, N { n1 } } → Z with A and the two work members cached, no loop node entries
      val model = LoopWorkflowBuilder()
        .source(id = "A").loop(id = "L").step(id = "m1", parent = "L").loop(id = "N", parent = "L")
        .step(id = "n1", parent = "N").step(id = "Z")
        .edge(from = "A", to = "m1").edge(from = "m1", to = "n1").edge(from = "n1", to = "Z")
        .build()
      val cachedOutputs = listOf("A", "m1", "n1").associateWith { nodeId -> cached(value = "cached-$nodeId") }
      val outcome = env.run(model = model, cachedOutputs = cachedOutputs, target = "Z")

      // Then only Z ran, fed by the inner loop's cached member
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("Z"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = data(value = "cached-n1"), actual = env.fakeNodeActivity.receivedInputs.getValue(key = "Z")["in"])
      assertEquals(expected = emptyList(), actual = evaluator.compiledTexts)
    }
  }

  @Test
  fun `a required loop with a member that is not cached runs fully and drops the cached members`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      // Given A and only the member m1 cached
      val outcome = env.run(
        model = loopChain(),
        cachedOutputs = mapOf("A" to cached(value = "cached-A"), "m1" to cached(value = "stale-m1")),
        target = "Z",
      )

      // Then the loop runs again with fresh outputs
      assertEquals(expected = null, actual = outcome.failure)
      assertEquals(expected = listOf("m1", "m2", "Z"), actual = env.fakeNodeActivity.invokedNodeIds)
      assertEquals(expected = data(value = "m2"), actual = outcome.outputs!!.getValue(key = "m2")["out"])
    }
  }

  @Test
  fun `a fully cached loop whose provider lacks the needed port is rejected before anything runs`() {
    PartialWorkflowEnv.create(loopEvaluator = ScriptedLoopConditionEvaluator()).use { env ->
      // Given the loop fully cached but A cached under an unrelated port only
      val outcome = env.run(
        model = loopChain(),
        cachedOutputs = mapOf(
          "A" to mapOf("other" to data(value = "cached-A")),
          "L" to cached(value = "cached-L"),
          "m1" to cached(value = "stale-m1"),
          "m2" to cached(value = "stale-m2"),
        ),
        target = "Z",
      )

      // Then the cached loop nodes read data that is no longer cached, so the request is rejected and nothing runs
      assertRejected(env = env, outcome = outcome, "L", "m1", "m2", "A")
    }
  }

  /** The multi-stage progress a node reported when it originally ran, as the editor keeps it on the node. */
  private fun finishedProgress(message: String) = NodeProgress(
    progressPercentage = 100,
    message = message,
    stageStatus = mapOf("Download inputs" to StageStatus.COMPLETED, "Execute" to StageStatus.COMPLETED),
    totalDurationMs = 4100,
  )

  @Test
  fun `a reused node and an unrelated cached node keep the progress they were submitted with`() {
    PartialWorkflowEnv.create().use { env ->
      // Given A→B→C and A→D where A and B are reused, D is cached but unrelated, and each carries its old progress
      val model = branching()
      listOf("A", "B", "D").forEach { id ->
        model.nodes.first { node -> node.id == id }.data.nodeProgress = finishedProgress(message = "was $id")
      }
      val outcome = env.run(
        model = model,
        cachedOutputs = mapOf(
          "A" to cached(value = "cached-A"),
          "B" to cached(value = "cached-B"),
          "D" to cached(value = "cached-D"),
        ),
        target = "C",
      )

      // Then the first and the last published state both show the stages and messages the nodes had
      assertEquals(expected = null, actual = outcome.failure)
      listOf(env.events.first(), env.events.last()).forEach { event ->
        val nodes = event.data.workflow.nodes.associateBy { node -> node.id }
        listOf("A", "B", "D").forEach { id ->
          assertEquals(expected = finishedProgress(message = "was $id"), actual = nodes.getValue(key = id).data.nodeProgress)
        }
      }
    }
  }

  @Test
  fun `a submitted progress is dropped for a node that runs and for a node that never ran`() {
    PartialWorkflowEnv.create().use { env ->
      // Given C (the target, runs) and D (not requested, no cached output) arrive with a finished progress each
      val model = branching()
      listOf("C", "D").forEach { id ->
        model.nodes.first { node -> node.id == id }.data.nodeProgress = finishedProgress(message = "forged $id")
      }
      val outcome = env.run(
        model = model,
        cachedOutputs = mapOf("A" to cached(value = "cached-A"), "B" to cached(value = "cached-B")),
        target = "C",
      )

      // Then the very first published state carries no progress for either, and D never gets one
      assertEquals(expected = null, actual = outcome.failure)
      val first = env.events.first().data.workflow.nodes.associateBy { node -> node.id }
      assertEquals(expected = null, actual = first.getValue(key = "C").data.nodeProgress)
      assertEquals(expected = null, actual = first.getValue(key = "D").data.nodeProgress)
      val last = env.events.last().data.workflow.nodes.associateBy { node -> node.id }
      assertEquals(expected = null, actual = last.getValue(key = "D").data.nodeProgress)
      // And C ends with what it reported itself, not the forged value
      assertTrue(actual = last.getValue(key = "C").data.nodeProgress?.message != "forged C")
    }
  }
}
