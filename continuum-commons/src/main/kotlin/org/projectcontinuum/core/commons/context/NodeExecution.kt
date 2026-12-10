package org.projectcontinuum.core.commons.context

/**
 * Identifies one execution of one node: the run it belongs to, the node, and the folder its files live in.
 *
 * The worker gives every attempt of a node (each Temporal activity attempt, so also each retry and each loop
 * iteration) its own [folderName]. The node's scratch files are kept in that folder, and the stored output reference
 * names it: `{remote}<workflowId>/<nodeId>/<folderName>/output.<port>.parquet`. A node that keeps files of its own
 * (for example results written to a local disk) can use the same three values to keep the files of different
 * executions apart.
 *
 * @param workflowId The Temporal workflow id of the run (a scheduled run's id contains `:`).
 * @param nodeId The id of the node inside the workflow.
 * @param folderName The execution folder name, unique per attempt: `<yyyyMMdd>T<HHmmssSSS>Z-<uuid v4>`, in UTC.
 */
data class NodeExecution(
  val workflowId: String,
  val nodeId: String,
  val folderName: String,
)
