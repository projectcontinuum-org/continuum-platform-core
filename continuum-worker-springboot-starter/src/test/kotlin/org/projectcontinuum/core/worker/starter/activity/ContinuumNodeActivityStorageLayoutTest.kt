package org.projectcontinuum.core.worker.starter.activity

import com.fasterxml.jackson.module.kotlin.KotlinModule
import io.temporal.activity.ActivityOptions
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowClientOptions
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.common.RetryOptions
import io.temporal.common.converter.DefaultDataConverter
import io.temporal.common.converter.JacksonJsonPayloadConverter
import io.temporal.testing.TestEnvironmentOptions
import io.temporal.testing.TestWorkflowEnvironment
import io.temporal.workflow.Workflow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity
import org.projectcontinuum.core.commons.annotation.ContinuumNode
import org.projectcontinuum.core.commons.context.ExecutionContext
import org.projectcontinuum.core.commons.context.NodeExecution
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.model.WorkflowSnapshot
import org.projectcontinuum.core.commons.node.ProcessNodeModel
import org.projectcontinuum.core.commons.node.TriggerNodeModel
import org.projectcontinuum.core.commons.protocol.progress.ContinuumNodeActivitySignal
import org.projectcontinuum.core.commons.utils.NodeOutputWriter
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.projectcontinuum.core.worker.starter.credential.CredentialFetcherService
import org.springframework.context.ApplicationContext
import software.amazon.awssdk.transfer.s3.S3TransferManager
import software.amazon.awssdk.transfer.s3.model.CompletedFileUpload
import software.amazon.awssdk.transfer.s3.model.DownloadFileRequest
import software.amazon.awssdk.transfer.s3.model.FileUpload
import software.amazon.awssdk.transfer.s3.model.UploadFileRequest
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The activity stores a node's outputs under the run's Temporal workflow id, the id the api-server reads them by, and
 * never under the Temporal run id, inside an execution folder of its own for every attempt. The local scratch folder is
 * flat (`<cache>/<workflowId>-<nodeId>/<executionFolder>`) with no shared workflow level, while the object-storage key
 * stays nested (`<workflowId>/<nodeId>/<executionFolder>/...`). A workflow id or node id that could leave the cache
 * folder fails the node before any file or object-storage access.
 */
@Suppress("LargeClass") // comprehensive storage-layout integration test with a Temporal host workflow
class ContinuumNodeActivityStorageLayoutTest {

  /**
   * A source node that writes one row to its output port `data`. It records the execution information of every
   * attempt, and fails retriably for its first [attemptsToFail] attempts.
   */
  @ContinuumNode
  class OneRowTriggerNode : TriggerNodeModel() {
    /** The [ExecutionContext.nodeExecution] of every attempt, in order. */
    val seenExecutions: MutableList<NodeExecution?> = Collections.synchronizedList(mutableListOf())

    /** How many of the next attempts throw a plain (retriable) exception before one succeeds. */
    @Volatile var attemptsToFail: Int = 0

    override val outputPorts = emptyMap<String, ContinuumWorkflowModel.NodePort>()
    override val categories = listOf("Test")
    override val metadata = ContinuumWorkflowModel.NodeData(
      description = "test",
      title = "One row",
      nodeModel = OneRowTriggerNode::class.java.name,
    )

    override fun execute(
      properties: Map<String, Any>?,
      nodeOutputWriter: NodeOutputWriter,
      executionContext: ExecutionContext,
    ) {
      // Record which execution this attempt is, then fail if the test asked for it
      seenExecutions.add(element = executionContext.nodeExecution)
      if (attemptsToFail > 0) {
        attemptsToFail -= 1
        error("transient failure")
      }
      nodeOutputWriter.createOutputPortWriter(portId = "data").use { writer ->
        writer.write(rowNumber = 0, row = mapOf("n" to 1))
      }
    }
  }

