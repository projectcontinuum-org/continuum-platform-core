package org.projectcontinuum.core.worker.starter.activity

import com.fasterxml.jackson.module.kotlin.KotlinModule
import io.temporal.activity.Activity
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.spring.boot.ActivityImpl
import jakarta.annotation.PostConstruct
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity
import org.projectcontinuum.core.commons.annotation.ContinuumNode
import org.projectcontinuum.core.commons.constant.TaskQueues
import org.projectcontinuum.core.commons.context.ContinuumOwnerContext
import org.projectcontinuum.core.commons.context.CredentialFetcher
import org.projectcontinuum.core.commons.context.ExecutionContext
import org.projectcontinuum.core.commons.context.NodeExecution
import org.projectcontinuum.core.commons.exception.NodeRuntimeException
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.node.ProcessNodeModel
import org.projectcontinuum.core.commons.node.TriggerNodeModel
import org.projectcontinuum.core.commons.protocol.progress.NodeProgress
import org.projectcontinuum.core.commons.protocol.progress.NodeProgressCallback
import org.projectcontinuum.core.commons.utils.DefaultFlowVariables
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.utils.NodeOutputWriter
import org.projectcontinuum.core.worker.starter.credential.CredentialFetcherService
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationContext
import org.springframework.stereotype.Component
import software.amazon.awssdk.transfer.s3.S3TransferManager
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * Temporal activity implementation for executing Continuum workflow nodes.
 *
 * This class is the core execution engine for individual nodes within a Continuum workflow.
 * It implements the [IContinuumNodeActivity] interface and is registered as a Temporal activity
 * that processes nodes from the configured task queue.
 *
 * ## Responsibilities
 * - Discovers and registers all available [ProcessNodeModel] and [TriggerNodeModel] beans
 * - Dispatches node execution to the appropriate node model, delegating data transfer to
 *   [NodeStorageTransfer] and progress reporting to [NodeProgressController]
 * - Manages flow variables (size check, default variables) and error outputs
 *
 * ## Collaborators
 * - [NodeStorageTransfer] — downloads inputs from S3, uploads outputs to S3, manages the local
 *   scratch folder and counts rows for the default flow variables.
 * - [NodeProgressController] — creates the rate-limited progress callback, runs the background
 *   heartbeat scheduler, and reports the initial BUSY signal to the parent workflow.
 *
 * ## Data Flow
 * 1. Input data is downloaded from S3 to local cache as Parquet files (via [NodeStorageTransfer])
 * 2. Node model processes the input and writes output to local cache
 * 3. Output Parquet files are uploaded back to S3 (via [NodeStorageTransfer])
 * 4. References to S3 objects are returned to the workflow
 *
 * ## Flow variables
 * `inputs["$variable"]` (inherited flow variables, collected by the orchestrator) is handed to the node through
 * [ExecutionContext.inputFlowVariables] and is never downloaded. `outputs["$variable"]` carries the variables the node
 * set itself plus the run's [DefaultFlowVariables], so it is present for every result, success or `$error`. Inherited
 * variables are never passed back.
 *
 * ## Error Handling
 * - [NodeRuntimeException] with `isRetriable = false` causes immediate failure
 * - Other exceptions trigger Temporal's retry mechanism
 *
 * @property applicationContext Spring application context for on-demand prototype bean creation
 * @property s3TransferManager AWS S3 transfer manager for efficient file transfers
 * @property credentialFetcherService fetches named credentials on demand from the credentials server
 * @property cacheBucketName S3 bucket name for storing workflow data
 * @property cacheBucketBasePath Base path within the S3 bucket for workflow data
 * @property cacheStoragePath Local filesystem path for caching workflow data
 * @property progressReportRateLimitMs Minimum milliseconds between progress reports to avoid bloating workflow history
 * @property heartbeatIntervalMs Interval in milliseconds for background heartbeats to keep long-running activities alive
 * @property maxFlowVariablesSizeBytes Maximum serialized JSON size of the flow variables one node sets; larger fails the node, non-retriable
 * @author Continuum Team
 * @since 1.0.0
 * @see IContinuumNodeActivity
 * @see ProcessNodeModel
 * @see TriggerNodeModel
 */
