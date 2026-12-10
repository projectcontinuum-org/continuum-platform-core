package org.projectcontinuum.core.orchestration.workflow.fixtures

import io.temporal.activity.Activity
import io.temporal.api.enums.v1.EventType
import io.temporal.client.WorkflowClient
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity.NodeActivityOutput
import org.projectcontinuum.core.commons.exception.PropertiesValidationException
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.protocol.progress.ContinuumNodeActivitySignal
import org.projectcontinuum.core.commons.protocol.progress.NodeProgress
import org.projectcontinuum.core.commons.utils.DefaultFlowVariables
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.utils.ValidationHelper
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Configurable fake [IContinuumNodeActivity] for driving [ContinuumWorkflow][org.projectcontinuum.core.orchestration.workflow.ContinuumWorkflow]
 * tests without any real node business logic.
 *
 * Configured per-test via [successOutputs], [errorOutputs], [blockUntil], and exception-throwing maps before starting a workflow.
 */
@Suppress("LargeClass")
class FakeContinuumNodeActivity : IContinuumNodeActivity {

  /** Outputs to return for a successful node run, keyed by [ContinuumWorkflowModel.Node.id]. */
  val successOutputs: MutableMap<String, Map<String, PortData>> = ConcurrentHashMap()

  /** Outputs containing the `$error` port to return instead of success, keyed by [ContinuumWorkflowModel.Node.id]. */
  val errorOutputs: MutableMap<String, Map<String, PortData>> = ConcurrentHashMap()

  /** If present for a graph node id, run() blocks (bounded) on this latch before returning. */
  val blockUntil: MutableMap<String, CountDownLatch> = ConcurrentHashMap()

  /** Graph node ids this fake was invoked for, in call order. */
  val invokedNodeIds: MutableList<String> = Collections.synchronizedList(mutableListOf())

  /** Throw this exception on every invocation for the given node ID. */
  val alwaysThrow: MutableMap<String, Exception> = ConcurrentHashMap()

  /** Function to determine if exception should be thrown, invoked before processing. */
  val throwOnAttempt: MutableMap<String, () -> Unit> = ConcurrentHashMap()

  /** Immediate exception to throw (for testing non-retryable scenarios). */
  val throwOnInvoke: MutableMap<String, () -> Unit> = ConcurrentHashMap()

  /** Track attempt count per node. */
  val attemptCount: MutableMap<String, AtomicInteger> = ConcurrentHashMap()

  /**
   * When set, nodes are checked like the real worker does (`ProcessNodeModel.run` → `ValidationHelper`): a node whose
   * properties violate the schema in this map (keyed by `data.nodeModel`) returns the `$error` output the worker
   * produces for a non-retriable `NodeRuntimeException`, instead of running.
   */
  val registeredSchemas: MutableMap<String, Map<String, Any>> = ConcurrentHashMap()

  /** The node the orchestrator sent, keyed by graph node id (last attempt wins). */
  val receivedNodes: MutableMap<String, ContinuumWorkflowModel.Node> = ConcurrentHashMap()

  /** Inputs of every run of a node, in call order, keyed by graph node id. */
  val receivedInputsByInvocation: MutableMap<String, MutableList<Map<String, PortData>>> = ConcurrentHashMap()

  /** Inputs the orchestrator sent, keyed by graph node id (last attempt wins). */
  val receivedInputs: MutableMap<String, Map<String, PortData>> = ConcurrentHashMap()

  /**
   * Flow variables a node sets, keyed by graph node id. Like the real worker, the fake returns only these under
   * `$variable` (never the inherited ones it received) and omits the key when there are none.
   */
  val flowVariablesToSet: MutableMap<String, Map<String, Any>> = ConcurrentHashMap()

  /**
   * Flow variables per invocation, keyed by graph node id: the n-th run of a node (1-based, counted by
   * [invocationCount]) sets entry n-1; runs past the end of the list set the last entry. Takes precedence over
   * [flowVariablesToSet]. Loop tests use it to change what a member sets from one iteration to the next.
   */
  val flowVariablesByInvocation: MutableMap<String, List<Map<String, Any>>> = ConcurrentHashMap()

  /** The run (1-based) in which a node returns an `$error` output instead of succeeding, keyed by graph node id. */
  val errorOnInvocation: MutableMap<String, Int> = ConcurrentHashMap()

  /** How often each node has been run (activity retries not counted twice: one count per call of [run]). */
  val invocationCount: MutableMap<String, AtomicInteger> = ConcurrentHashMap()

  /**
   * When true, every returned output also carries the [DefaultFlowVariables] the real worker exports for each run,
   * built with the same names (`<nodeType>_<nodeId>.executionStatus`, ...), on success and on `$error` alike.
   * Off by default so the merge-rule tests can assert exact maps.
   */
  @Volatile
  var emitDefaultFlowVariables: Boolean = false

