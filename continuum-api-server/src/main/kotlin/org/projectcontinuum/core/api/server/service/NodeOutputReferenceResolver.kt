package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.api.server.repository.NodeOutputIdRules

/**
 * Where one stored node output lives, as read from the run record's reference.
 *
 * @param executionFolder The execution folder the worker wrote the output into (one per attempt).
 */
data class StoredOutputLocation(val producerWorkflowId: String, val executionFolder: String)

/**
 * Finds a node output through the reference the worker stored in the run record, instead of recomputing its path.
 *
 * The worker gives every attempt of a node its own execution folder, so only the run record knows which folder the
 * output of the run's last attempt is in. The reference sits at `nodeToOutputMap[nodeId][outputId]["data"]` and always
 * has the shape `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<outputId>.<ext>`.
 *
 * The record is written from worker events, so the reference is not trusted: it must name the requested node and port,
 * and its execution folder must pass the same path-id rule as the URL ids. A different producer workflow id is only
 * accepted when the caller has already established that the requested run is a partial run. Anything else is treated
 * as "no output", never as a path to read. Pure (no Spring, no I/O), so it is tested on its own.
 */
object NodeOutputReferenceResolver {

  /** Prefix of every reference to a file in object storage. */
  private const val REMOTE_PREFIX = "{remote}"

  /** Segments after the prefix of a reference: workflow id, node id, execution folder, file name. */
  private const val SEGMENT_COUNT = 4

  /**
   * Returns where the output of [nodeId], port [outputId], of run [workflowId] is stored, or null when the run record
   * holds no usable reference for it.
   *
   * @param workflowId The run's workflow id from the URL (already validated).
   * @param nodeId The node id from the URL (already validated).
   * @param outputId The output port id from the URL (already validated).
   * @param fileExtension The data file extension the outputs are stored with (`parquet`).
   * @param nodeToOutputMap The run record's `nodeToOutputMap` (node id -> port id -> port data), as stored.
   * @param allowCrossRunReference Whether this run type may refer to a different producing workflow.
   * @return The location, or null for a missing, malformed or foreign reference.
   */
  @Suppress("LongParameterList")
  fun resolve(
    workflowId: String,
    nodeId: String,
    outputId: String,
    fileExtension: String,
    nodeToOutputMap: Map<String, Any>,
    allowCrossRunReference: Boolean = false,
  ): StoredOutputLocation? {
    // Read the stored reference: node -> port -> "data"; anything that is not a string (a `$variable` map, an
    // error object) is not a file reference
    val portsOfNode = nodeToOutputMap[nodeId] as? Map<*, *> ?: return null
    val portData = portsOfNode[outputId] as? Map<*, *> ?: return null
    val reference = portData["data"] as? String ?: return null
    if (!reference.startsWith(prefix = REMOTE_PREFIX)) {
      return null
    }

    // Split into segments; only the 4-segment shape (workflow id, node id, execution folder, file name) is accepted
    val segments = reference.removePrefix(prefix = REMOTE_PREFIX).split("/")
    if (segments.size != SEGMENT_COUNT) {
      return null
    }

    // The reference must name exactly the run, node and port of the request
    val expectedFileName = "output.$outputId.$fileExtension"
    val producerWorkflowId = segments.first()
    val namesTheRequestedOutput =
      (allowCrossRunReference || producerWorkflowId == workflowId) &&
        NodeOutputIdRules.isValidWorkflowId(value = producerWorkflowId) &&
        segments[1] == nodeId && segments.last() == expectedFileName
    if (!namesTheRequestedOutput) {
      return null
    }

    // The execution folder must pass the path-id rule before it becomes a path
    val executionFolder = segments[2]
    if (!NodeOutputIdRules.isValidPathId(value = executionFolder)) {
      return null
    }
    return StoredOutputLocation(producerWorkflowId = producerWorkflowId, executionFolder = executionFolder)
  }
}