  /**
   * Minimal parent workflow: runs the node activity with at most [maxAttempts] attempts (one by default, no retries)
   * and accepts the worker's progress signals, which a bare activity environment could not deliver.
   */
  class HostWorkflow : IContinuumWorkflow {
    override fun start(continuumWorkflow: ContinuumWorkflowModel): Map<String, Map<String, PortData>> {
      val activity = Workflow.newActivityStub(
        IContinuumNodeActivity::class.java,
        ActivityOptions.newBuilder()
          .setTaskQueue(ACTIVITY_TASK_QUEUE)
          .setStartToCloseTimeout(Duration.ofMinutes(1))
          .setRetryOptions(
            RetryOptions.newBuilder().setMaximumAttempts(maxAttempts).setInitialInterval(Duration.ofMillis(1)).build(),
          )
          .build(),
      )
      runCatching { activity.run(node = continuumWorkflow.nodes.single(), inputs = emptyMap()) }
      return emptyMap()
    }

    override fun getWorkflowSnapshot(): WorkflowSnapshot = WorkflowSnapshot(nodeToOutputsMap = emptyMap())
    override fun updateNodeProgressSignal(continuumNodeActivitySignal: ContinuumNodeActivitySignal) { /* no-op: test workflow ignores progress signals */ }
    override fun notifyCancelling(reason: String?) { /* no-op: test workflow ignores cancellation */ }
    override fun notifyTerminating(reason: String?) { /* no-op: test workflow ignores termination */ }
  }

  /** Keeps the last output the activity returned, so the test can read it after the workflow ends. */
  class Recording(private val delegate: IContinuumNodeActivity) : IContinuumNodeActivity {
    val lastOutput = AtomicReference<IContinuumNodeActivity.NodeActivityOutput?>()
    override fun run(node: ContinuumWorkflowModel.Node, inputs: Map<String, PortData>): IContinuumNodeActivity.NodeActivityOutput = delegate.run(node = node, inputs = inputs).also { output -> lastOutput.set(output) }
  }

  companion object {
    private const val WORKFLOW_TASK_QUEUE = "STORAGE_LAYOUT_TEST_WORKFLOW_QUEUE"
    private const val ACTIVITY_TASK_QUEUE = "STORAGE_LAYOUT_TEST_ACTIVITY_QUEUE"

    /** Activity attempts the [HostWorkflow] allows; set by a test before it starts the workflow (same JVM). */
    @Volatile
    var maxAttempts: Int = 1

    /** The shape of every execution folder name the worker generates. */
    private val EXECUTION_FOLDER = Regex(pattern = ExecutionFolderName.PATTERN_TEXT.removePrefix(prefix = "^").removeSuffix(suffix = "$"))
  }

  @TempDir
  lateinit var cacheDir: Path

  /** Uploads complete at once, so the node can finish. */
  private val completedUpload: FileUpload = mock<FileUpload>().also { upload ->
    whenever(upload.completionFuture()).thenReturn(CompletableFuture.completedFuture(mock<CompletedFileUpload>()))
  }
  private val s3TransferManager: S3TransferManager = mock<S3TransferManager>().also { transferManager ->
    whenever(transferManager.uploadFile(any<UploadFileRequest>())).thenReturn(completedUpload)
  }
  private val triggerNode = OneRowTriggerNode()
  private lateinit var testEnv: TestWorkflowEnvironment
  private lateinit var recording: Recording