  /** Rows per output port reported in `outputCount` when [emitDefaultFlowVariables] is on; unset ports report 0. */
  val outputRowCounts: MutableMap<String, Map<String, Long>> = ConcurrentHashMap()

  /**
   * When true, a run returns only after the workflow has processed its BUSY progress signal (a workflow task completed
   * after the signal event). Without it, the signal and the activity's completion share one workflow task or get one
   * each depending on timing, which changes the history size by 3 events. Tests that count history events turn it on.
   */
  @Volatile
  var awaitProgressSignalProcessed: Boolean = false

  private fun awaitLastSignalProcessed(workflowClient: WorkflowClient, workflowId: String) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
    while (true) {
      val events = workflowClient.fetchHistory(workflowId).history.eventsList
      val lastSignal = events.indexOfLast { event -> event.eventType == EventType.EVENT_TYPE_WORKFLOW_EXECUTION_SIGNALED }
      val processed = events.drop(lastSignal + 1).any { event -> event.eventType == EventType.EVENT_TYPE_WORKFLOW_TASK_COMPLETED }
      check(System.nanoTime() < deadline) { "progress signal of $workflowId was not processed in time" }
      if (processed) return
      Thread.sleep(5)
    }
  }

  override fun run(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, PortData>,
  ): NodeActivityOutput {
    val startTimestamp = System.currentTimeMillis()
    val output = runWithoutDefaults(node = node, inputs = inputs)
    return if (emitDefaultFlowVariables) {
      withDefaultFlowVariables(node = node, inputs = inputs, output = output, startTimestamp = startTimestamp)
    } else {
      output
    }
  }

  /** Mirrors `ContinuumNodeActivity.withDefaultFlowVariables`: own variables plus defaults; a failure keeps only the defaults. */
  private fun withDefaultFlowVariables(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, PortData>,
    output: NodeActivityOutput,
    startTimestamp: Long,
  ): NodeActivityOutput {
    val errorPort = output.outputs[IContinuumNodeActivity.NodeOutputSystemPort.ERROR.key]
    val failed = errorPort != null
    val dataInputPortIds = FlowVariables.withoutSystemPorts(inputs).keys
    val dataOutputPortIds = FlowVariables.withoutSystemPorts(output.outputs).keys
    val configuredOutputRows = outputRowCounts[node.id].orEmpty()
    val defaults = DefaultFlowVariables.build(
      prefix = DefaultFlowVariables.prefix(nodeModel = node.data.nodeModel, nodeId = node.id),
      failed = failed,
      errorMessage = errorPort?.data?.toString(),
      startTimestamp = startTimestamp,
      endTimestamp = System.currentTimeMillis(),
      inputRowCounts = if (node.data.inputs.isNullOrEmpty()) null else dataInputPortIds.associateWith { 0L },
      outputRowCounts = if (failed) null else dataOutputPortIds.associateWith { portId -> configuredOutputRows[portId] ?: 0L },
    )
    val ownVariables = if (failed) emptyMap() else FlowVariables.extract(output.outputs)
    return NodeActivityOutput(
      output.nodeId,
      output.outputs + (IContinuumNodeActivity.NodeOutputSystemPort.VARIABLE.key to FlowVariables.toPortData(ownVariables + defaults)),
    )
  }

  private fun runWithoutDefaults(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, PortData>,
  ): NodeActivityOutput {
    // Record the invocation: call order, inputs, the node sent, and the attempt count.
    recordInvocation(node = node, inputs = inputs)
    // Mirror the real worker: report BUSY as soon as the activity starts, then optionally wait for it to be processed.
    reportBusy(node = node)
    attemptCount.computeIfAbsent(node.id) { AtomicInteger(0) }.incrementAndGet()

    // When the node has a registered schema, validate its properties like the real worker does. A violation returns
    // the same $error output the worker produces for a non-retriable NodeRuntimeException.
    val validationError = validateAgainstSchema(node = node)
    if (validationError != null) return validationError

    // Simulate exception-throwing hooks: immediate, always, and conditional (per attempt). These are used to test
    // retry behaviour and non-retriable failures.
    invokeExceptionHooks(node = node)

    blockUntil[node.id]?.await(5, TimeUnit.SECONDS)

    // Scripted error output for this node, or a scripted failure on a specific invocation.
    val errorOutput = scriptedErrorOutput(node = node, invocation = recordInvocationCount(node = node))
    if (errorOutput != null) return errorOutput

    // Build the success output: data ports plus the node's own flow variables (or per-invocation scripted ones).
    return buildSuccessOutput(node = node, invocation = recordInvocationCount(node = node))
  }

  /** Records the invocation details: call order, inputs, and the node the orchestrator sent. */
  private fun recordInvocation(node: ContinuumWorkflowModel.Node, inputs: Map<String, PortData>) {
    invokedNodeIds.add(node.id)
    val invocation = invocationCount.computeIfAbsent(node.id) { AtomicInteger(0) }.incrementAndGet()
    receivedInputsByInvocation.computeIfAbsent(node.id) { Collections.synchronizedList(mutableListOf()) }.add(inputs)
    receivedNodes[node.id] = node
    receivedInputs[node.id] = inputs
  }

  /** Reports BUSY for the node via the workflow signal, and optionally waits for the signal to be processed. */
  private fun reportBusy(node: ContinuumWorkflowModel.Node) {
    val workflowClient = Activity.getExecutionContext().workflowClient
    val workflowId = requireNotNull(Activity.getExecutionContext().info.workflowId)
    workflowClient
      .newWorkflowStub(IContinuumWorkflow::class.java, workflowId)
      .updateNodeProgressSignal(
        ContinuumNodeActivitySignal(
          nodeId = node.id,
          nodeProgress = NodeProgress(progressPercentage = 0),
          nodeStatus = ContinuumWorkflowModel.NodeStatus.BUSY,
        ),
      )
    if (awaitProgressSignalProcessed) {
      awaitLastSignalProcessed(workflowClient = workflowClient, workflowId = workflowId)
    }
  }

  /**
   * When the node has a registered schema, validates its properties. Returns the `$error` output the real worker
   * produces for a non-retriable `NodeRuntimeException` when violations are found, or null when the properties are
   * valid or no schema is registered.
   */
  private fun validateAgainstSchema(node: ContinuumWorkflowModel.Node): NodeActivityOutput? {
    val schema = registeredSchemas[node.data.nodeModel] ?: return null
    val violations = ValidationHelper.findSchemaViolations(node.data.properties, schema)
    if (violations.isEmpty()) return null
    return errorOutputFor(
      nodeId = node.id,
      message = "Invalid properties for node '${node.id}' (${node.data.nodeModel}): " +
        PropertiesValidationException.describe(violations),
    )
  }

  /** Invokes the immediate, always-throw, and conditional throw hooks for the node, if any are set. */
  private fun invokeExceptionHooks(node: ContinuumWorkflowModel.Node) {
    // Check for immediate exception
    throwOnInvoke[node.id]?.also {
      println("FakeContinuumNodeActivity: Throwing via throwOnInvoke for node ${node.id}")
      it.invoke()
    }

    // Check for always-throw
    alwaysThrow[node.id]?.also {
      println("FakeContinuumNodeActivity: Throwing via alwaysThrow for node ${node.id}: $it")
      throw it
    }

    // Check for conditional throw
    throwOnAttempt[node.id]?.also {
      println("FakeContinuumNodeActivity: Calling throwOnAttempt for node ${node.id}")
      it.invoke()
    }
  }

  /**
   * Returns a scripted error output for the node: the pre-set error outputs map, or a scripted failure on a specific
   * invocation. Returns null when the node should succeed.
   */
  private fun scriptedErrorOutput(node: ContinuumWorkflowModel.Node, invocation: Int): NodeActivityOutput? {
    errorOutputs[node.id]?.let { return NodeActivityOutput(node.id, it) }
    if (errorOnInvocation[node.id] == invocation) {
      return errorOutputFor(
        nodeId = node.id,
        message = "Scripted failure of '${node.id}' in run $invocation",
      )
    }
    return null
  }

  /** Builds the success output: data ports plus the node's own flow variables (scripted per invocation or static). */
  private fun buildSuccessOutput(node: ContinuumWorkflowModel.Node, invocation: Int): NodeActivityOutput {
    val dataOutputs = successOutputs[node.id] ?: emptyMap()
    val scriptedPerInvocation = flowVariablesByInvocation[node.id]
    val ownFlowVariables = if (scriptedPerInvocation.isNullOrEmpty()) {
      flowVariablesToSet[node.id].orEmpty()
    } else {
      scriptedPerInvocation[minOf(invocation, scriptedPerInvocation.size) - 1]
    }
    if (ownFlowVariables.isEmpty()) {
      return NodeActivityOutput(node.id, dataOutputs)
    }
    return NodeActivityOutput(
      node.id,
      dataOutputs + (IContinuumNodeActivity.NodeOutputSystemPort.VARIABLE.key to FlowVariables.toPortData(ownFlowVariables)),
    )
  }

  /** Returns the current invocation count for a node (re-read to avoid relying on a stale local). */
  private fun recordInvocationCount(node: ContinuumWorkflowModel.Node): Int = invocationCount[node.id]?.get() ?: 0

  /** Builds an `$error` output port with the given message, matching the worker's format. */
  private fun errorOutputFor(nodeId: String, message: String): NodeActivityOutput = NodeActivityOutput(
    nodeId,
    mapOf(
      IContinuumNodeActivity.NodeOutputSystemPort.ERROR.key to PortData(
        status = PortDataStatus.FAILED,
        contentType = "text/plain",
        tableSpec = emptyList(),
        data = message,
      ),
    ),
  )
}
