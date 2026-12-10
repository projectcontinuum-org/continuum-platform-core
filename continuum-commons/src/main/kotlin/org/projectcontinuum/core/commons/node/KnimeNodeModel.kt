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

abstract class KnimeNodeModel : ProcessNodeModel() {
  abstract val knimeExecutablePath: String
  abstract val knimeWorkspacesRoot: String
  abstract val knimeWorkflowRootDir: String
  abstract val knimeNodeFactoryClass: String
  abstract val knimeNodeName: String
  private val templateHelper = TemplateHelper()

  companion object {
    private const val WORKFLOW_TEMPLATE_RESOURCE_ROOT = "knime-workflow-template"
    private const val WORKFLOW_SET_TEMPLATE_FILE_NAME = "workflowset.meta.template"
    private const val WORKFLOW_METADATA_XML_TEMPLATE_FILE_NAME = "workflow-metadata.xml.template"
    private const val WORKFLOW_KNIME_TEMPLATE_FILE_NAME = "workflow.knime.template"
    private const val WORKFLOW_INPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME = "input-node-template/settings.xml.template"
    private const val WORKFLOW_OUTPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME = "output-node-template/settings.xml.template"
    private const val WORKFLOW_PROCESSING_NODE_SETTINGS_TEMPLATE_FILE_NAME =
      "processing-node-template/settings.xml.template"
    private val logger = LoggerFactory.getLogger(KnimeNodeModel::class.java)
    private val objectMapper = ObjectMapper()

    // Create a new thread pool executor service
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
    try {
      // The working folder is keyed by the run's workflow id, the same id its node outputs are stored under
      val workflowId = Activity.getExecutionContext().info.workflowId
      // Create temporary directory for the workflow
      val workflowDir = resolveWorkflowDir(workflowId = workflowId, nodeId = node.id)

      logger.info("Generating workflow at ${workflowDir.absolutePath}")

      // Render the workflow
      renderKnimeWorkflow(
        workflowDir.toPath(),
        node.data.properties!!,
      )

      // Execute the workflow
      executeKnimeWorkflow(
        workflowDir.toPath(),
        inputs,
        nodeOutputWriter,
      ).get()

      // clean up the workflow directory
//            workflowDir.deleteRecursively()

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

  // Starts knime as a process and attach to it stdio
  fun executeKnimeWorkflow(
    workflowPath: Path,
    inputs: Map<String, NodeInputReader>,
    nodeOutputWriter: NodeOutputWriter,
  ): Future<Int> {
    val inputOptions = prepareWorkflowInputOptions(
      workflowPath,
      inputs,
    )
    val outputOptions = outputPorts.keys.mapIndexed { index, portId ->
      val nodeId = inputPorts.size + index + 1
      "-option=$nodeId,outputPathOrUrl,${workflowPath.resolve("$portId.json").toFile().absolutePath},String"
    }

    val workspaceDir = File(knimeWorkspacesRoot, "knime-workspace-${Thread.currentThread().threadId()}")
    // read all the stdio of the process in a single thread
    return executor.submit<Int> {
      val command = buildKnimeCommand(workflowPath, workspaceDir, inputOptions, outputOptions)

      // argv list, no shell: paths, node ids and port ids reach KNIME verbatim and are never shell-parsed.
      val processBuilder = ProcessBuilder(command)

      processBuilder.redirectErrorStream(true)
      val process = processBuilder.start()
      logger.info("Starting KNIME process with command: {}", command)
      process.inputStream.bufferedReader().use { reader ->
        reader.lines().forEach { line ->
          logger.debug("KNIME: $line")
        }
      }
      process.waitFor()
      logger.info("KNIME process finished with exit code ${process.exitValue()}")
      if (process.exitValue() != 0) {
        throw RuntimeException("KNIME process failed with exit code ${process.exitValue()}")
      }

      workspaceDir.deleteRecursively()

      // convert the KNIME container output table to Continuum table
      outputPorts.keys.forEachIndexed { index, portId ->
        val outputFile = workflowPath.resolve("$portId.json").toFile()
        if (outputFile.exists()) {
          nodeOutputWriter.createOutputPortWriter(portId).use { writer ->
            KnimeHelper.Companion.knimeContainerOutputTableToPortOutput(
              outputFile,
              writer,
            )
          }
        } else {
          logger.warn("Output file $portId.json not found")
        }
      }

      logger.info("KNIME process finished successfully")
      process.exitValue()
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
    // Canonicalize both, so `..` segments and symlinks are resolved before the containment check
    val root = File(knimeWorkflowRootDir).canonicalFile
    val workflowDir = File(File(root, workflowId), nodeId).canonicalFile
    // The folder must be strictly inside the root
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
  ): String = prepareWorkflowInputOptions(workflowPath, inputs).joinToString(" ")

  /** Writes each input port's table to `{portId}.json` and returns one KNIME `-option=...` argument per port. */
  fun prepareWorkflowInputOptions(
    workflowPath: Path,
    inputs: Map<String, NodeInputReader>,
  ): List<String> {
    // Prepare the inputs for the workflow

    return inputPorts.keys.mapIndexed { index, portId ->
      val inputFile = workflowPath.resolve("$portId.json")
      val knimeInputsTable = KnimeHelper.Companion.continuumTableToKnimeContainerInputTable(
        inputs[portId]!!,
      )
      val knimeInputsTableJson = objectMapper.writeValueAsString(knimeInputsTable)
      inputFile.toFile().createNewFile()
      inputFile.toFile().writeText(knimeInputsTableJson)

      "-option=$index,inputPathOrUrl,${inputFile.toFile().absolutePath},String"
    }
  }

  fun renderKnimeWorkflow(
    workflowDir: Path,
    nodeProperties: Map<String, Any>,
  ) {
    // create all parent directories if not exists
    if (!workflowDir.toFile().exists()) {
      logger.info("Creating workflow directory at ${workflowDir.absolutePathString()}")
      workflowDir.toFile().mkdirs()
    }

    // Render workflowset.meta file
    renderWorkflowSet(
      workflowDir,
    )

    // Render workflow.metadata.xml file
    renderWorkflowMetadataXml(
      workflowDir,
    )

    // Render workflow.knime file
    renderWorkflowKnime(
      workflowDir,
      mapOf(
        "inputPorts" to inputPorts,
        "outputPorts" to outputPorts,
      ),
    )

    // Render input node settings file
    inputPorts.keys.forEach {
      val inputNodeDir = workflowDir.resolve(it)
      if (!inputNodeDir.toFile().exists()) {
        logger.info("Creating input node directory at ${inputNodeDir.absolutePathString()}")
        inputNodeDir.toFile().mkdirs()
      }
      renderInput(
        inputNodeDir,
      )
    }

    // Render processing node settings file
    val processingNodeDir = workflowDir.resolve("processing-node")
    if (!processingNodeDir.toFile().exists()) {
      logger.info("Creating processing node directory at ${processingNodeDir.absolutePathString()}")
      processingNodeDir.toFile().mkdirs()
    }
    renderProcessingNode(
      processingNodeDir,
      mapOf(
        "knimeNodeFactoryClass" to knimeNodeFactoryClass,
        "knimeNodeName" to knimeNodeName,
        "nodeDescription" to metadata.description,
        "nodeProperties" to nodeProperties,
      ),
    )

    // Render output node settings file
    outputPorts.keys.forEach {
      val outputNodeDir = workflowDir.resolve(it)
      if (!outputNodeDir.toFile().exists()) {
        logger.info("Creating output node directory at ${outputNodeDir.absolutePathString()}")
        outputNodeDir.toFile().mkdirs()
      }
      renderOutput(
        outputNodeDir,
      )
    }
  }

  fun renderWorkflowSet(
    workflowDir: Path,
  ) {
    // Load templates from jar resources
    val workflowSetTemplate = this::class.java.classLoader
      .getResourceAsStream(
        listOf(
          WORKFLOW_TEMPLATE_RESOURCE_ROOT,
          WORKFLOW_SET_TEMPLATE_FILE_NAME,
        ).joinToString(File.separator),
      )
      ?.bufferedReader()
      ?.use { it.readText() }
      ?: throw IllegalStateException("Workflow set template not found")
    templateHelper.loadTemplate(WORKFLOW_SET_TEMPLATE_FILE_NAME, workflowSetTemplate)
    val workflowSet = templateHelper.renderTemplate(WORKFLOW_SET_TEMPLATE_FILE_NAME, mapOf())
    val workflowSetFileName = WORKFLOW_SET_TEMPLATE_FILE_NAME
      .split(".")
      .dropLast(1)
      .joinToString(".")
    val workflowSetFile = workflowDir.resolve(
      workflowSetFileName,
    ).toFile()
    if (!workflowSetFile.exists()) {
      workflowSetFile.createNewFile()
    }
    workflowSetFile.writeText(workflowSet)
  }

  fun renderWorkflowMetadataXml(
    workflowDir: Path,
  ) {
    val workflowMetadataXmlTemplate = this::class.java.classLoader
      .getResourceAsStream(
        listOf(
          WORKFLOW_TEMPLATE_RESOURCE_ROOT,
          WORKFLOW_METADATA_XML_TEMPLATE_FILE_NAME,
        ).joinToString(File.separator),
      )
      ?.bufferedReader()
      ?.use { it.readText() }
      ?: throw IllegalStateException("Workflow metadata xml template not found")

    templateHelper.loadTemplate(WORKFLOW_METADATA_XML_TEMPLATE_FILE_NAME, workflowMetadataXmlTemplate)
    val workflowMetadataXml = templateHelper.renderTemplate(WORKFLOW_METADATA_XML_TEMPLATE_FILE_NAME, mapOf())
    val workflowMetadataXmlFileName = WORKFLOW_METADATA_XML_TEMPLATE_FILE_NAME
      .split(".")
      .dropLast(1)
      .joinToString(".")
    val workflowMetadataXmlFile = workflowDir.resolve(
      workflowMetadataXmlFileName,
    ).toFile()
    if (!workflowMetadataXmlFile.exists()) {
      workflowMetadataXmlFile.createNewFile()
    }
    workflowMetadataXmlFile.writeText(workflowMetadataXml)
  }

  fun renderWorkflowKnime(
    workflowDir: Path,
    model: Map<String, Any>,
  ) {
    val workflowKnimeTemplate = this::class.java.classLoader
      .getResourceAsStream(
        listOf(
          WORKFLOW_TEMPLATE_RESOURCE_ROOT,
          WORKFLOW_KNIME_TEMPLATE_FILE_NAME,
        ).joinToString(File.separator),
      )
      ?.bufferedReader()
      ?.use { it.readText() }
      ?: throw IllegalStateException("Workflow knime template not found")

    templateHelper.loadTemplate(WORKFLOW_KNIME_TEMPLATE_FILE_NAME, workflowKnimeTemplate)
    val workflowKnime = templateHelper.renderTemplate(WORKFLOW_KNIME_TEMPLATE_FILE_NAME, model)
    val workflowKnimeFileName = WORKFLOW_KNIME_TEMPLATE_FILE_NAME
      .split(".")
      .dropLast(1)
      .joinToString(".")
    val workflowKnimeFile = workflowDir.resolve(
      workflowKnimeFileName,
    ).toFile()
    if (!workflowKnimeFile.exists()) {
      workflowKnimeFile.createNewFile()
    }
    workflowKnimeFile.writeText(workflowKnime)
  }

  fun renderInput(
    nodeDir: Path,
  ) {
    val inputNodeSettingsTemplate = this::class.java.classLoader
      .getResourceAsStream(
        listOf(
          WORKFLOW_TEMPLATE_RESOURCE_ROOT,
          WORKFLOW_INPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME,
        ).joinToString(File.separator),
      )
      ?.bufferedReader()
      ?.use { it.readText() }
      ?: throw IllegalStateException("Input node settings template not found")
    templateHelper.loadTemplate(WORKFLOW_INPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME, inputNodeSettingsTemplate)
    val inputNodeSettings = templateHelper.renderTemplate(WORKFLOW_INPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME, mapOf())
    WORKFLOW_INPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME
      .split(".")
      .dropLast(1)
      .joinToString(".")
    val inputNodeSettingsFile = nodeDir.resolve(
      "settings.xml",
    ).toFile()
    if (!inputNodeSettingsFile.exists()) {
      inputNodeSettingsFile.createNewFile()
    }
    inputNodeSettingsFile.writeText(inputNodeSettings)
  }

  fun renderOutput(
    nodeDir: Path,
  ) {
    val outputNodeSettingsTemplate = this::class.java.classLoader
      .getResourceAsStream(
        listOf(
          WORKFLOW_TEMPLATE_RESOURCE_ROOT,
          WORKFLOW_OUTPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME,
        ).joinToString(File.separator),
      )
      ?.bufferedReader()
      ?.use { it.readText() }
      ?: throw IllegalStateException("Output node settings template not found")
    templateHelper.loadTemplate(WORKFLOW_OUTPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME, outputNodeSettingsTemplate)
    val outputNodeSettings =
      templateHelper.renderTemplate(WORKFLOW_OUTPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME, mapOf())
    WORKFLOW_OUTPUT_NODE_SETTINGS_TEMPLATE_FILE_NAME
      .split(".")
      .dropLast(1)
      .joinToString(".")
    val outputNodeSettingsFile = nodeDir.resolve(
      "settings.xml",
    ).toFile()
    if (!outputNodeSettingsFile.exists()) {
      outputNodeSettingsFile.createNewFile()
    }
    outputNodeSettingsFile.writeText(outputNodeSettings)
  }

  fun renderProcessingNode(
    nodeDir: Path,
    model: Map<String, Any>,
  ) {
    val processingNodeSettingsTemplate = getProcessingNodeSettingsTemplate()
    templateHelper.loadTemplate(
      WORKFLOW_PROCESSING_NODE_SETTINGS_TEMPLATE_FILE_NAME,
      processingNodeSettingsTemplate,
    )
    val processingNodeSettings =
      templateHelper.renderTemplate(WORKFLOW_PROCESSING_NODE_SETTINGS_TEMPLATE_FILE_NAME, model)
    WORKFLOW_PROCESSING_NODE_SETTINGS_TEMPLATE_FILE_NAME
      .split(".")
      .dropLast(1)
      .joinToString(".")
    val processingNodeSettingsFile = nodeDir.resolve(
      "settings.xml",
    ).toFile()
    if (!processingNodeSettingsFile.exists()) {
      processingNodeSettingsFile.createNewFile()
    }
    processingNodeSettingsFile.writeText(processingNodeSettings)
  }

  abstract fun getProcessingNodeSettingsTemplate(): String
}
