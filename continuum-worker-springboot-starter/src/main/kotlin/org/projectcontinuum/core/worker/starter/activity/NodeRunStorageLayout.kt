package org.projectcontinuum.core.worker.starter.activity

import org.projectcontinuum.core.commons.exception.NodeRuntimeException
import org.projectcontinuum.core.commons.validation.NodeIdRule
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Where the files of one run's nodes live: the local scratch folder per node, the downloaded input files and the
 * object-storage key and `{remote}` reference of each output.
 *
 * Everything is keyed by the run's Temporal **workflow id**, the id `POST /api/v1/workflow` returns and the api-server
 * reads outputs by, never by the id of a single Temporal execution:
 * - scratch folder: `<cache-storage-path>/<workflowId>/<nodeId>`
 * - input file: `<cache-storage-path>/<workflowId>/<nodeId>/input.<portId>.parquet`
 * - output key (relative to the bucket base path): `<workflowId>/<nodeId>/output.<portId>.parquet`
 * - output reference in `PortData.data`: `{remote}<workflowId>/<nodeId>/output.<portId>.parquet`
 *
 * The layout is a pure function of the workflow id, node id and port id, so a retried activity attempt writes to the
 * same key and overwrites its earlier file instead of leaving a second copy.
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
  private val cacheStoragePath: Path
) {

  companion object {
    /** Marks a `PortData.data` value as a reference to a file in object storage. */
    const val REMOTE_DATA_PREFIX = "{remote}"

    private const val INPUT_FILE_PREFIX = "input."
    private const val OUTPUT_FILE_PREFIX = "output."
    private const val PARQUET_EXTENSION = ".parquet"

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
     * - Node id: refused unless it follows [NodeIdRule] (1 to 64 letters, digits or underscores), and also by the
     *   same folder checks as the workflow id.
     *
     * The workflow id is checked first, so a run with two unsafe ids reports the workflow id.
     *
     * @param workflowId the Temporal workflow id of the run
     * @param nodeId the node being executed: checked against [NodeIdRule] and the folder checks, named in the error
     * @param cacheStoragePath the worker's local cache root
     * @throws NodeRuntimeException (not retriable) when either id is unsafe
     */
    fun forWorkflow(workflowId: String, nodeId: String, cacheStoragePath: Path): NodeRunStorageLayout {
      // The run folder must be a direct child of the cache root
      if (!isSafeFolderName(name = workflowId, parentFolder = cacheStoragePath)) {
        throw NodeRuntimeException(
          isRetriable = false,
          workflowId = workflowId,
          nodeId = nodeId,
          message = "Workflow id '$workflowId' cannot be used as a storage folder: it must not be empty, '.' or " +
            "'..', must not contain '/', '\\' or a control character and must stay inside the worker's cache folder"
        )
      }
      // The node folder must be a direct child of the run folder; checking it here fails the node before
      // the activity creates its scratch folder or downloads an input
      val layout = NodeRunStorageLayout(workflowId = workflowId, cacheStoragePath = cacheStoragePath)
      layout.requireSafeNodeId(nodeId = nodeId)
      return layout
    }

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
      } catch (invalidPath: InvalidPathException) {
        // The file system cannot represent this name, so it can never be a folder here: refuse it as unsafe
        false
      }
    }
  }

  /** The folder of this run: `<cache-storage-path>/<workflowId>`, already checked in [forWorkflow]. */
  private val runFolder: Path = cacheStoragePath.resolve(workflowId)

  /**
   * Refuses a [nodeId] that breaks the platform's node id rule ([NodeIdRule]) or could leave the run folder, with a
   * non-retriable error like an unsafe workflow id in [forWorkflow].
   *
   * The allow-list alone already rules out separators, dots and control characters; the folder check stays as
   * defence in depth, so a future change to the rule cannot silently reopen an escape. The message shows the id in
   * printable form (control characters escaped), while [NodeRuntimeException.nodeId] keeps it as it was sent.
   */
  private fun requireSafeNodeId(nodeId: String) {
    // Both checks must pass: the shared allow-list and the resolved folder staying inside the run folder
    val isSafe = NodeIdRule.isValid(nodeId = nodeId) && isSafeFolderName(name = nodeId, parentFolder = runFolder)
    if (!isSafe) {
      throw NodeRuntimeException(
        isRetriable = false,
        workflowId = workflowId,
        nodeId = nodeId,
        message = "Node id '${NodeIdRule.printable(nodeId = nodeId)}' cannot be used as a storage folder: " +
          "${NodeIdRule.RULE_DESCRIPTION}"
      )
    }
  }

  /**
   * The local scratch folder of [nodeId]: its output files are written here and its inputs downloaded here.
   *
   * @throws NodeRuntimeException (not retriable) when [nodeId] could leave the run folder
   */
  fun nodeCacheFolder(nodeId: String): Path {
    requireSafeNodeId(nodeId = nodeId)
    return runFolder.resolve(nodeId)
  }

  /**
   * The local file the input on port [portId] of [nodeId] is downloaded to.
   *
   * The port id comes from the workflow's edges, so the file must also stay a direct child of the node folder:
   * a port id with a path separator or a control character is refused like an unsafe node id.
   *
   * @throws NodeRuntimeException (not retriable) when [nodeId] or [portId] could leave the node folder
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
          "control character"
      )
    }
    return nodeFolder.resolve(fileName)
  }

  /**
   * The object-storage key of output [portId] of [nodeId], relative to the bucket base path.
   *
   * The port id is taken from a file name the node wrote into its own folder, so it cannot contain a separator.
   *
   * @throws NodeRuntimeException (not retriable) when [nodeId] could leave the run folder
   */
  fun outputFileKey(nodeId: String, portId: String): String {
    requireSafeNodeId(nodeId = nodeId)
    return "$workflowId/$nodeId/$OUTPUT_FILE_PREFIX$portId$PARQUET_EXTENSION"
  }

  /** The `PortData.data` reference downstream nodes and the api-server read the output at [relativeKey] by. */
  fun remoteReference(relativeKey: String): String = "$REMOTE_DATA_PREFIX$relativeKey"
}
