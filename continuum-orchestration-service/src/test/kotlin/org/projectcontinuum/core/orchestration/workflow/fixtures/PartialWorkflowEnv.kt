package org.projectcontinuum.core.orchestration.workflow.fixtures

import io.temporal.api.enums.v1.IndexedValueType
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowClientOptions
import io.temporal.client.WorkflowOptions
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.commons.constant.TaskQueues
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.WorkflowUpdateEvent
import org.projectcontinuum.core.commons.validation.loop.LoopConditionEvaluator
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.projectcontinuum.core.commons.workflow.IPartialWorkflow
import org.projectcontinuum.core.orchestration.config.TemporalPayloadMapperFactory
import org.projectcontinuum.core.orchestration.utils.StatusHelper
import org.projectcontinuum.core.orchestration.workflow.ContinuumWorkflow
import org.projectcontinuum.core.orchestration.workflow.PartialWorkflow
import org.projectcontinuum.core.orchestration.workflow.loop.ConditionEvaluationRunner
import org.projectcontinuum.core.orchestration.workflow.loop.LoopConditionEvaluators
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.messaging.Message
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A Temporal test environment with both workflow implementations ([ContinuumWorkflow] and [PartialWorkflow]) for
 * `IContinuumWorkflow` and `IPartialWorkflow` registered on one worker's workflow task queue, as in production, plus
 * the fake node and initialize activities.
 *
 * Use it from tests of the partial workflow and of the registration of the two types; [fakeNodeActivity] records
 * what was dispatched and with which inputs.
 */
class PartialWorkflowEnv private constructor(
  private val testEnv: TestWorkflowEnvironment,
  val client: WorkflowClient,
  val fakeNodeActivity: FakeContinuumNodeActivity,
  val fakeInitializeActivity: FakeInitializeActivity,
  val events: MutableList<WorkflowUpdateEvent>,
) : Closeable {

  companion object {
    private const val ACTIVITY_TASK_QUEUE = "TEST_PARTIAL_NODE_ACTIVITY_TASK_QUEUE"

    /** Builds and starts the environment; the caller closes it (use `use { }`). */
    fun create(loopEvaluator: LoopConditionEvaluator? = null): PartialWorkflowEnv {
      // Loop conditions are evaluated by a process-wide evaluator; tests with a loop that runs install a scripted one
      loopEvaluator?.let { evaluator ->
        LoopConditionEvaluators.install(evaluator = evaluator, runner = ConditionEvaluationRunner.DIRECT)
      }

      // Same JSON mapping the platform uses for workflow payloads, built explicitly so it matches production.
      val mapper = TemporalPayloadMapperFactory.createPayloadMapper()
      val dataConverter = DefaultDataConverter.newDefaultInstance()
        .withPayloadConverterOverrides(JacksonJsonPayloadConverter(mapper))

      val testEnv = TestWorkflowEnvironment.newInstance(
        TestEnvironmentOptions.newBuilder()
          .setWorkflowClientOptions(WorkflowClientOptions.newBuilder().setDataConverter(dataConverter).build())
          .registerSearchAttribute("Continuum:ExecutionStatus", IndexedValueType.INDEXED_VALUE_TYPE_INT)
          .registerSearchAttribute("Continuum:WorkflowFileName", IndexedValueType.INDEXED_VALUE_TYPE_KEYWORD)
          .build(),
      )

      // Both workflow types on the same worker: a type-name collision would fail right here
      testEnv.newWorker(TaskQueues.WORKFLOW_TASK_QUEUE)
        .registerWorkflowImplementationTypes(ContinuumWorkflow::class.java, PartialWorkflow::class.java)

      val fakeNodeActivity = FakeContinuumNodeActivity()
      testEnv.newWorker(ACTIVITY_TASK_QUEUE).registerActivitiesImplementations(fakeNodeActivity)
      val fakeInitializeActivity = FakeInitializeActivity(taskQueueForAllNodes = ACTIVITY_TASK_QUEUE)
      testEnv.newWorker(TaskQueues.ACTIVITY_TASK_QUEUE_INITIALIZE).registerActivitiesImplementations(fakeInitializeActivity)

      testEnv.start()

      // Capture every published status event, copied at send time because later passes mutate the live model
      val events = CopyOnWriteArrayList<WorkflowUpdateEvent>()
      val bridge = mock<StreamBridge>()
      whenever(methodCall = bridge.send(any<String>(), any<Any>())).thenAnswer { invocation ->
        val liveEvent = invocation.getArgument<Message<*>>(1).payload as WorkflowUpdateEvent
        events.add(
          WorkflowFixtures.objectMapper.readValue(
            WorkflowFixtures.objectMapper.writeValueAsString(liveEvent),
            WorkflowUpdateEvent::class.java,
          ),
        )
        true
      }
      StatusHelper(streamBridge = bridge).postConstruct()

      return PartialWorkflowEnv(
        testEnv = testEnv,
        client = testEnv.workflowClient,
        fakeNodeActivity = fakeNodeActivity,
        fakeInitializeActivity = fakeInitializeActivity,
        events = events,
      )
    }
  }

  /** A started run: its stub (query and signals) and the future of its result. */
  class Started<T>(
    val workflowId: String,
    val stub: T,
    val result: CompletableFuture<Map<String, Map<String, PortData>>>,
  )

  /** Starts a partial run of [model] with [cachedOutputs] aimed at [targetNodeId]. */
  fun startPartial(
    model: ContinuumWorkflowModel,
    cachedOutputs: Map<String, Map<String, PortData>>,
    targetNodeId: String,
  ): Started<IPartialWorkflow> {
    val workflowId = "partial-${UUID.randomUUID()}"
    val stub = client.newWorkflowStub(
      IPartialWorkflow::class.java,
      WorkflowOptions.newBuilder().setWorkflowId(workflowId).setTaskQueue(TaskQueues.WORKFLOW_TASK_QUEUE).build(),
    )
    val result = WorkflowClient.execute(stub::runPartial, model, cachedOutputs, targetNodeId)
    return Started(workflowId = workflowId, stub = stub, result = result)
  }

  /** Starts an ordinary run of [model]. */
  fun startFull(model: ContinuumWorkflowModel): Started<IContinuumWorkflow> {
    val workflowId = "full-${UUID.randomUUID()}"
    val stub = client.newWorkflowStub(
      IContinuumWorkflow::class.java,
      WorkflowOptions.newBuilder().setWorkflowId(workflowId).setTaskQueue(TaskQueues.WORKFLOW_TASK_QUEUE).build(),
    )
    val result = WorkflowClient.execute(stub::start, model)
    return Started(workflowId = workflowId, stub = stub, result = result)
  }

  /** The status of every node in the last published event, by node id. */
  fun lastStatuses(): Map<String, ContinuumWorkflowModel.NodeStatus?> = events.last().data.workflow.nodes.associate { node -> node.id to node.data.status }

  override fun close() {
    testEnv.close()
    StatusHelper.reset()
    LoopConditionEvaluators.reset()
  }
}