  @BeforeEach
  fun startEnvironment() {
    // The worker sees only the one trigger node
    val applicationContext = mock<ApplicationContext> {
      on { getBeanNamesForType(ProcessNodeModel::class.java) } doReturn emptyArray()
      on { getBeanNamesForType(TriggerNodeModel::class.java) } doReturn arrayOf("trigger")
      on { getType("trigger") } doReturn OneRowTriggerNode::class.java
      on { getBean(OneRowTriggerNode::class.java) } doReturn triggerNode
    }
    val activity = ContinuumNodeActivity(
      applicationContext = applicationContext,
      s3TransferManager = s3TransferManager,
      credentialFetcherService = mock<CredentialFetcherService>(),
      cacheBucketName = "bucket",
      cacheBucketBasePath = "base",
      cacheStoragePath = cacheDir,
      progressReportRateLimitMs = 5000,
      heartbeatIntervalMs = 60_000,
      maxFlowVariablesSizeBytes = ContinuumNodeActivity.DEFAULT_MAX_FLOW_VARIABLES_SIZE_BYTES,
    ).apply { onInit() }
    recording = Recording(delegate = activity)

    // Same Kotlin-aware JSON converter as production, so PortData round-trips like it does between services
    val mapper = JacksonJsonPayloadConverter.newDefaultObjectMapper()
      .apply { registerModule(KotlinModule.Builder().build()) }
    val dataConverter = DefaultDataConverter.newDefaultInstance()
      .withPayloadConverterOverrides(JacksonJsonPayloadConverter(mapper))
    testEnv = TestWorkflowEnvironment.newInstance(
      TestEnvironmentOptions.newBuilder()
        .setWorkflowClientOptions(WorkflowClientOptions.newBuilder().setDataConverter(dataConverter).build())
        .build(),
    ).apply {
      newWorker(WORKFLOW_TASK_QUEUE).registerWorkflowImplementationTypes(HostWorkflow::class.java)
      newWorker(ACTIVITY_TASK_QUEUE).registerActivitiesImplementations(recording)
      start()
    }
  }

  @AfterEach
  fun tearDown() {
    testEnv.close()
    maxAttempts = 1
  }

  /** The execution folder segment of an upload key or reference `.../<workflowId>/n1/<folder>/output.data.parquet`. */
  private fun executionFolderOf(keyOrReference: String): String = keyOrReference.split("/").let { segments ->
    segments[segments.size - 2]
  }

  /** The result of one host workflow: its Temporal run id and what the activity returned. */
  private data class HostRun(val runId: String, val output: IContinuumNodeActivity.NodeActivityOutput)

  /**
   * Starts the host workflow under [workflowId] with one node whose key is [nodeId], waits for it and returns its run
   * id and the activity's output.
   */
  private fun runUnder(workflowId: String, nodeId: String = "n1"): HostRun {
    val node = ContinuumWorkflowModel.Node(
      id = nodeId,
      type = "default",
      position = ContinuumWorkflowModel.Position(x = 0.0, y = 0.0),
      data = triggerNode.metadata,
      width = 1,
      height = 1,
      selected = false,
    )
    val workflow = testEnv.workflowClient.newWorkflowStub(
      IContinuumWorkflow::class.java,
      WorkflowOptions.newBuilder().setWorkflowId(workflowId).setTaskQueue(WORKFLOW_TASK_QUEUE).build(),
    )
    val execution = WorkflowClient.start(workflow::start, ContinuumWorkflowModel(version = WORKFLOW_SUPPORTED_VERSION_MAX, name = "wf", nodes = listOf(node)))
    WorkflowStub.fromTyped(workflow).getResult(30, TimeUnit.SECONDS, Map::class.java)
    val output = recording.lastOutput.get()
    assertNotNull(output, "the activity threw instead of returning a node output")
    return HostRun(runId = execution.runId, output = output!!)
  }

  @Test
  fun `outputs are uploaded and referenced under the workflow id and an execution folder, never the run id`() {
    // Given a run started under a known workflow id
    val workflowId = "storage-${UUID.randomUUID()}"

    // When the node writes its output
    val hostRun = runUnder(workflowId = workflowId)

    // Then the upload key is <bucket-base-path>/<workflowId>/<nodeId>/<execution folder>/output.<port>.parquet
    val upload = argumentCaptor<UploadFileRequest>()
    verify(s3TransferManager).uploadFile(upload.capture())
    val uploadKey = upload.firstValue.putObjectRequest().key()
    val keyPattern = Regex(pattern = "base/${Regex.escape(literal = workflowId)}/n1/(${EXECUTION_FOLDER.pattern})/output\\.data\\.parquet")
    assertTrue(uploadKey.matches(regex = keyPattern), uploadKey)
    // and the returned reference names the same key, under the workflow id
    val reference = hostRun.output.outputs.getValue("data").data.toString()
    assertEquals("{remote}${uploadKey.removePrefix(prefix = "base/")}", reference)
    // and neither contains the run id
    assertFalse(uploadKey.contains(hostRun.runId), uploadKey)
    assertFalse(reference.contains(hostRun.runId), reference)
    // and the file uploaded came from the flat local execution folder of the same name
    val executionFolder = executionFolderOf(keyOrReference = uploadKey)
    assertEquals(
      cacheDir.resolve("$workflowId-n1").resolve(executionFolder).resolve("output.data.parquet"),
      upload.firstValue.source(),
    )
    assertFalse(Files.exists(cacheDir.resolve(hostRun.runId)))
  }

