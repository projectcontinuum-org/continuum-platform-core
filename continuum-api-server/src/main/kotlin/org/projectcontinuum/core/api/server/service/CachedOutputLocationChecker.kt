package org.projectcontinuum.core.api.server.service

import org.projectcontinuum.core.api.server.repository.NodeOutputIdRules
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.validation.WorkflowIssue

/**
 * Answers whether [ownedBy] owns the run [workflowId]. A run that does not exist is simply not owned, so a caller
 * cannot tell "someone else's" from "never existed".
 */
fun interface RunOwnershipLookup {
  fun isOwnedBy(workflowId: String, ownedBy: String): Boolean
}

/**
 * Checks the cached outputs a caller sends with a partial run request before the server trusts them.
 *
 * Why: the worker downloads whatever location a cached table output names. Without this check a caller could name a
 * file of another tenant's run (or any key of the bucket) and have it read into their own run. So every cached output
 * must be exactly what a finished run of the caller produced:
 * - a table output (a string `data`) is a location `{remote}<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet`
 *   with exactly those four segments after the prefix, no empty, `.` or `..` segment, a `<nodeId>` equal to the
 *   node the output is sent for, a `<port>` equal to the port it is sent under, and a `<workflowId>` that is a run
 *   owned by the caller;
 * - a flow variable output (a JSON object `data`) is only allowed on the `$variable` port; it holds no location;
 * - a failed output (status `FAILED`, or the `$error` port) is rejected: it is not a reusable result.
 *
 * A location in the right shape whose run is another tenant's and one whose run does not exist give the **same**
 * message, so the check cannot be used to find out which workflow ids exist. Pure apart from [runOwnership]; it makes
 * one lookup per distinct workflow id of the request, however many outputs name it.
 *
 * @param runOwnership ownership lookup, backed by the run repository in production
 */
class CachedOutputLocationChecker(
  private val runOwnership: RunOwnershipLookup,
) {

  companion object {
    /** Prefix of every reference to a file in object storage. */
    const val REMOTE_PREFIX = "{remote}"

    /** The port that carries a node's flow variables as a JSON object. */
    const val VARIABLE_PORT = "\$variable"

    /** The port that carries the error of a failed node. */
    const val ERROR_PORT = "\$error"

    private const val FILE_EXTENSION = "parquet"

    /** Segments after the prefix: workflow id, node id, execution folder, file name. */
    private const val SEGMENT_COUNT = 4
  }

  /**
   * Checks every cached output of the request.
   *
   * @param nodeToOutputsMap cached outputs: node id -> port id -> port data, as sent by the caller
   * @param ownedBy the caller (`x-continuum-user-id`)
   * @return one issue per rejected output, naming the node and port; empty when every output is acceptable
   */
  fun check(
    nodeToOutputsMap: Map<String, Map<String, PortData>>,
    ownedBy: String,
  ): List<WorkflowIssue> {
    // Ownership answers are remembered per workflow id so a request with many outputs of one run asks once
    val ownershipByWorkflowId = mutableMapOf<String, Boolean>()
    val issues = mutableListOf<WorkflowIssue>()

    for ((nodeId, ports) in nodeToOutputsMap) {
      for ((portId, portData) in ports) {
        val problem = problemOf(
          nodeId = nodeId,
          portId = portId,
          portData = portData,
          isOwned = { workflowId ->
            ownershipByWorkflowId.getOrPut(key = workflowId) {
              runOwnership.isOwnedBy(workflowId = workflowId, ownedBy = ownedBy)
            }
          },
        )
        if (problem != null) {
          issues += WorkflowIssue(message = "Cached output '$portId' of node '$nodeId' $problem", node = nodeId)
        }
      }
    }
    return issues
  }

  /** The reason one output is rejected (text that continues "Cached output ... of node ... "), or null when fine. */
  private fun problemOf(
    nodeId: String,
    portId: String,
    portData: PortData,
    isOwned: (String) -> Boolean,
  ): String? {
    // A failed result was never a usable output of a run
    if (portData.status == PortDataStatus.FAILED || portId == ERROR_PORT) {
      return "is the result of a failed node and cannot be reused."
    }

    return when (val data = portData.data) {
      // Flow variables: a JSON object, only on the variable port; nothing in it is read from storage
      is Map<*, *> ->
        if (portId == VARIABLE_PORT) null else "has object data, which only the '$VARIABLE_PORT' port may carry."

      // A table: the location decides everything
      is String -> locationProblem(nodeId = nodeId, portId = portId, location = data, isOwned = isOwned)

      else -> "has data that is neither a stored table location nor flow variables."
    }
  }

  /** The reason a table [location] is rejected, or null when it is well formed and names one of the caller's runs. */
  private fun locationProblem(
    nodeId: String,
    portId: String,
    location: String,
    isOwned: (String) -> Boolean,
  ): String? {
    val malformed = "has an invalid location; expected " +
      "'$REMOTE_PREFIX<workflowId>/<nodeId>/<executionFolder>/output.<port>.$FILE_EXTENSION' of this node and port."

    // The prefix and the exact segment shape
    val segments = if (!location.startsWith(prefix = REMOTE_PREFIX)) {
      null
    } else {
      location.removePrefix(prefix = REMOTE_PREFIX).split("/")
    }
    if (segments == null || segments.size != SEGMENT_COUNT) {
      return malformed
    }
    val workflowId = segments[0]
    val locationNodeId = segments[1]
    val executionFolder = segments[2]
    val fileName = segments[3]

    // Every segment is an allow-listed id (no '..', no separators) and names this node and port
    val isShapeValid = NodeOutputIdRules.isValidWorkflowId(value = workflowId) &&
      locationNodeId == nodeId &&
      NodeOutputIdRules.isValidPathId(value = executionFolder) &&
      fileName == "output.$portId.$FILE_EXTENSION"
    if (!isShapeValid) {
      return malformed
    }

    // The run must be the caller's. Not owned and nonexistent share one message on purpose.
    return if (!isOwned(workflowId)) {
      "does not point to an output of one of your runs."
    } else {
      null
    }
  }
}
