package org.projectcontinuum.core.commons.node

import com.fasterxml.jackson.databind.ObjectMapper
import io.temporal.activity.Activity
import org.projectcontinuum.core.commons.exception.NodeRuntimeException
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.protocol.progress.NodeProgressCallback
import org.projectcontinuum.core.commons.utils.KnimeHelper
import org.projectcontinuum.core.commons.utils.NodeInputReader
import org.projectcontinuum.core.commons.utils.NodeOutputWriter
import org.projectcontinuum.core.commons.utils.TemplateHelper
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.absolutePathString

/**
 * Published base for nodes that run a single KNIME node in batch mode. It starts KNIME with
 * `ProcessBuilder(buildKnimeCommand(...))`: an argv list with no shell, so paths, node ids and port ids reach
 * KNIME verbatim. Never reintroduce `bash -c` or string-joined commands.
 *
 * `run` reads the run's `info.workflowId` (never the run id), and `resolveWorkflowDir(workflowId, nodeId)`
 * canonicalizes `{knimeWorkflowRootDir}/{workflowId}/{nodeId}` and throws a non-retriable [NodeRuntimeException]
 * carrying that workflow id if it is the root itself or outside it.
 *
 * The rendering of KNIME workflow files is delegated to [KnimeTemplateRenderer]; the KNIME process execution
 * is delegated to [KnimeProcessRunner]. This keeps the model class a thin run-and-execute shell. The remaining
 * size comes from the five required abstract properties and the core run/execute/resolve methods that
 * subclasses and tests depend on, so further splitting would scatter one coherent responsibility.
 */
@Suppress("LargeClass")
abstract class KnimeNodeModel : ProcessNodeModel() {
  abstract val knimeExecutablePath: String
  abstract val knimeWorkspacesRoot: String
  abstract val knimeWorkflowRootDir: String
  abstract val knimeNodeFactoryClass: String
  abstract val knimeNodeName: String

  /** FreeMarker template helper, shared with the renderer. */
  private val templateHelper = TemplateHelper()

  /** Renders KNIME workflow files from FreeMarker templates. */
  private val templateRenderer = KnimeTemplateRenderer(templateHelper = templateHelper)

  companion object {
    private val logger = LoggerFactory.getLogger(KnimeNodeModel::class.java)
    private val objectMapper = ObjectMapper()

    // A single-thread pool for running one KNIME process at a time per class loader.
    private val executor = Executors.newFixedThreadPool(
      1,
      ThreadFactory {
        val threadNumber = AtomicInteger(1)
        Thread(it, "knime-executor-${threadNumber.andIncrement}-")
      },
    )
  }

  override fun run(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, NodeInputReader>,
    nodeOutputWriter: NodeOutputWriter,
    nodeProgressCallback: NodeProgressCallback,
  ) {
    validatePropertiesOrFail(node)
    // Catch every exception so it is logged with the node id before it propagates to Temporal
    // as an activity failure. Any exception type can surface from template rendering, file I/O
    // or the KNIME process.
    @Suppress("TooGenericExceptionCaught")
    try {
      // The working folder is keyed by the run's workflow id, the same id its node outputs are stored under.
      // Temporal 1.42 declares the id nullable (absent only for standalone activities). Without an id the folder
      // would be shared by unrelated runs, so fail fast instead of using an empty id.
      val workflowId = Activity.getExecutionContext().info.workflowId ?: throw NodeRuntimeException(
        isRetriable = false,
        workflowId = "",
        nodeId = node.id,
        message = "The activity has no workflow id; the KNIME working folder cannot be resolved without one",
      )
      val workflowDir = resolveWorkflowDir(workflowId = workflowId, nodeId = node.id)

      logger.info("Generating workflow at ${workflowDir.absolutePath}")

      // Render the workflow files from templates.
      renderKnimeWorkflow(
        workflowDir = workflowDir.toPath(),
        nodeProperties = node.data.properties!!,
      )

      // Execute the KNIME batch process and wait for it to finish.
      executeKnimeWorkflow(
        workflowPath = workflowDir.toPath(),
        inputs = inputs,
        nodeOutputWriter = nodeOutputWriter,
      ).get()

      // Let the subclass run its own execute() logic (node-specific post-processing).
      execute(
        node.data.properties,
        inputs,
        nodeOutputWriter,
        nodeProgressCallback,
      )
    } catch (ex: Exception) {
      logger.error("Error while executing node ${node.id}", ex)
      throw ex
    }
  }