  @Test
  fun `a scheduled run's workflow id with colons stores its output under that id`() {
    // Given a run under the id shape Temporal gives a scheduled run
    val scheduledWorkflowId = "${UUID.randomUUID()}-2026-11-22T01:00:00Z"

    // When the node writes its output, then the reference uses that id unchanged, followed by the execution folder
    val hostRun = runUnder(workflowId = scheduledWorkflowId)
    val reference = hostRun.output.outputs.getValue(key = "data").data.toString()
    val referencePattern = Regex(pattern = "\\{remote\\}${Regex.escape(literal = scheduledWorkflowId)}/n1/${EXECUTION_FOLDER.pattern}/output\\.data\\.parquet")
    assertTrue(reference.matches(regex = referencePattern), reference)
  }

  @Test
  fun `the node sees which execution it is, with the folder its output is stored in`() {
    // Given a run under a known workflow id
    val workflowId = "storage-${UUID.randomUUID()}"

    // When the node runs
    val hostRun = runUnder(workflowId = workflowId)

    // Then its execution context named this run, this node and the execution folder of the stored reference
    val seen = triggerNode.seenExecutions.single()
    assertNotNull(seen)
    assertEquals(workflowId, seen!!.workflowId)
    assertEquals("n1", seen.nodeId)
    assertTrue(ExecutionFolderName.isValid(name = seen.folderName), seen.folderName)
    val reference = hostRun.output.outputs.getValue(key = "data").data.toString()
    assertEquals(seen.folderName, executionFolderOf(keyOrReference = reference))
  }

  @Test
  fun `two runs of the same node under the same workflow id upload to two different keys`() {
    // Given one workflow id, used for two runs one after the other (a re-run after the first finished)
    val workflowId = "storage-${UUID.randomUUID()}"

    // When the node runs twice
    runUnder(workflowId = workflowId)
    runUnder(workflowId = workflowId)

    // Then each run uploaded into its own execution folder, so the second never overwrote the first
    val uploads = argumentCaptor<UploadFileRequest>()
    verify(mock = s3TransferManager, mode = times(numInvocations = 2)).uploadFile(uploads.capture())
    val keys = uploads.allValues.map { request -> request.putObjectRequest().key() }
    assertEquals(2, keys.toSet().size, keys.toString())
  }

  @Test
  fun `a retried attempt gets a new execution folder and the result names the attempt that succeeded`() {
    // Given a node that fails retriably on its first attempt, in a workflow that allows a retry
    maxAttempts = 2
    triggerNode.attemptsToFail = 1
    val workflowId = "storage-${UUID.randomUUID()}"

    // When the run is executed
    val hostRun = runUnder(workflowId = workflowId)

    // Then the two attempts saw two different execution folders
    val folderNames = triggerNode.seenExecutions.map { execution -> execution!!.folderName }
    assertEquals(2, folderNames.size, folderNames.toString())
    assertTrue(folderNames[0] != folderNames[1], folderNames.toString())
    // and the returned reference names the folder of the second, successful attempt
    val reference = hostRun.output.outputs.getValue(key = "data").data.toString()
    assertEquals(folderNames[1], executionFolderOf(keyOrReference = reference))
    // and only the successful attempt uploaded anything
    verify(mock = s3TransferManager, mode = times(numInvocations = 1)).uploadFile(any<UploadFileRequest>())
  }

