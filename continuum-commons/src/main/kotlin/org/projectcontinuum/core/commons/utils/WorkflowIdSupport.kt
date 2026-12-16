package org.projectcontinuum.core.commons.utils

import io.temporal.activity.Activity
import org.projectcontinuum.core.commons.exception.NodeRuntimeException

/**
 * The run's Temporal workflow id, or a non-retriable [NodeRuntimeException] when it is null or blank.
 *
 * Temporal 1.42 declares the activity's workflow id nullable (absent only for standalone activities, which no worker
 * here runs). The id keys each run's storage folders, so a missing one would let unrelated runs share a folder or
 * fail late; fail fast instead of substituting an empty id. [purpose] completes "cannot be ..." in the message.
 */
fun requireWorkflowId(workflowId: String?, nodeId: String, purpose: String): String {
  if (workflowId.isNullOrBlank()) {
    throw NodeRuntimeException(
      isRetriable = false,
      workflowId = "",
      nodeId = nodeId,
      message = "The activity has no workflow id; $purpose cannot be resolved without one",
    )
  }
  return workflowId
}

/** [requireWorkflowId] for the activity running on the current thread. */
fun requireWorkflowId(nodeId: String, purpose: String): String =
  requireWorkflowId(Activity.getExecutionContext().info.workflowId, nodeId, purpose)