  /**
   * Starts KNIME as a batch process and converts its output back to Continuum table format.
   * Returns a [Future] so the caller can await completion.
   */
  fun executeKnimeWorkflow(
    workflowPath: Path,
    inputs: Map<String, NodeInputReader>,
    nodeOutputWriter: NodeOutputWriter,
  ): Future<Int> {
    // Build the per-port input option strings for the KNIME batch command.
    val inputOptions = prepareWorkflowInputOptions(
      workflowPath = workflowPath,
      inputs = inputs,
    )
    val outputOptions = outputPorts.keys.mapIndexed { index, portId ->
      val nodeId = inputPorts.size + index + 1
      "-option=$nodeId,outputPathOrUrl,${workflowPath.resolve("$portId.json").toFile().absolutePath},String"
    }

    // Delegate the process execution to the runner collaborator.
    val runner = KnimeProcessRunner(
      knimeExecutablePath = knimeExecutablePath,
      knimeWorkspacesRoot = knimeWorkspacesRoot,
      outputPorts = outputPorts,
    )
    return executor.submit<Int> {
      runner.run(
        workflowPath = workflowPath,
        inputOptions = inputOptions,
        outputOptions = outputOptions,
        nodeOutputWriter = nodeOutputWriter,
      )
    }
  }

  /**
   * Builds the KNIME batch command as an argv list (no shell). Each element is passed to the process verbatim,
   * so no quoting or escaping is needed or applied.
   */
  fun buildKnimeCommand(
    workflowPath: Path,
    workspaceDir: File,
    inputOptions: List<String>,
    outputOptions: List<String>,
  ): List<String> = buildList {
    add(knimeExecutablePath)
    add("-nosplash")
    add("-debug")
    add("--launcher.suppressErrors")
    add("-application")
    add("org.knime.product.KNIME_BATCH_APPLICATION")
    add("-data")
    add(workspaceDir.absolutePath)
    add("-reset")
    add("-consoleLog")
    add("-workflowDir=${workflowPath.absolutePathString()}")
    addAll(inputOptions)
    addAll(outputOptions)
  }

  /**
   * Resolves the KNIME working folder of one node in one run, `{knimeWorkflowRootDir}/{workflowId}/{nodeId}`.
   *
   * The folder is keyed by the run's Temporal workflow id, the id the platform stores the run's node outputs under,
   * so a retried attempt of the same node reuses the same folder. The workflow id is chosen by whoever starts the
   * workflow and the node id comes from the workflow file, so the canonical path is checked: a folder that is the
   * root itself or lies outside [knimeWorkflowRootDir] (for example a node id containing `../`) is rejected with a
   * non-retriable [NodeRuntimeException] that names the real workflow id. A scheduled run's id, which contains `:`,
   * resolves like any other id.
   *
   * @param workflowId the Temporal workflow id of the run
   * @param nodeId the id of the node in the workflow
   * @return the canonical working folder (not created here)
   */
  fun resolveWorkflowDir(workflowId: String, nodeId: String): File {
    // Canonicalize both, so `..` segments and symlinks are resolved before the containment check.
    val root = File(knimeWorkflowRootDir).canonicalFile
    val workflowDir = File(File(root, workflowId), nodeId).canonicalFile
    // The folder must be strictly inside the root.
    if (workflowDir == root || !workflowDir.toPath().startsWith(root.toPath())) {
      throw NodeRuntimeException(
        isRetriable = false,
        workflowId = workflowId,
        nodeId = nodeId,
        message = "Node id '$nodeId' resolves outside the KNIME workflow root directory",
      )
    }
    return workflowDir
  }

  @Deprecated(
    "Returns the options as one space-joined string, which is not safe to pass to a shell. " +
      "Use prepareWorkflowInputOptions and pass each element as a separate process argument.",
    ReplaceWith("prepareWorkflowInputOptions(workflowPath, inputs)"),
  )
  fun prepareWorkflowInputs(
    workflowPath: Path,
    inputs: Map<String, NodeInputReader>,
  ): String = prepareWorkflowInputOptions(workflowPath = workflowPath, inputs = inputs).joinToString(" ")

  /** Writes each input port's table to `{portId}.json` and returns one KNIME `-option=...` argument per port. */
  fun prepareWorkflowInputOptions(
    workflowPath: Path,
    inputs: Map<String, NodeInputReader>,
  ): List<String> = inputPorts.keys.mapIndexed { index, portId ->
    val inputFile = workflowPath.resolve("$portId.json")
    val knimeInputsTable = KnimeHelper.continuumTableToKnimeContainerInputTable(
      reader = inputs[portId]!!,
    )
    val knimeInputsTableJson = objectMapper.writeValueAsString(knimeInputsTable)
    inputFile.toFile().createNewFile()
    inputFile.toFile().writeText(knimeInputsTableJson)
    "-option=$index,inputPathOrUrl,${inputFile.toFile().absolutePath},String"
  }

  /**
   * Renders all the KNIME workflow files (workflowset, metadata, workflow.knime, per-node settings) from
   * FreeMarker templates, delegating to [templateRenderer].
   */
  fun renderKnimeWorkflow(
    workflowDir: Path,
    nodeProperties: Map<String, Any>,
  ) {
    templateRenderer.renderAll(
      workflowDir = workflowDir,
      inputPorts = inputPorts,
      outputPorts = outputPorts,
      processingNodeModel = mapOf(
        "knimeNodeFactoryClass" to knimeNodeFactoryClass,
        "knimeNodeName" to knimeNodeName,
        "nodeDescription" to metadata.description,
        "nodeProperties" to nodeProperties,
      ),
    )
  }

  abstract fun getProcessingNodeSettingsTemplate(): String
}
