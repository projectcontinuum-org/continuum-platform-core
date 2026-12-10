package org.projectcontinuum.core.worker.starter.activity

import org.projectcontinuum.core.commons.exception.NodeRuntimeException
import org.projectcontinuum.core.commons.validation.NodeIdRule
import org.slf4j.LoggerFactory
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Where the files of one execution of a run's node live: the local scratch folder, the downloaded input files and the
 * object-storage key and `{remote}` reference of each output.
 *
 * The LOCAL scratch folder and the OBJECT-STORAGE key now have DIFFERENT shapes, by design:
 * - **Local scratch folder** (this worker's disk only): `<cache-storage-path>/<workflowId>-<nodeId>/<executionFolder>`
 *   — a flat, per-node folder. There is no shared `<workflowId>` level between different nodes, because two different
 *   nodes of the same workflow can run concurrently on one worker and one node's cleanup must not delete a folder
 *   another node is creating its child in. The combined `<workflowId>-<nodeId>` name is unique per (workflow, node):
 *   a node id follows [NodeIdRule] (`^[A-Za-z0-9_]{1,64}$`, no `-`), so the `-` separator between the two ids is
 *   unambiguous and two pairs cannot collide after concatenation.
 * - **Object-storage key** (S3/MinIO, unchanged): `<workflowId>/<nodeId>/<executionFolder>/output.<portId>.parquet`
 *   — still three nested levels under the bucket base path, because object storage has no concurrent-folder-deletion
 *   race and the api-server's [org.projectcontinuum.core.api.server.repository.NodeOutputReferenceResolver] reads
 *   exactly this shape from the stored `{remote}` reference.
 * - **Output reference** in `PortData.data` (unchanged): `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<portId>.parquet`.
 *
 * Everything is keyed by the run's Temporal **workflow id**, the id `POST /api/v1/workflow` returns and the api-server
 * reads outputs by, never by the id of a single Temporal execution, then by the node id and the execution folder of
 * this attempt ([ExecutionFolderName]):
 * - scratch folder: `<cache-storage-path>/<workflowId>-<nodeId>/<executionFolder>`
 * - input file: `<cache-storage-path>/<workflowId>-<nodeId>/<executionFolder>/input.<portId>.parquet`
 * - output key (relative to the bucket base path): `<workflowId>/<nodeId>/<executionFolder>/output.<portId>.parquet`
 * - output reference in `PortData.data`: `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<portId>.parquet`
 *
 * Every attempt (first run, retry, loop iteration) writes into its own execution folder, so nothing is ever
 * overwritten, and nothing is deleted in object storage: each copy stays. The api-server locates an output through
 * the reference stored in the run record, so this key shape may change only together with its reader there.
 *
 * Build it with [forWorkflow], which refuses a workflow id or node id that could leave the cache folder. Both ids are
 * chosen by whoever writes or starts the workflow (the node id is the node's key in the workflow file) and both become
 * folder names and key segments, so neither may name a parent folder or contain a path separator. The node id must
 * also follow the platform's node id rule ([NodeIdRule]: 1 to 64 letters, digits or underscores), the same rule the
 * api-server applies when a workflow starts; here it is the second layer, for a run that reaches the worker without
 * that check (for example a schedule created before the rule existed). The per-node functions repeat the node id
 * check, so a caller that passes another node's id cannot escape either.
 */
class NodeRunStorageLayout private constructor(
  private val workflowId: String,
  private val nodeId: String,
  private val executionFolder: String,
  private val cacheStoragePath: Path,
) {

  companion object {
    /** Marks a `PortData.data` value as a reference to a file in object storage. */
    const val REMOTE_DATA_PREFIX = "{remote}"

    private const val INPUT_FILE_PREFIX = "input."
    private const val OUTPUT_FILE_PREFIX = "output."
    private const val PARQUET_EXTENSION = ".parquet"

    private val logger = LoggerFactory.getLogger(NodeRunStorageLayout::class.java)

    /**
     * Builds the layout of the run with [workflowId] under [cacheStoragePath], for the node [nodeId].
     *
     * Unlike Temporal's execution id, which is always a UUID, the workflow id is chosen by whoever starts the workflow,
     * and the node id is chosen by whoever writes the workflow; here both become folder names and key segments. So an
     * id that could leave its folder is refused with a non-retriable [NodeRuntimeException] before any file or
     * object-storage access.
     *
     * - Workflow id: refused when it is empty, `.`, `..`, contains `/`, `\` or a control character (such as NUL),
     *   or its folder does not resolve strictly inside the cache root or cannot be a path on this file system. Every
     *   other character is kept as is, so a scheduled run's id (`<scheduleId>-2026-11-22T01:00:00Z`) is accepted.
     * - Node id: refused unless it follows [NodeIdRule] (1 to 64 letters, digits or underscores).
     * - Combined folder name: the flat `<workflowId>-<nodeId>` name is also checked as a single folder under the cache
     *   root, so the concatenation itself cannot escape.
     *
     * - Execution folder: refused unless it has the shape [ExecutionFolderName] builds, and also by the same folder
     *   checks as the workflow id. The worker builds it itself, so this is defence in depth.
     *
     * The workflow id is checked first, then the node id, then the combined folder name, then the execution folder, so
     * a run with several unsafe values reports the first one.
     *
     * @param workflowId the Temporal workflow id of the run
     * @param nodeId the node being executed: checked against [NodeIdRule] and the folder checks, named in the error
     * @param executionFolder the execution folder of this attempt ([ExecutionFolderName.of])
     * @param cacheStoragePath the worker's local cache root
     * @throws NodeRuntimeException (not retriable) when an id or the execution folder is unsafe
     */
    fun forWorkflow(
      workflowId: String,
      nodeId: String,
      executionFolder: String,
      cacheStoragePath: Path,
    ): NodeRunStorageLayout {
      // The workflow id must be a safe single folder name; it is the first part of the flat local folder and the
      // first segment of the object-storage key
      if (!isSafeFolderName(name = workflowId, parentFolder = cacheStoragePath)) {
        failNonRetriably(
          workflowId = workflowId,
          nodeId = nodeId,
          message = "Workflow id '$workflowId' cannot be used as a storage folder: it must not be empty, '.' or " +
            "'..', must not contain '/', '\\' or a control character and must stay inside the worker's cache folder",
        )
      }
      // The node id must follow the platform's allow-list; it rejects separators, dots and control characters.
      if (!NodeIdRule.isValid(nodeId = nodeId)) {
        failNonRetriably(
          workflowId = workflowId,
          nodeId = nodeId,
          message = "Node id '${NodeIdRule.printable(nodeId = nodeId)}' cannot be used as a storage folder: " +
            "${NodeIdRule.RULE_DESCRIPTION}",
        )
      }
      // The combined flat folder name `<workflowId>-<nodeId>` must also stay a direct child of the cache root.
      // The workflow id and node id are each safe on their own, but the combined name is what the file system sees,
      // so it is checked as a whole too.
      val combinedFolderName = "$workflowId-$nodeId"
      if (!isSafeFolderName(name = combinedFolderName, parentFolder = cacheStoragePath)) {
        failNonRetriably(
          workflowId = workflowId,
          nodeId = nodeId,
          message = "The combined folder name '$combinedFolderName' cannot be used as a storage folder: it must " +
            "not be empty, '.' or '..', must not contain '/', '\\' or a control character and must stay inside " +
            "the worker's cache folder",
        )
      }
      val layout = NodeRunStorageLayout(
        workflowId = workflowId,
        nodeId = nodeId,
        executionFolder = executionFolder,
        cacheStoragePath = cacheStoragePath,
      )
      // The execution folder must be a generated name and a direct child of the flat per-node folder
      val isSafeExecutionFolder = ExecutionFolderName.isValid(name = executionFolder) &&
        isSafeFolderName(name = executionFolder, parentFolder = layout.localFolder)
      if (!isSafeExecutionFolder) {
        failNonRetriably(
          workflowId = workflowId,
          nodeId = nodeId,
          message = "Execution folder '${NodeIdRule.printable(nodeId = executionFolder)}' cannot be used as a " +
            "storage folder: it must match ${ExecutionFolderName.PATTERN_TEXT}",
        )
      }
      return layout
    }

    /**
     * Throws a non-retriable [NodeRuntimeException] naming the workflow and node. Centralising the throw keeps
     * [forWorkflow] under the throw-statement limit while every guard still fails with the same exception type.
     */
    private fun failNonRetriably(workflowId: String, nodeId: String, message: String): Nothing = throw NodeRuntimeException(
      isRetriable = false,
      workflowId = workflowId,
      nodeId = nodeId,
      message = message,
    )

    /**
     * Whether [name] can be used as one folder level under [parentFolder] without leaving it.
     *
     * The name checks reject what a file system reads as "this folder", "the parent folder" or a path, and any control
     * character (such as NUL, a tab or a line break), which no folder name needs and some file systems cannot hold.
     * The resolved check is defence in depth: after normalization the folder must still be a direct child of
     * [parentFolder]. A name the platform's file system still cannot represent makes `Path.resolve` throw
     * [InvalidPathException]; that is answered with "unsafe" too, so the caller refuses the id with its final error
     * instead of letting a plain exception through, which the activity would retry again and again.
     */
    private fun isSafeFolderName(name: String, parentFolder: Path): Boolean {
      // Names a file system reads as "this folder", "the parent folder" or a path
      val isUnsafeName = name.isEmpty() || name == "." || name == ".." || name.contains('/') || name.contains('\\')
      if (isUnsafeName) {
        return false
      }
      // Control characters are never part of a folder name; NUL in particular cannot be put in a path at all
      if (name.any { character -> character.isISOControl() }) {
        return false
      }
      // After normalization the folder must still sit directly under its parent
      return try {
        val parent = parentFolder.toAbsolutePath().normalize()
        parent.resolve(name).normalize().parent == parent
      } catch (e: InvalidPathException) {
        // The file system cannot represent this name, so it can never be a folder here. The exception
        // is intentional evidence that the name is unsafe; record it at debug and refuse the name.
        logger.debug("Path '{}' cannot be a folder under '{}': {}", name, parentFolder, e.message)
        false
      }
    }
  }

  /**
   * The flat per-node local folder: `<cache-storage-path>/<workflowId>-<nodeId>`, already checked in [forWorkflow].
   *
   * This is LOCAL CACHE ONLY — a flat folder unique to this (workflow, node) pair, with no shared `<workflowId>`
   * level between different nodes. Object storage still nests by `<workflowId>/<nodeId>/<executionFolder>` (see
   * [outputFileKey]); the two shapes are deliberately different.
   */
  private val localFolder: Path = cacheStoragePath.resolve("$workflowId-$nodeId")

  /**
   * Refuses a [nodeId] that breaks the platform's node id rule ([NodeIdRule], with a non-retriable error like an unsafe
   * workflow id in [forWorkflow].
   *
   * The flat local folder is built once from the node id the layout was constructed for, so the per-node functions do
   * not resolve the parameter [nodeId] as a child folder any more; the parameter still matters for the defence-in-depth
   * check, so a caller that passes another node's id is still rejected by the same allow-list the api-server applies
   * at start. The folder-escape check is not repeated here because the parameter no longer selects a folder level —
   * the constructor's node id already passed that check in [forWorkflow] against the combined name.
   */
  private fun requireSafeNodeId(nodeId: String) {
    if (!NodeIdRule.isValid(nodeId = nodeId)) {
      throw NodeRuntimeException(
        isRetriable = false,
        workflowId = workflowId,
        nodeId = nodeId,
        message = "Node id '${NodeIdRule.printable(nodeId = nodeId)}' cannot be used as a storage folder: " +
          "${NodeIdRule.RULE_DESCRIPTION}",
      )
    }
  }

  /**
   * The local scratch folder of this execution of [nodeId] (`<cache-storage-path>/<workflowId>-<nodeId>/<executionFolder>`):
   * its output files are written here and its inputs downloaded here.
   *
   * @throws NodeRuntimeException (not retriable) when [nodeId] could leave the flat per-node folder
   */
  fun nodeCacheFolder(nodeId: String): Path {
    requireSafeNodeId(nodeId = nodeId)
    return localFolder.resolve(executionFolder)
  }

  /**
   * The local file the input on port [portId] of [nodeId] is downloaded to.
   *
   * The port id comes from the workflow's edges, so the file must also stay a direct child of the execution folder:
   * a port id with a path separator or a control character is refused like an unsafe node id.
   *
   * @throws NodeRuntimeException (not retriable) when [nodeId] or [portId] could leave the execution folder
   */
  fun inputFile(nodeId: String, portId: String): Path {
    val nodeFolder = nodeCacheFolder(nodeId = nodeId)
    val fileName = "$INPUT_FILE_PREFIX$portId$PARQUET_EXTENSION"
    // The prefix and extension already rule out "." and "..", so only a separator, a control character or a
    // resolved escape remains
    if (!isSafeFolderName(name = fileName, parentFolder = nodeFolder)) {
      throw NodeRuntimeException(
        isRetriable = false,
        workflowId = workflowId,
        nodeId = nodeId,
        message = "Input port id '$portId' cannot be used in a file name: it must not contain '/', '\\' or a " +
          "control character",
      )
    }
    return nodeFolder.resolve(fileName)
  }

  /**
   * The object-storage key of output [portId] of [nodeId], relative to the bucket base path.
   *
   * Object storage nests by `<workflowId>/<nodeId>/<executionFolder>`, a DIFFERENT shape from the local scratch folder
   * (`<cache-storage-path>/<workflowId>-<nodeId>/<executionFolder>`). The api-server reads outputs through this key
   * shape via the `{remote}` reference, so it stays nested.
   *
   * The port id is taken from a file name the node wrote into its own folder, so it cannot contain a separator.
   *
   * @throws NodeRuntimeException (not retriable) when [nodeId] could leave the flat per-node folder
   */
  fun outputFileKey(nodeId: String, portId: String): String {
    requireSafeNodeId(nodeId = nodeId)
    return "$workflowId/$nodeId/$executionFolder/$OUTPUT_FILE_PREFIX$portId$PARQUET_EXTENSION"
  }

  /** The `PortData.data` reference downstream nodes and the api-server read the output at [relativeKey] by. */
  fun remoteReference(relativeKey: String): String = "$REMOTE_DATA_PREFIX$relativeKey"
}
