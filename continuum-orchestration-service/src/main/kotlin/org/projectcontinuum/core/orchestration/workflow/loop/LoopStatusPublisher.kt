package org.projectcontinuum.core.orchestration.workflow.loop

import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity.NodeOutputSystemPort
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel.NodeStatus
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.protocol.progress.NodeProgress
import org.projectcontinuum.core.commons.utils.FlowVariables

/**
 * The terminal display data of a finished loop, grouped so the publish call stays within the parameter-count limit.
 *
 * @param status The final node status (SUCCESS, WARNING, FAILED, SKIPPED).
 * @param message Human-readable terminal message for the progress text.
 * @param iterationCount The most recently entered iteration (0 when none began).
 * @param maxIterations The effective validated limit, or null when settings never validated.
 * @param carriedIntoLastIteration The display-only `$variable` the last iteration's entry members received (omitted when empty).
 */
data class LoopTerminalState(
  val status: NodeStatus,
  val message: String,
  val iterationCount: Int,
  val maxIterations: Int?,
  val carriedIntoLastIteration: Map<String, Any>,
)

/**
 * Writes a loop's run display into the model the status events carry: `data.status` (BUSY while iterating, then
 * SUCCESS, WARNING, FAILED or SKIPPED), structured iteration and effective-limit counts, `data.nodeProgress`
 * (`Iteration <k> of <max>`, then the final message), the display-only `$variable` (what the entry members of the
 * last iteration received; omitted when empty) and, for a failed loop, `$error` in the errors map, which also fails
 * the run.
 */
internal class LoopStatusPublisher(private val context: LoopRunContext) {

  /** Publishes the count only after the history guard has admitted this iteration. */
  fun iterationStarted(loopId: String, iteration: Int, maxIterations: Int) {
    val loop = context.node(nodeId = loopId)
    context.setNodeStatus(loop, NodeStatus.BUSY)
    loop.data.iterationCount = iteration
    loop.data.maxIterations = maxIterations
    loop.data.nodeProgress = NodeProgress(
      progressPercentage = iteration * 100 / maxIterations,
      message = "Iteration $iteration of $maxIterations",
    )
  }

  /**
   * Publishes the last entered count and effective limit with a successful or warning terminal state.
   * [terminalState] carries the status, message, counts and carried variables of the finished loop.
   */
  fun finished(loopId: String, terminalState: LoopTerminalState) {
    val loop = context.node(nodeId = loopId)
    context.setNodeStatus(loop, terminalState.status)
    loop.data.iterationCount = terminalState.iterationCount
    loop.data.maxIterations = terminalState.maxIterations
    loop.data.nodeProgress = NodeProgress(progressPercentage = 100, message = terminalState.message)
    if (terminalState.carriedIntoLastIteration.isNotEmpty()) {
      context.nodeToOutputsMap[loopId] = mapOf(
        NodeOutputSystemPort.VARIABLE.key to FlowVariables.toPortData(variables = terminalState.carriedIntoLastIteration),
      )
    }
  }

  /**
   * Publishes the last entered count and any validated limit with the failure message.
   * An invalid start has no validated maximum and therefore publishes null.
   */
  fun failed(loopId: String, message: String, iterationCount: Int, maxIterations: Int?) {
    val loop = context.node(nodeId = loopId)
    context.setNodeStatus(loop, NodeStatus.FAILED)
    loop.data.iterationCount = iterationCount
    loop.data.maxIterations = maxIterations
    loop.data.nodeProgress = NodeProgress(
      progressPercentage = iterationCount * 100 / (maxIterations ?: 1),
      message = message,
    )
    context.nodeErrorsMap[loopId] = mapOf(
      NodeOutputSystemPort.ERROR.key to PortData(
        tableSpec = emptyList(),
        data = message,
        contentType = "text/plain",
        status = PortDataStatus.FAILED,
      ),
    )
  }

  /** Records zero entered iterations when an incoming path prevents the loop from starting. */
  fun skippedBeforeStart(loopId: String, iterationCount: Int, maxIterations: Int?) {
    val loop = context.node(nodeId = loopId)
    context.setNodeStatus(loop, NodeStatus.SKIPPED)
    loop.data.iterationCount = iterationCount
    loop.data.maxIterations = maxIterations
  }

  /** The loop was skipped after it started, with [message] saying why; a skipped loop is not a failure. */
  fun skipped(loopId: String, message: String, iterationCount: Int, maxIterations: Int?) {
    val loop = context.node(nodeId = loopId)
    context.setNodeStatus(loop, NodeStatus.SKIPPED)
    loop.data.iterationCount = iterationCount
    loop.data.maxIterations = maxIterations
    loop.data.nodeProgress = NodeProgress(progressPercentage = 100, message = message)
  }

  /** Marks every node inside [loopId] that has not run SKIPPED (for zero iterations, a skipped or failed start). */
  fun skipUntouchedDescendants(loopId: String) {
    context.topology.descendants(loopId = loopId).forEach { nodeId ->
      val node = context.node(nodeId = nodeId)
      val untouched = node.data.status == null &&
        !context.nodeToOutputsMap.containsKey(nodeId) &&
        !context.nodeErrorsMap.containsKey(nodeId)
      if (untouched) {
        context.setNodeStatus(node, NodeStatus.SKIPPED)
        // A nested loop skipped without starting reports no iteration and has no validated effective limit.
        if (context.topology.isLoop(nodeId = nodeId)) {
          node.data.iterationCount = 0
          node.data.maxIterations = null
        }
      }
    }
  }
}
