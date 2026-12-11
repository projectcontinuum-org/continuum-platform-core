package org.projectcontinuum.core.worker.starter.activity

import io.temporal.activity.Activity
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity
import org.projectcontinuum.core.commons.exception.NodeRuntimeException
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.utils.NodeInputReader
import org.projectcontinuum.core.commons.utils.NodeOutputWriter
import org.slf4j.LoggerFactory
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.transfer.s3.S3TransferManager
import software.amazon.awssdk.transfer.s3.model.DownloadFileRequest
import software.amazon.awssdk.transfer.s3.model.UploadFileRequest
import software.amazon.awssdk.transfer.s3.progress.LoggingTransferListener
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlin.io.path.listDirectoryEntries
import kotlin.system.measureTimeMillis

/**
 * Handles all local-file-system and S3/MinIO transfer for one node attempt: downloading inputs, uploading outputs,
 * managing the local scratch folder, and counting rows for the default flow variables.
 *
 * Extracted from [ContinuumNodeActivity] so the activity class stays focused on orchestration (node discovery,
 * execution dispatch, progress reporting, cancellation) while this collaborator owns data movement. It is a plain
 * class (not a Spring bean) because it is created per activity with the run's bucket configuration.
 *
 * @property s3TransferManager the AWS S3 transfer manager for efficient file transfers
 * @property cacheBucketName the S3/MinIO bucket name
 * @property cacheBucketBasePath the base path within the bucket for workflow data
 */
