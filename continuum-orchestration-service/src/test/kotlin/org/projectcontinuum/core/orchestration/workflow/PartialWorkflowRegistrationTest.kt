package org.projectcontinuum.core.orchestration.workflow

import io.temporal.api.enums.v1.EventType
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.protocol.progress.ContinuumNodeActivitySignal
import org.projectcontinuum.core.commons.protocol.progress.NodeProgress
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.projectcontinuum.core.orchestration.workflow.fixtures.PartialWorkflowEnv
import org.projectcontinuum.core.orchestration.workflow.fixtures.WorkflowFixtures
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The ordinary and partial workflow interfaces must register under their own interface names on one worker, while the
 * shared query and signals continue to work against a partial run addressed by workflow id.
 */
class PartialWorkflowRegistrationTest {

  private fun samplePortData(value: String): PortData =
    PortData(status = PortDataStatus.SUCCESS, contentType = "text/plain", tableSpec = emptyList(), data = value)

  private fun awaitInvoked(env: PartialWorkflowEnv, nodeId: String) {
    val deadline = System.currentTimeMillis() + 5000
    while (!env.fakeNodeActivity.invokedNodeIds.contains(element = nodeId)) {
      if (System.currentTimeMillis() > deadline) error(message = "Timed out waiting for node $nodeId to be invoked")
      Thread.sleep(10)
    }
  }

  /**
   * Reads the workflow type Temporal recorded when this run started.
   *
   * @param env the running test environment that owns the workflow history
   * @param workflowId the id of the execution whose registered type is being checked
   * @return the interface-derived Temporal workflow type name
   */
  private fun temporalWorkflowType(env: PartialWorkflowEnv, workflowId: String): String =
    env.client.fetchHistory(workflowId).history.eventsList
      .first(predicate = { event -> event.eventType == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_STARTED })
      .workflowExecutionStartedEventAttributes.workflowType.name

  @Test
  fun `both interface-named workflow types register on one worker and each runs to completion`() {
    // Given: one worker registers both implementations, so a naming collision fails when the environment starts
    PartialWorkflowEnv.create().use { env ->
      listOf("A", "B", "C").forEach { id ->
        env.fakeNodeActivity.successOutputs[id] = mapOf("out-1" to samplePortData(value = id))
      }
      val model = WorkflowFixtures.loadWorkflow(classpathResource = "/test-workflows/linear-3node.cwf.json")

      // When: one ordinary and one partial run are started
      val full = env.startFull(model = model)
      val partial = env.startPartial(
        model = WorkflowFixtures.loadWorkflow(classpathResource = "/test-workflows/linear-3node.cwf.json"),
        cachedOutputs = mapOf(
          "A" to mapOf("out-1" to samplePortData(value = "cached-A")),
          "B" to mapOf("out-1" to samplePortData(value = "cached-B"))
        ),
        targetNodeId = "C"
      )

      // Then: both runs complete with every node output and Temporal records each interface's simple name
      assertEquals(expected = setOf("A", "B", "C"), actual = full.result.get(10, TimeUnit.SECONDS).keys)
      assertEquals(expected = setOf("A", "B", "C"), actual = partial.result.get(10, TimeUnit.SECONDS).keys)
      assertEquals(expected = "IContinuumWorkflow", actual = temporalWorkflowType(env = env, workflowId = full.workflowId))
      assertEquals(expected = "IPartialWorkflow", actual = temporalWorkflowType(env = env, workflowId = partial.workflowId))
    }
  }

  @Test
  fun `a partial run seeded with all ancestor outputs answers the snapshot query and reuses them`() {
    PartialWorkflowEnv.create().use { env ->
      // Given: A is cached, B blocks as the target so the run stays open
      val cachedA = mapOf("out-1" to samplePortData(value = "cached-A"))
      env.fakeNodeActivity.successOutputs["B"] = mapOf("out-1" to samplePortData(value = "B"))
      val latch = CountDownLatch(1)
      env.fakeNodeActivity.blockUntil["B"] = latch
      val model = WorkflowFixtures.loadWorkflow(classpathResource = "/test-workflows/linear-3node.cwf.json")

      // When: the partial run is mid-flight and the snapshot is queried
      val partial = env.startPartial(model = model, cachedOutputs = mapOf("A" to cachedA), targetNodeId = "B")
      awaitInvoked(env = env, nodeId = "B")
      val midSnapshot = partial.stub.getWorkflowSnapshot()

      // Then: the cached output is visible, the unfinished target is not, and A was never dispatched
      assertEquals(expected = cachedA, actual = midSnapshot.nodeToOutputsMap["A"])
      assertFalse(actual = midSnapshot.nodeToOutputsMap.containsKey(key = "B"))
      assertFalse(actual = env.fakeNodeActivity.invokedNodeIds.contains(element = "A"))

      latch.countDown()
      assertTrue(actual = partial.result.get(10, TimeUnit.SECONDS).containsKey(key = "B"))
    }
  }

  @Test
  fun `progress and cancel signals reach a partial run through the ordinary workflow stub`() {
    PartialWorkflowEnv.create().use { env ->
      // Given: a partial run parked on root target A
      env.fakeNodeActivity.successOutputs["A"] = mapOf("out-1" to samplePortData(value = "A"))
      val latch = CountDownLatch(1)
      env.fakeNodeActivity.blockUntil["A"] = latch
      val model = WorkflowFixtures.loadWorkflow(classpathResource = "/test-workflows/linear-3node.cwf.json")
      val partial = env.startPartial(model = model, cachedOutputs = emptyMap(), targetNodeId = "A")
      awaitInvoked(env = env, nodeId = "A")

      // When: the API server and a worker signal it by workflow id, with the stub type they actually use
      val signalStub = env.client.newWorkflowStub(IContinuumWorkflow::class.java, partial.workflowId)
      signalStub.updateNodeProgressSignal(
        continuumNodeActivitySignal = ContinuumNodeActivitySignal(
          nodeId = "A",
          nodeProgress = NodeProgress(progressPercentage = 50),
          nodeStatus = ContinuumWorkflowModel.NodeStatus.BUSY
        )
      )
      signalStub.notifyCancelling(reason = "test cancel")
      latch.countDown()

      // Then: the signals are accepted and the run still completes (the notice only pins the published status)
      assertTrue(actual = partial.result.get(10, TimeUnit.SECONDS).containsKey(key = "A"))
    }
  }
}
