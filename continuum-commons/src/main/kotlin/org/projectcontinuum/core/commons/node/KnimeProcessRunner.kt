package org.projectcontinuum.core.commons.node

import org.projectcontinuum.core.commons.utils.KnimeHelper
import org.projectcontinuum.core.commons.utils.NodeOutputWriter
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Path
import kotlin.io.path.absolutePathString

/**
 * Runs a single KNIME batch process and converts its JSON output tables back to Continuum Parquet tables.
 *
 * Extracted from [KnimeNodeModel] so the process execution logic (command construction, stream reading,
 * exit-code checking, output conversion) lives in one focused collaborator, keeping the model class a
 * thin shell.
 *
 * @property knimeExecutablePath the path to the KNIME batch executable (provided by the node subclass)
 * @property knimeWorkspacesRoot the root directory for per-thread KNIME workspaces
 * @property outputPorts the node's output port definitions (for output-file resolution)
 */
internal class KnimeProcessRunner(
  private val knimeExecutablePath: String,
  private val knimeWorkspacesRoot: String,
  private val outputPorts: Map<String, *>,
) {
  private val logger = LoggerFactory.getLogger(KnimeProcessRunner::class.java)

  /**
   * Starts KNIME as a batch process, reads its stdout/stderr, checks the exit code, then converts every
   * output port's JSON file back to Continuum table format via [KnimeHelper].
   *
   * @param workflowPath the rendered KNIME workflow directory
   * @param inputOptions the per-port `-option=...` arguments for KNIME input paths
   * @param outputOptions the per-port `-option=...` arguments for KNIME output paths
   * @param nodeOutputWriter the writer that receives the converted output tables
   * @return the KNIME process exit code
   */
  fun run(
    workflowPath: Path,
    inputOptions: List<String>,
    outputOptions: List<String>,
    nodeOutputWriter: NodeOutputWriter,
  ): Int {
    val workspaceDir = File(knimeWorkspacesRoot, "knime-workspace-${Thread.currentThread().threadId()}")
    val command = buildCommand(
      workflowPath = workflowPath,
      workspaceDir = workspaceDir,
      inputOptions = inputOptions,
      outputOptions = outputOptions,
    )

    // argv list, no shell: paths, node ids and port ids reach KNIME verbatim and are never shell-parsed.
    val processBuilder = ProcessBuilder(command)
    processBuilder.redirectErrorStream(true)
    val process = processBuilder.start()
    logger.info("Starting KNIME process with command: {}", command)
    // Log every line KNIME writes to stdout/stderr so failures are visible.
    process.inputStream.bufferedReader().use { reader ->
      reader.lines().forEach { line -> logger.debug("KNIME: $line") }
    }
    process.waitFor()
    logger.info("KNIME process finished with exit code ${process.exitValue()}")
    if (process.exitValue() != 0) {
      error("KNIME process failed with exit code ${process.exitValue()}")
    }

    workspaceDir.deleteRecursively()

    // Convert each KNIME container output table to Continuum table format.
    outputPorts.keys.forEach { portId ->
      val outputFile = workflowPath.resolve("$portId.json").toFile()
      if (outputFile.exists()) {
        nodeOutputWriter.createOutputPortWriter(portId).use { writer ->
          KnimeHelper.knimeContainerOutputTableToPortOutput(
            outputFile = outputFile,
            outputPortWriter = writer,
          )
        }
      } else {
        logger.warn("Output file $portId.json not found")
      }
    }

    logger.info("KNIME process finished successfully")
    return process.exitValue()
  }

  /** Builds the KNIME batch command as an argv list (no shell). */
  private fun buildCommand(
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
}
