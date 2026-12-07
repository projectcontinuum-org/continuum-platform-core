package org.projectcontinuum.core.orchestration.workflow.loop

/**
 * Clears what one iteration of a loop left behind, so the next iteration starts clean: for every node inside the loop
 * (nested loops included) its outputs, errors, status, progress and structured loop counts; for every edge inside the
 * loop its runtime data (delivered or broken) and its animation. Nested loops start again from scratch (their run
 * states are dropped by [LoopRunner]). Edges entering or leaving the loop are untouched.
 */
internal class LoopReset(private val context: LoopRunContext) {

  /** Clears every descendant's prior runtime data before the enclosing loop admits another iteration. */
  fun beforeNextIteration(loopId: String) {
    // Remove execution results and runtime presentation so the next pass cannot expose the previous nested run.
    context.topology.descendants(loopId = loopId).forEach { nodeId ->
      context.nodeToOutputsMap.remove(nodeId)
      context.nodeErrorsMap.remove(nodeId)
      val node = context.node(nodeId = nodeId)
      node.data.status = null
      node.data.nodeProgress = null
      node.data.iterationCount = null
      node.data.maxIterations = null
    }

    // Reset only edges internal to the loop; incoming/outgoing workflow connections remain intact.
    context.topology.edgesInside(loopId = loopId).forEach { edge ->
      edge.data = null
      edge.animated = false
    }
  }
}