@Component
@ActivityImpl(taskQueues = ["\${continuum.core.worker.node-task-queue:${TaskQueues.ACTIVITY_TASK_QUEUE}}"])
@Suppress("LongParameterList", "LargeClass") // all 9 parameters are Spring-injected config values; the class is the Temporal activity entry point with thorough KDoc
class ContinuumNodeActivity(
  private val applicationContext: ApplicationContext,
  private val s3TransferManager: S3TransferManager,
  private val credentialFetcherService: CredentialFetcherService,
  @param:Value("\${continuum.core.worker.storage.bucket-name}")
  private val cacheBucketName: String,
  @param:Value("\${continuum.core.worker.storage.bucket-base-path}")
  private val cacheBucketBasePath: String,
  @param:Value("\${continuum.core.worker.cache-storage-path}")
  private val cacheStoragePath: Path,
  @param:Value("\${continuum.core.worker.progress-report-rate-limit-ms:5000}")
  private val progressReportRateLimitMs: Long,
  @param:Value("\${continuum.core.worker.heartbeat-interval-ms:60000}")
  private val heartbeatIntervalMs: Long,
  @param:Value("\${continuum.core.worker.flow-variables.max-size-bytes:65536}")
  private val maxFlowVariablesSizeBytes: Long = DEFAULT_MAX_FLOW_VARIABLES_SIZE_BYTES,
) : IContinuumNodeActivity {

  companion object {
    private val logger = LoggerFactory.getLogger(ContinuumNodeActivity::class.java)

    /** Default cap on the serialized size of the flow variables one node sets (64 KiB). */
    const val DEFAULT_MAX_FLOW_VARIABLES_SIZE_BYTES = 65536L

    /** Same JSON mapping as the Temporal payload converter (see `AutoConfigure`), used to measure flow variables. */
    private val FLOW_VARIABLES_MAPPER = JacksonJsonPayloadConverter.newDefaultObjectMapper()
      .apply { registerModule(KotlinModule.Builder().build()) }
  }

  /**
   * Handles S3 download/upload, local folder management and row counting for each node attempt.
   * Created once from the injected [s3TransferManager] and bucket configuration.
   */
  private val storageTransfer = NodeStorageTransfer(
    s3TransferManager = s3TransferManager,
    cacheBucketName = cacheBucketName,
    cacheBucketBasePath = cacheBucketBasePath,
  )

  /**
   * Handles heartbeat scheduling, rate-limited progress callbacks and the initial BUSY signal.
   * Created once from the configured rate-limit and heartbeat intervals.
   */
  private val progressController = NodeProgressController(
    progressReportRateLimitMs = progressReportRateLimitMs,
    heartbeatIntervalMs = heartbeatIntervalMs,
  )

  /** Set of registered process node class names */
  private val processNodeClassNames = mutableSetOf<String>()

  /** Set of registered trigger node class names */
  private val triggerNodeClassNames = mutableSetOf<String>()

  /**
   * Initializes the node class name registries after bean construction.
   *
   * Populates [processNodeClassNames] and [triggerNodeClassNames] with the fully qualified
   * class names of all registered node model beans for fast lookup during workflow execution.
   * Actual bean instances are created on-demand via [ApplicationContext] to support prototype scope.
   */
  @PostConstruct
  fun onInit() {
    applicationContext.getBeanNamesForType(ProcessNodeModel::class.java).forEach { beanName ->
      val beanType = applicationContext.getType(beanName)!!
      validateNodeModelAnnotation(beanType)
      val processNode = applicationContext.getBean(beanType) as ProcessNodeModel
      validateReservedPortIds(
        nodeClass = beanType,
        portIds = processNode.inputPorts.keys +
          processNode.outputPorts.keys +
          processNode.metadata.inputs.orEmpty().keys +
          processNode.metadata.outputs.orEmpty().keys,
      )
      processNodeClassNames.add(beanType.name)
    }
    applicationContext.getBeanNamesForType(TriggerNodeModel::class.java).forEach { beanName ->
      val beanType = applicationContext.getType(beanName)!!
      validateNodeModelAnnotation(beanType)
      val triggerNode = applicationContext.getBean(beanType) as TriggerNodeModel
      validateReservedPortIds(
        nodeClass = beanType,
        portIds = triggerNode.outputPorts.keys + triggerNode.metadata.outputs.orEmpty().keys,
      )
      triggerNodeClassNames.add(beanType.name)
    }
    logger.info("Registered process nodes: $processNodeClassNames")
    logger.info("Registered trigger nodes: $triggerNodeClassNames")
  }

  /**
   * Fails startup when a node declares a port id reserved for system keys (`$error`, `$variable`, any id starting
   * with `$`), which would collide with the system entries of the node's `inputs` / `outputs` maps.
   */
  private fun validateReservedPortIds(nodeClass: Class<*>, portIds: Set<String>) {
    val reservedPortIds = portIds.filter { IContinuumNodeActivity.NodeOutputSystemPort.isSystemPort(it) }
    check(reservedPortIds.isEmpty()) {
      "Node model '${nodeClass.name}' declares port id(s) $reservedPortIds. Port ids starting with " +
        "'${IContinuumNodeActivity.NodeOutputSystemPort.SYSTEM_PORT_PREFIX}' are reserved for system keys " +
        "such as \$error and \$variable."
    }
  }

  /**
   * Validates that the given node model class is annotated with [ContinuumNode].
   *
   * This ensures proper prototype scoping and component registration for all node models.
   * Throws [IllegalStateException] at startup if a node model is missing the annotation,
   * preventing silent misconfiguration at runtime.
   */
  private fun validateNodeModelAnnotation(nodeClass: Class<*>) {
    val hasAnnotation = nodeClass.isAnnotationPresent(ContinuumNode::class.java)
    check(hasAnnotation) {
      "Node model '${nodeClass.name}' must be annotated with @ContinuumNode. " +
        "This annotation is required for proper prototype scope and Spring component registration."
    }
  }

  /**
   * Creates a new instance of a [ProcessNodeModel] by its fully qualified class name.
   * Uses [ApplicationContext.getBean] to leverage Spring's prototype scope, ensuring
   * each activity execution gets a fresh bean instance.
   */
  private fun createProcessNode(nodeModel: String): ProcessNodeModel {
    val nodeClass = Class.forName(nodeModel)
    return applicationContext.getBean(nodeClass) as ProcessNodeModel
  }

  /**
   * Creates a new instance of a [TriggerNodeModel] by its fully qualified class name.
   * Uses [ApplicationContext.getBean] to leverage Spring's prototype scope, ensuring
   * each activity execution gets a fresh bean instance.
   */
  private fun createTriggerNode(nodeModel: String): TriggerNodeModel {
    val nodeClass = Class.forName(nodeModel)
    return applicationContext.getBean(nodeClass) as TriggerNodeModel
  }

  /**
   * Executes a single workflow node as a Temporal activity.
   *
   * Sets up the execution context (storage layout, progress callback, heartbeat scheduler, cancellation handle),
   * dispatches the node to the right executor, and ensures cleanup in `finally` (heartbeat shutdown, cache
   * folder deletion). The `catch (Throwable)` rethrows a Temporal cancellation before letting any other error
   * through, so the activity does not mask a cancellation with the node's own exception.
   *
   * @param node The workflow node configuration to execute
   * @param inputs Map of input port IDs to their [PortData] (containing S3 references)
   * @return [IContinuumNodeActivity.NodeActivityOutput] containing the node ID and output port data
   * @throws NodeRuntimeException if the node execution fails with a retriable error
   */
  @Suppress("TooGenericExceptionCaught") // the activity's top-level catch must handle Throwable to report cancellation
  override fun run(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, PortData>,
  ): IContinuumNodeActivity.NodeActivityOutput {
    val setup = startAttempt(node = node)
    var executionFolder: Path? = null
    return try {
      // Build the storage layout; an unsafe workflow or node id fails non-retriable before any file or S3 access.
      val storageLayout = NodeRunStorageLayout.forWorkflow(
        workflowId = setup.nodeExecution.workflowId,
        nodeId = node.id,
        executionFolder = setup.nodeExecution.folderName,
        cacheStoragePath = cacheStoragePath,
      )
      // Create and empty the execution folder for this attempt.
      executionFolder = storageLayout.nodeCacheFolder(nodeId = node.id)
      storageTransfer.resetNodeFolder(folder = executionFolder)

      val attempt = NodeExecutionAttempt(
        storageLayout = storageLayout,
        nodeExecution = setup.nodeExecution,
        progressCallback = setup.progressCallback,
        executionStartTime = setup.executionStartTime,
        runStatistics = setup.runStatistics,
      )
      // Dispatch to the right executor based on the registered node type; an unregistered model yields an error output.
      val nodeOutput = when {
        processNodeClassNames.contains(setup.nodeModel) ->
          executeProcessNode(node = node, inputs = inputs, attempt = attempt)

        triggerNodeClassNames.contains(setup.nodeModel) ->
          executeTriggerNode(node = node, inputs = inputs, attempt = attempt)

        else -> createErrorOutput(nodeId = node.id, errorMessage = "Node model '${setup.nodeModel}' not found")
      }
      setup.cancellation.rethrowIfCancelled()
      withDefaultFlowVariables(
        node = node,
        nodeOutput = nodeOutput,
        startTimestamp = setup.startTimestamp,
        runStatistics = setup.runStatistics,
      )
    } catch (e: NodeRuntimeException) {
      setup.cancellation.rethrowIfCancelled()
      withDefaultFlowVariables(
        node = node,
        nodeOutput = handleNodeException(node, e),
        startTimestamp = setup.startTimestamp,
        runStatistics = setup.runStatistics,
      )
    } catch (e: Throwable) {
      // Catching Throwable is required here: a cancellation interrupt can surface as an Error (not an Exception)
      // when the node's blocking call is forcefully stopped, and the cancellation must be reported to Temporal
      // rather than whatever the interrupted node threw on its way out.
      setup.cancellation.rethrowIfCancelled()
      throw e
    } finally {
      setup.heartbeatScheduler.shutdownNow()
      setup.cancellation.close()
      // The inputs and outputs are in object storage by now (or the attempt failed and a retry uses a new folder), so
      // nothing in the folder is read later; without this the worker's cache grows by every node it ever ran
      executionFolder?.let { folder -> storageTransfer.deleteExecutionFolder(folder = folder, cacheStoragePath = cacheStoragePath) }
    }
  }

  /**
   * Sets up everything a node attempt needs before execution: the cancellation handle, progress callback, background
   * heartbeat scheduler, the initial BUSY signal, and the [NodeExecution] identifying this attempt.
   */
  private fun startAttempt(node: ContinuumWorkflowModel.Node): AttemptSetup {
    val startTimestamp = System.currentTimeMillis()
    val runStatistics = NodeRunStatistics()
    val nodeModel = node.data.nodeModel

    val executionStartTime = AtomicLong(0)
    val cancellation = progressController.createCancellation()
    val progressCallback = progressController.createProgressCallback(
      nodeId = node.id,
      executionStartTime = executionStartTime,
      cancellation = cancellation,
    )

    // Start a background heartbeat scheduler to keep the activity alive even when the node doesn't call
    // report() for extended periods (e.g., long model downloads or training steps).
    val activityContext = Activity.getExecutionContext()
    // Node outputs are stored under the run's workflow id. Temporal 1.42 declares the id nullable (it is only absent
    // for standalone activities, which this worker never runs); fail fast instead of keying storage by an empty id,
    // which would let unrelated runs share one folder. Checked before the heartbeat scheduler starts.
    val workflowId = activityContext.info.workflowId ?: throw NodeRuntimeException(
      isRetriable = false,
      workflowId = "",
      nodeId = node.id,
      message = "The activity has no workflow id; node outputs cannot be stored without one",
    )
    val heartbeatScheduler = progressController.startHeartbeatScheduler(
      nodeId = node.id,
      activityContext = activityContext,
      cancellation = cancellation,
    )

    // Report BUSY before any input download so the UI sees the node start working
    progressController.reportBusy(nodeId = node.id)

    // Every attempt (first run, retry, loop iteration) gets its own execution folder
    val nodeExecution = NodeExecution(
      workflowId = workflowId,
      nodeId = node.id,
      folderName = ExecutionFolderName.of(startedAt = Instant.ofEpochMilli(startTimestamp), uuid = UUID.randomUUID()),
    )

    return AttemptSetup(
      startTimestamp = startTimestamp,
      nodeModel = nodeModel,
      nodeExecution = nodeExecution,
      executionStartTime = executionStartTime,
      progressCallback = progressCallback,
      cancellation = cancellation,
      heartbeatScheduler = heartbeatScheduler,
      runStatistics = runStatistics,
    )
  }

  /**
   * Executes a process node with the given inputs.
   *
   * The `$variable` system key is read from [inputs] as the node's inherited flow variables and never downloaded.
   * The returned outputs carry `$variable` only when the node set flow variables itself ([run] then adds the
   * [DefaultFlowVariables] to every result, so the activity's outputs always have it); inherited variables are not
   * passed back (the orchestrator collects them from the ancestors).
   */
  private fun executeProcessNode(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, PortData>,
    attempt: NodeExecutionAttempt,
  ): IContinuumNodeActivity.NodeActivityOutput {
    val nodeModel = node.data.nodeModel
    val inputFlowVariables = FlowVariables.extract(inputs)

    // Download inputs from S3 to the local execution folder
    logger.info("Downloading input files for node ${node.id} ($nodeModel)")
    val nodeInputs = storageTransfer.prepareNodeInputs(
      nodeId = node.id,
      inputs = FlowVariables.withoutSystemPorts(inputs),
      storageLayout = attempt.storageLayout,
    )
    logger.info("Input files downloaded for node ${node.id} ($nodeModel)")
    attempt.runStatistics.inputRowCounts = storageTransfer.countInputRows(nodeId = node.id, nodeInputs = nodeInputs)

    // Create the output writer in the execution folder
    val nodeOutputWriter = NodeOutputWriter(outputDirectoryPath = attempt.storageLayout.nodeCacheFolder(nodeId = node.id))

    // Record the start of the node's own execution, then build its execution context and run it
    attempt.executionStartTime.set(System.currentTimeMillis())
    val executionContext = createExecutionContext(
      inputFlowVariables = inputFlowVariables,
      nodeExecution = attempt.nodeExecution,
    )
    createProcessNode(nodeModel).run(
      node = node,
      inputs = nodeInputs,
      nodeOutputWriter = nodeOutputWriter,
      nodeProgressCallback = attempt.progressCallback,
      executionContext = executionContext,
    )

    // Report 100% and check the size of the flow variables the node set
    attempt.progressCallback.report(NodeProgress(100))
    val emittedFlowVariables = executionContext.getOutputFlowVariables()
    checkFlowVariablesSize(node = node, flowVariables = emittedFlowVariables)

    // Upload outputs to S3 and count rows
    logger.info("Uploading output files for node ${node.id} ($nodeModel)")
    val nodeOutput = storageTransfer.prepareNodeOutputs(
      nodeId = node.id,
      nodeOutputWriter = nodeOutputWriter,
      storageLayout = attempt.storageLayout,
    )
    logger.info("Output files uploaded for node ${node.id} ($nodeModel)")
    attempt.runStatistics.outputRowCounts = storageTransfer.countOutputRows(
      nodeOutput = nodeOutput,
      nodeOutputWriter = nodeOutputWriter,
    )

    return IContinuumNodeActivity.NodeActivityOutput(
      nodeId = node.id,
      outputs = withFlowVariables(outputs = nodeOutput, flowVariables = emittedFlowVariables),
    )
  }

  /**
   * Executes a trigger node (no data inputs). Inherited flow variables in [inputs], if any, are still offered to the
   * node; the outputs carry `$variable` only when the node set flow variables itself ([run] adds the
   * [DefaultFlowVariables] afterwards).
   */
  private fun executeTriggerNode(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, PortData>,
    attempt: NodeExecutionAttempt,
  ): IContinuumNodeActivity.NodeActivityOutput {
    // Create the output writer in the execution folder
    val nodeOutputWriter = NodeOutputWriter(outputDirectoryPath = attempt.storageLayout.nodeCacheFolder(nodeId = node.id))

    // Record the start of the node's own execution, then build its execution context and run it
    attempt.executionStartTime.set(System.currentTimeMillis())
    val executionContext = createExecutionContext(
      inputFlowVariables = FlowVariables.extract(ports = inputs),
      nodeExecution = attempt.nodeExecution,
    )
    createTriggerNode(node.data.nodeModel).run(
      node = node,
      nodeOutputWriter = nodeOutputWriter,
      executionContext = executionContext,
    )

    // Report 100% and check the size of the flow variables the node set
    attempt.progressCallback.report(NodeProgress(100))
    val emittedFlowVariables = executionContext.getOutputFlowVariables()
    checkFlowVariablesSize(node = node, flowVariables = emittedFlowVariables)

    // Upload outputs to S3 and count rows
    val nodeOutput = storageTransfer.prepareNodeOutputs(
      nodeId = node.id,
      nodeOutputWriter = nodeOutputWriter,
      storageLayout = attempt.storageLayout,
    )
    attempt.runStatistics.outputRowCounts = storageTransfer.countOutputRows(
      nodeOutput = nodeOutput,
      nodeOutputWriter = nodeOutputWriter,
    )

    return IContinuumNodeActivity.NodeActivityOutput(
      nodeId = node.id,
      outputs = withFlowVariables(outputs = nodeOutput, flowVariables = emittedFlowVariables),
    )
  }

  /**
   * Builds the [ExecutionContext] for one node run. The node fetches whichever credential(s) it needs, by name, on
   * demand via `ExecutionContext.getCredential(name)` — the framework does not scan propertiesUISchema. It also tells
   * the node which execution this is ([nodeExecution]), so a node that keeps files of its own can keep the files of
   * different executions apart.
   */
  private fun createExecutionContext(
    inputFlowVariables: Map<String, Any>,
    nodeExecution: NodeExecution,
  ): ExecutionContext {
    val ownerId = ContinuumOwnerContext.get()
    return ExecutionContext(
      ownerId = ownerId,
      credentialFetcher = if (ownerId != null) {
        CredentialFetcher { name -> credentialFetcherService.fetch(name, ownerId) }
      } else {
        CredentialFetcher { null }
      },
      inputFlowVariables = inputFlowVariables,
      nodeExecution = nodeExecution,
    )
  }

  // ==========================================================================
  // Flow Variables
  // ==========================================================================

  /**
   * Fails the node (non-retriable) when the flow variables it set serialize to more than [maxFlowVariablesSizeBytes]
   * UTF-8 bytes of JSON, or cannot be serialized at all.
   */
  @Suppress("TooGenericExceptionCaught", "SwallowedException") // Jackson serialization errors have no common superclass; the exception is logged before being replaced
  private fun checkFlowVariablesSize(node: ContinuumWorkflowModel.Node, flowVariables: Map<String, Any>) {
    if (flowVariables.isEmpty()) return
    val serializedSizeBytes = try {
      FLOW_VARIABLES_MAPPER.writeValueAsBytes(flowVariables).size.toLong()
    } catch (e: RuntimeException) {
      // Jackson throws JsonProcessingException (a RuntimeException) when the variables cannot be serialized.
      // The original exception is logged so the cause is not lost, then the node fails non-retriable.
      logger.debug("Cannot serialize flow variables of node '${node.id}'", e)
      throw NodeRuntimeException(
        isRetriable = false,
        workflowId = Activity.getExecutionContext().info.workflowId ?: "",
        nodeId = node.id,
        message = "Flow variables of node '${node.id}' cannot be serialized to JSON: ${e.message}",
      )
    }
    if (serializedSizeBytes > maxFlowVariablesSizeBytes) {
      throw NodeRuntimeException(
        isRetriable = false,
        workflowId = Activity.getExecutionContext().info.workflowId ?: "",
        nodeId = node.id,
        message = "Flow variables of node '${node.id}' are $serializedSizeBytes bytes, max $maxFlowVariablesSizeBytes " +
          "(continuum.core.worker.flow-variables.max-size-bytes)",
      )
    }
  }

  /** Adds the `$variable` system key to [outputs] when [flowVariables] is non-empty; otherwise returns [outputs] as is. */
  private fun withFlowVariables(
    outputs: Map<String, PortData>,
    flowVariables: Map<String, Any>,
  ): Map<String, PortData> {
    if (flowVariables.isEmpty()) return outputs
    return outputs + (IContinuumNodeActivity.NodeOutputSystemPort.VARIABLE.key to FlowVariables.toPortData(flowVariables))
  }

  /**
   * Adds this run's [DefaultFlowVariables] (`<nodeType>_<nodeId>.executionStatus`, `.durationMs`, ...) to
   * `$variable` of [nodeOutput], for successful and failed nodes alike. They are written over a node-set variable of
   * the same name. Not counted against [maxFlowVariablesSizeBytes], which caps what the node sets itself.
   */
  private fun withDefaultFlowVariables(
    node: ContinuumWorkflowModel.Node,
    nodeOutput: IContinuumNodeActivity.NodeActivityOutput,
    startTimestamp: Long,
    runStatistics: NodeRunStatistics,
  ): IContinuumNodeActivity.NodeActivityOutput {
    val errorPort = nodeOutput.outputs[IContinuumNodeActivity.NodeOutputSystemPort.ERROR.key]
    val failed = errorPort != null
    val defaultFlowVariables = DefaultFlowVariables.build(
      prefix = DefaultFlowVariables.prefix(nodeModel = node.data.nodeModel, nodeId = node.id),
      failed = failed,
      errorMessage = errorPort?.data?.toString(),
      startTimestamp = startTimestamp,
      endTimestamp = System.currentTimeMillis(),
      inputRowCounts = runStatistics.inputRowCounts,
      outputRowCounts = if (failed) null else runStatistics.outputRowCounts,
    )
    val ownFlowVariables = FlowVariables.extract(nodeOutput.outputs)
    return nodeOutput.copy(
      outputs = withFlowVariables(
        outputs = nodeOutput.outputs,
        flowVariables = ownFlowVariables + defaultFlowVariables,
      ),
    )
  }

  // ==========================================================================
  // Error Handling
  // ==========================================================================

  /** Handles node execution exceptions: non-retriable errors become an `$error` output; retriable errors are rethrown. */
  private fun handleNodeException(
    node: ContinuumWorkflowModel.Node,
    e: NodeRuntimeException,
  ): IContinuumNodeActivity.NodeActivityOutput {
    logger.error("Error executing node ${node.id} (${node.data.nodeModel})", e)
    return if (!e.isRetriable) {
      createErrorOutput(nodeId = node.id, errorMessage = e.message)
    } else {
      throw e
    }
  }

  /** Creates an error output for a node. */
  private fun createErrorOutput(
    nodeId: String,
    errorMessage: String,
  ): IContinuumNodeActivity.NodeActivityOutput = IContinuumNodeActivity.NodeActivityOutput(
    nodeId = nodeId,
    outputs = mapOf(
      "\$error" to PortData(
        tableSpec = emptyList(),
        data = errorMessage,
        contentType = "text/plain",
        status = PortDataStatus.FAILED,
      ),
    ),
  )

  // ==========================================================================
  // Inner classes
  // ==========================================================================

  /** Row counts gathered during one node run, for the default flow variables. Null until known. */
  private class NodeRunStatistics {
    var inputRowCounts: Map<String, Long>? = null
    var outputRowCounts: Map<String, Long>? = null
  }

  /**
   * Everything [run] needs before the `try` block: the timestamp, the node model name, the [NodeExecution] identifying
   * this attempt, the execution start time for the progress callback, the cancellation handle, the heartbeat scheduler
   * (to shut down in `finally`) and the row-count statistics. Built by [startAttempt].
   */
  private data class AttemptSetup(
    val startTimestamp: Long,
    val nodeModel: String,
    val nodeExecution: NodeExecution,
    val executionStartTime: AtomicLong,
    val progressCallback: NodeProgressCallback,
    val cancellation: NodeProgressController.ActivityCancellation,
    val heartbeatScheduler: java.util.concurrent.ScheduledExecutorService,
    val runStatistics: NodeRunStatistics,
  )

  /**
   * Bundles the per-attempt state shared between [executeProcessNode] and [executeTriggerNode], so each method
   * receives one context parameter instead of five separate ones. All fields are set up once in [run] and passed
   * unchanged to the node executor.
   *
   * @property storageLayout where this attempt's files live on local disk and in object storage
   * @property nodeExecution the Temporal workflow id, node id and execution folder of this attempt
   * @property progressCallback the rate-limited progress reporter for this node
   * @property executionStartTime when the node's own execution started (set just before the node runs)
   * @property runStatistics the row counts gathered during this attempt, for the default flow variables
   */
  private data class NodeExecutionAttempt(
    val storageLayout: NodeRunStorageLayout,
    val nodeExecution: NodeExecution,
    val progressCallback: NodeProgressCallback,
    val executionStartTime: AtomicLong,
    val runStatistics: NodeRunStatistics,
  )
}
