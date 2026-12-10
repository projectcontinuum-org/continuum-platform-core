package org.projectcontinuum.core.commons.node

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.utils.TemplateHelper
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Path
import kotlin.io.path.absolutePathString

/**
 * Renders the KNIME workflow files (workflowset, metadata, knime, per-node settings) from FreeMarker templates
 * loaded from classpath resources, delegating the actual template processing to [TemplateHelper].
 *
 * Extracted from [KnimeNodeModel] so the model class stays a thin run-and-execute shell and the rendering
 * logic lives in one focused, testable collaborator. Each file follows the same three-step pattern:
 * 1. Load the template text from the classpath resource at `knime-workflow-template/<templateFileName>`.
 * 2. Register it with the template helper and render it against the given data model.
 * 3. Write the rendered text to the target file, creating it if necessary.
 *
 * @property templateHelper the FreeMarker wrapper that loads and renders templates.
 */
internal class KnimeTemplateRenderer(private val templateHelper: TemplateHelper) {

  /** The resource root directory under `src/main/resources` that holds the KNIME template files. */
  private val resourceRoot = "knime-workflow-template"

  private val logger = LoggerFactory.getLogger(KnimeTemplateRenderer::class.java)

  /** The template file names for each KNIME workflow artifact. */
  private val workflowSetTemplate = "workflowset.meta.template"
  private val workflowMetadataXmlTemplate = "workflow-metadata.xml.template"
  private val workflowKnimeTemplate = "workflow.knime.template"
  private val inputNodeSettingsTemplate = "input-node-template/settings.xml.template"
  private val outputNodeSettingsTemplate = "output-node-template/settings.xml.template"
  private val processingNodeSettingsTemplate = "processing-node-template/settings.xml.template"

  /**
   * Renders every KNIME workflow file into [workflowDir]: the workflowset, metadata XML, the main `workflow.knime`
   * file, a `settings.xml` per input port, one for the processing node, and one per output port.
   *
   * @param workflowDir the target workflow directory (created if it does not exist)
   * @param inputPorts the node's input port definitions (used for the workflow.knime model and per-port dirs)
   * @param outputPorts the node's output port definitions
   * @param processingNodeModel the data model for the processing node's settings (factory class, name, description, properties)
   */
  fun renderAll(
    workflowDir: Path,
    inputPorts: Map<String, ContinuumWorkflowModel.NodePort>,
    outputPorts: Map<String, ContinuumWorkflowModel.NodePort>,
    processingNodeModel: Map<String, Any>,
  ) {
    // Create the top-level workflow directory.
    ensureDir(path = workflowDir)

    // Render workflowset.meta, workflow-metadata.xml and workflow.knime files.
    renderToFile(
      templateFileName = workflowSetTemplate,
      dataModel = emptyMap(),
      targetFile = workflowDir.resolve(stripTemplateSuffix(workflowSetTemplate)).toFile(),
    )
    renderToFile(
      templateFileName = workflowMetadataXmlTemplate,
      dataModel = emptyMap(),
      targetFile = workflowDir.resolve(stripTemplateSuffix(workflowMetadataXmlTemplate)).toFile(),
    )
    renderToFile(
      templateFileName = workflowKnimeTemplate,
      dataModel = mapOf(
        "inputPorts" to inputPorts,
        "outputPorts" to outputPorts,
      ),
      targetFile = workflowDir.resolve(stripTemplateSuffix(workflowKnimeTemplate)).toFile(),
    )

    // Render the settings.xml for each input port node.
    inputPorts.keys.forEach { portId ->
      val inputNodeDir = workflowDir.resolve(portId)
      ensureDir(path = inputNodeDir)
      renderToFile(
        templateFileName = inputNodeSettingsTemplate,
        dataModel = emptyMap(),
        targetFile = inputNodeDir.resolve("settings.xml").toFile(),
      )
    }

    // Render the settings.xml for the processing (actual KNIME) node.
    val processingNodeDir = workflowDir.resolve("processing-node")
    ensureDir(path = processingNodeDir)
    renderToFile(
      templateFileName = processingNodeSettingsTemplate,
      dataModel = processingNodeModel,
      targetFile = processingNodeDir.resolve("settings.xml").toFile(),
    )

    // Render the settings.xml for each output port node.
    outputPorts.keys.forEach { portId ->
      val outputNodeDir = workflowDir.resolve(portId)
      ensureDir(path = outputNodeDir)
      renderToFile(
        templateFileName = outputNodeSettingsTemplate,
        dataModel = emptyMap(),
        targetFile = outputNodeDir.resolve("settings.xml").toFile(),
      )
    }
  }

  /**
   * Loads a template from the classpath resource at `knime-workflow-template/[templateFileName]`,
   * renders it with [dataModel], and writes the result to [targetFile] (creating it if it does not exist).
   */
  fun renderToFile(templateFileName: String, dataModel: Map<String, Any>, targetFile: File) {
    // Load the template text from the classpath resource.
    val templateText = loadTemplateResource(templateFileName = templateFileName)
    // Register and render through the template helper.
    templateHelper.loadTemplate(templateFileName, templateText)
    val rendered = templateHelper.renderTemplate(templateFileName, dataModel)
    // Ensure the file exists, then write the rendered content.
    if (!targetFile.exists()) {
      targetFile.createNewFile()
    }
    targetFile.writeText(rendered)
  }

  /** Creates a directory (and parents) if it does not exist, logging the creation. */
  private fun ensureDir(path: Path) {
    if (!path.toFile().exists()) {
      logger.info("Creating directory at ${path.absolutePathString()}")
      path.toFile().mkdirs()
    }
  }

  /** Drops the `.template` suffix from a template file name, e.g. `workflowset.meta.template` → `workflowset.meta`. */
  private fun stripTemplateSuffix(templateFileName: String): String = templateFileName.split(".").dropLast(1).joinToString(".")

  /**
   * Loads the template text from the classpath resource at `knime-workflow-template/[templateFileName]`.
   *
   * @throws IllegalStateException when the resource is not found on the classpath (via Kotlin's `error()`).
   */
  private fun loadTemplateResource(templateFileName: String): String = this::class.java.classLoader
    .getResourceAsStream(listOf(resourceRoot, templateFileName).joinToString(File.separator))
    ?.bufferedReader()
    ?.use { it.readText() }
    ?: error("KNIME template not found: $templateFileName")
}
