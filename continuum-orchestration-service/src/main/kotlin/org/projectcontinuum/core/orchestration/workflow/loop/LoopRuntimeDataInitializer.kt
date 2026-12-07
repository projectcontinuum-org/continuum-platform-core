package org.projectcontinuum.core.orchestration.workflow.loop

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel

/**
 * Removes submitted loop runtime values before a workflow model becomes observable as run state.
 *
 * Iteration counts and effective limits are facts established by orchestration, not editable workflow configuration.
 * Clearing them at run start prevents a request from making a live update or stored snapshot appear authoritative.
 */
internal class LoopRuntimeDataInitializer {

  /**
   * Clears backend-owned loop runtime fields on every node before the first workflow update.
   *
   * @param workflow The submitted model that the workflow will execute.
   */
  fun clearSubmittedValues(workflow: ContinuumWorkflowModel) {
    // Runtime fields have no meaning on non-loop nodes either, so no client-supplied value survives the run boundary.
    workflow.nodes.forEach { node ->
      node.data.iterationCount = null
      node.data.maxIterations = null
    }
  }
}