  @Test
  fun `an unsafe workflow id fails the node before any file or storage access`() {
    // Given a run whose workflow id would leave the cache folder
    val hostRun = runUnder(workflowId = "..")

    // Then the node fails with an error output instead of a retry, and nothing is written or transferred
    val error = hostRun.output.outputs[IContinuumNodeActivity.NodeOutputSystemPort.ERROR.key]
    assertNotNull(error, "expected an error output, got ${hostRun.output.outputs.keys}")
    assertTrue(error!!.data.toString().contains("cannot be used as a storage folder"), error.data.toString())
    verify(s3TransferManager, never()).uploadFile(any<UploadFileRequest>())
    verify(s3TransferManager, never()).downloadFile(any<DownloadFileRequest>())
    assertEquals(0L, Files.list(cacheDir).use { entries -> entries.count() })
  }

  @Test
  fun `an unsafe node id fails the node before any file or storage access`() {
    // Given a safe workflow id but a node whose key would climb out of the cache root
    val workflowId = "storage-${UUID.randomUUID()}"
    val hostRun = runUnder(workflowId = workflowId, nodeId = "../../escaped")

    // Then the node fails with an error output instead of a retry
    val error = hostRun.output.outputs[IContinuumNodeActivity.NodeOutputSystemPort.ERROR.key]
    assertNotNull(error, "expected an error output, got ${hostRun.output.outputs.keys}")
    assertTrue(error!!.data.toString().contains("Node id '../../escaped' cannot be used as a storage folder"), error.data.toString())
    // and nothing is transferred, and no folder is created inside or outside the cache root
    verify(s3TransferManager, never()).uploadFile(any<UploadFileRequest>())
    verify(s3TransferManager, never()).downloadFile(any<DownloadFileRequest>())
    assertEquals(0L, Files.list(cacheDir).use { entries -> entries.count() })
    assertFalse(Files.exists(cacheDir.parent.resolve("escaped")))
  }

  @Test
  fun `the execution folder and the empty per-node folder are deleted once the attempt is over`() {
    // Given a run whose node writes an output that is uploaded
    val workflowId = "storage-${UUID.randomUUID()}"

    // When the attempt finishes
    runUnder(workflowId = workflowId)

    // Then nothing of it is left in the worker's cache, and the cache root itself stays
    verify(s3TransferManager).uploadFile(any<UploadFileRequest>())
    assertFalse(Files.exists(cacheDir.resolve("$workflowId-n1")), "the per-node folder must not outlive the attempt")
    assertTrue(Files.isDirectory(cacheDir), "the cache root is never deleted")
  }

  @Test
  fun `a per-node folder that still holds another execution's files is kept`() {
    // Given another execution of the same node that is still working in its own folder on this worker, under the
    // same flat per-node folder
    val workflowId = "storage-${UUID.randomUUID()}"
    val siblingExecutionFolder = cacheDir.resolve("$workflowId-n1")
      .resolve("20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b")
    Files.createDirectories(siblingExecutionFolder)
    Files.writeString(siblingExecutionFolder.resolve("input.data.parquet"), "in use")

    // When this attempt finishes and cleans up
    val hostRun = runUnder(workflowId = workflowId)

    // Then only its own execution folder is gone; the per-node folder and the other execution's files stay
    val ownFolder = executionFolderOf(keyOrReference = hostRun.output.outputs.getValue(key = "data").data.toString())
    assertFalse(Files.exists(cacheDir.resolve("$workflowId-n1").resolve(ownFolder)))
    assertTrue(Files.exists(siblingExecutionFolder.resolve("input.data.parquet")))
  }

  @Test
  fun `the per-node folder is deleted when the upload fails too`() {
    // Given an upload that fails
    val failedUpload = mock<FileUpload>().also { upload ->
      whenever(upload.completionFuture()).thenReturn(CompletableFuture.failedFuture(IllegalStateException("storage down")))
    }
    whenever(s3TransferManager.uploadFile(any<UploadFileRequest>())).thenReturn(failedUpload)
    val workflowId = "storage-${UUID.randomUUID()}"

    // When the attempt fails, then its execution folder and the emptied per-node folder are gone as well
    runCatching { runUnder(workflowId = workflowId) }
    assertFalse(Files.exists(cacheDir.resolve("$workflowId-n1")), "a failed attempt must not leave its folder")
  }
}