internal class NodeStorageTransfer(
  private val s3TransferManager: S3TransferManager,
  private val cacheBucketName: String,
  private val cacheBucketBasePath: String,
) {
  companion object {
    private val logger = LoggerFactory.getLogger(NodeStorageTransfer::class.java)

    /** Output file prefix pattern */
    private const val OUTPUT_FILE_PREFIX = "output."

    /** Parquet file extension */
    private const val PARQUET_EXTENSION = ".parquet"
  }

  /**
   * Downloads input data for [nodeId] from S3 to local cache, one file per port.
   *
   * Each input is downloaded from the `{remote}` reference its upstream node returned, whatever folder that reference
   * names (with or without an execution folder), into this attempt's own execution folder
   * ([NodeRunStorageLayout.inputFile]).
   *
   * @param nodeId the ID of the node being executed
   * @param inputs map of input port IDs to their [PortData] containing S3 references
   * @param storageLayout where this run's files live
   * @return map of input port IDs to [NodeInputReader] instances for reading the data
   */
  fun prepareNodeInputs(
    nodeId: String,
    inputs: Map<String, PortData>,
    storageLayout: NodeRunStorageLayout,
  ): Map<String, NodeInputReader> = inputs.mapValues { (portId, portData) ->
    val filePath = storageLayout.inputFile(nodeId = nodeId, portId = portId)

    // Always download: the execution folder is new for this attempt, and the reference may point to a different
    // object than the previous attempt or loop iteration read
    downloadFromS3(
      s3Key = portData.data.toString().removePrefix(NodeRunStorageLayout.REMOTE_DATA_PREFIX),
      destination = filePath,
    )

    NodeInputReader(filePath)
  }

  /**
   * Uploads output files from local cache to S3 and returns the [PortData] references.
   *
   * Each output is uploaded to [NodeRunStorageLayout.outputFileKey] (under the bucket base path) and referenced as
   * `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<portId>.parquet`; the api-server finds it through this
   * reference in the run record.
   *
   * Files in the folder that no writer of this attempt created: a reserved one (`$` prefix) fails the node, any other
   * is ignored with a warning. Only the ports the node created a writer for are outputs.
   *
   * @param nodeId the ID of the node that produced the outputs
   * @param nodeOutputWriter the output writer containing table specifications
   * @param storageLayout where this run's files live
   * @return map of output port IDs to [PortData] with S3 references
   */
  fun prepareNodeOutputs(
    nodeId: String,
    nodeOutputWriter: NodeOutputWriter,
    storageLayout: NodeRunStorageLayout,
  ): Map<String, PortData> {
    val nodeOutputPath = storageLayout.nodeCacheFolder(nodeId = nodeId)
    val writerPortIds = nodeOutputWriter.getPortIds()

    // Files in the folder that no writer of this attempt created: a reserved one fails the node, any other is ignored
    nodeOutputPath.listDirectoryEntries()
      .map { file -> file.fileName.toString() }
      .filter { fileName -> fileName.startsWith(OUTPUT_FILE_PREFIX) && fileName.endsWith(PARQUET_EXTENSION) }
      .map { fileName -> fileName.removePrefix(OUTPUT_FILE_PREFIX).removeSuffix(PARQUET_EXTENSION) }
      .filter { portId -> portId !in writerPortIds }
      .forEach { portId ->
        if (IContinuumNodeActivity.NodeOutputSystemPort.isSystemPort(portId)) {
          throw NodeRuntimeException(
            isRetriable = false,
            // The workflow id is nullable in Temporal 1.42 (absent only for standalone activities); report it as empty then.
            workflowId = Activity.getExecutionContext().info.workflowId ?: "",
            nodeId = nodeId,
            message = "Node '$nodeId' wrote output port '$portId'. Port ids starting with " +
              "'${IContinuumNodeActivity.NodeOutputSystemPort.SYSTEM_PORT_PREFIX}' are reserved for system keys " +
              "such as \$error and \$variable.",
          )
        }
        logger.warn(
          "Node '$nodeId' left 'output.$portId.parquet' without creating a writer for it; it is not an output and " +
            "is not uploaded. Write output ports through NodeOutputWriter.createOutputPortWriter.",
        )
      }

    // Only the ports the node created a writer for in this attempt are outputs; their table spec always exists
    return writerPortIds
      .map { portId -> portId to nodeOutputPath.resolve("$OUTPUT_FILE_PREFIX$portId$PARQUET_EXTENSION") }
      .filter { (_, outputFile) -> Files.exists(outputFile) }
      .associate { (portId, outputFile) ->
        // Upload into this attempt's execution folder and return the matching reference
        val relativeFileKey = storageLayout.outputFileKey(nodeId = nodeId, portId = portId)
        uploadToS3(outputFile, relativeFileKey)

        portId to PortData(
          tableSpec = nodeOutputWriter.getTableSpec(portId),
          data = storageLayout.remoteReference(relativeKey = relativeFileKey),
          contentType = "application/parquet",
          status = PortDataStatus.SUCCESS,
        )
      }
  }

  /**
   * Downloads a file from S3 to the local filesystem.
   *
   * The object is written to a unique temporary file next to [destination] and only moved onto [destination] once
   * the download completed, so [destination] either does not exist or holds the whole object. A retried attempt
   * that finds [destination] can therefore reuse it, and an interrupted download never leaves a truncated file there.
   */
  fun downloadFromS3(s3Key: String, destination: Path) {
    val fullKey = "$cacheBucketBasePath/$s3Key"
    val temporaryFile = destination.resolveSibling("${destination.fileName}.${UUID.randomUUID()}.tmp")
    try {
      val downloadTime = measureTimeMillis {
        s3TransferManager.downloadFile(
          DownloadFileRequest.builder()
            .getObjectRequest(GetObjectRequest.builder().bucket(cacheBucketName).key(fullKey).build())
            .destination(temporaryFile)
            .addTransferListener(LoggingTransferListener.create())
            .build(),
        ).completionFuture().get()
      }
      Files.move(temporaryFile, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
      logger.info("Downloaded '$destination' in ${downloadTime}ms")
    } finally {
      Files.deleteIfExists(temporaryFile)
    }
  }

  /** Uploads a file to S3 storage. */
  fun uploadToS3(source: Path, relativeKey: String) {
    val fullKey = "$cacheBucketBasePath/$relativeKey"
    val uploadTime = measureTimeMillis {
      s3TransferManager.uploadFile(
        UploadFileRequest.builder()
          .putObjectRequest(PutObjectRequest.builder().bucket(cacheBucketName).key(fullKey).build())
          .source(source)
          .addTransferListener(LoggingTransferListener.create())
          .build(),
      ).completionFuture().get()
    }
    logger.info("Uploaded '$source' in ${uploadTime}ms")
  }

  /**
   * Leaves [folder] existing and empty: deletes everything in it (files and sub-folders, without following links),
   * then creates it when it was missing.
   */
  fun resetNodeFolder(folder: Path) {
    deleteRecursively(folder = folder)
    Files.createDirectories(folder)
  }

  /** Deletes [folder] with everything in it, without following links. Nothing happens when it does not exist. */
  fun deleteRecursively(folder: Path) {
    if (!Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) return
    Files.walk(folder).use { entries ->
      entries.sorted(Comparator.reverseOrder()).forEach { entry -> Files.deleteIfExists(entry) }
    }
  }

  /**
   * Deletes the execution [folder] and its contents, then its enclosing per-node folder, each only when it became
   * empty and lies strictly inside the cache root. A failure is logged, never thrown: it must not replace the
   * node's result. Nothing is deleted in object storage.
   *
   * The local cache is flat: the execution folder sits directly under `<cache-storage-path>/<workflowId>-<nodeId>`,
   * with no shared workflow-id level. So there is only one enclosing folder to delete, and nothing another node could
   * be writing into concurrently: the same node's own attempts are sequential (one finishes before the next starts),
   * so the per-node folder is safe to delete when empty.
   */
  @Suppress("TooGenericExceptionCaught") // file-system cleanup can fail for any runtime reason; log and continue
  fun deleteExecutionFolder(folder: Path, cacheStoragePath: Path) {
    try {
      deleteRecursively(folder = folder)
      // Delete the single enclosing per-node folder when it is empty. There is no shared workflow folder level any
      // more, so no second folder to clean up.
      val perNodeFolder = folder.parent
      if (perNodeFolder != null && perNodeFolder.startsWith(cacheStoragePath) && perNodeFolder != cacheStoragePath) {
        runCatching { Files.deleteIfExists(perNodeFolder) }
      }
    } catch (e: RuntimeException) {
      // A failure to clean up the local cache must not replace the node's result; log and continue.
      logger.warn("Could not delete execution folder '$folder'", e)
    }
  }

  @Suppress("TooGenericExceptionCaught") // row-count reading can fail for any parquet/runtime reason; the port is left out
  fun countInputRows(nodeId: String, nodeInputs: Map<String, NodeInputReader>): Map<String, Long> {
    val inputRowCounts = LinkedHashMap<String, Long>()
    nodeInputs.forEach { (portId, inputReader) ->
      try {
        inputRowCounts[portId] = inputReader.getRowCount()
      } catch (e: RuntimeException) {
        logger.warn("Cannot count the rows of input port '$portId' of node $nodeId: ${e.message}")
      }
    }
    return inputRowCounts
  }

  /** Rows written per uploaded output port (system keys are not ports). */
  fun countOutputRows(
    nodeOutput: Map<String, PortData>,
    nodeOutputWriter: NodeOutputWriter,
  ): Map<String, Long> {
    val outputRowCounts = LinkedHashMap<String, Long>()
    org.projectcontinuum.core.commons.utils.FlowVariables.withoutSystemPorts(nodeOutput).keys.forEach { portId ->
      nodeOutputWriter.getRowCount(portId)?.let { rowCount -> outputRowCounts[portId] = rowCount }
    }
    return outputRowCounts
  }
}
