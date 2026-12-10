package org.projectcontinuum.core.orchestration.workflow.partial

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.workflow.partial.PartialRunPlan
import org.projectcontinuum.core.commons.workflow.partial.PartialRunPlanner
import org.projectcontinuum.core.commons.workflow.partial.PartialRunRequestValidator

/**
 * What a partial run starts from, once its request has been accepted.
 *
 * @property seededOutputs the outputs that exist before the run starts: the reused ones of required nodes and the
 *   untouched ones of nodes that are not requested. Outputs of a required loop that runs are not in it (the loop re-runs); a reused loop keeps them.
 * @property executeNodeIds the nodes that will run; only these need an activity stub
 */
internal data class PreparedPartialRun(
  val seededOutputs: Map<String, Map<String, PortData>>,
  val executeNodeIds: Set<String>,
)

/**
 * Turns a partial run request into the starting state of the run: validates it, plans it and marks the model. It does
 * all of that before any activity stub is created and before any status is published, so a rejected request leaves no
 * trace beyond the failure itself.
 */
internal class PartialRunPreparer(
  private val planner: PartialRunPlanner = PartialRunPlanner(),
  // Built from the same planner by default, so the plan the validator judged is the plan the run executes
  private val validator: PartialRunRequestValidator = PartialRunRequestValidator(planner = planner),
  private val marker: PartialRunMarker = PartialRunMarker(),
) {

  /**
   * Prepares the run.
   *
   * @param workflow the whole workflow model; its node statuses are set according to the plan
   * @param cachedOutputs outputs that already exist, keyed by node id; never changed
   * @param targetNodeId the node whose result is wanted
   * @throws io.temporal.failure.ApplicationFailure non-retryable, of type [InvalidPartialRequest.TYPE], when the
   *   request is invalid
   */
  fun prepare(
    workflow: ContinuumWorkflowModel,
    cachedOutputs: Map<String, Map<String, PortData>>,
    targetNodeId: String,
  ): PreparedPartialRun {
    // Reject an invalid request before anything else happens
    val violations = validator.validate(workflow = workflow, nodeToOutputsMap = cachedOutputs, targetNodeId = targetNodeId)
    if (violations.isNotEmpty()) throw InvalidPartialRequest.failure(violations = violations)

    // Decide what runs, what is reused and what is left out, then write that onto the model
    val plan = planner.plan(workflow = workflow, cachedOutputs = cachedOutputs, targetNodeId = targetNodeId)
    marker.mark(workflow = workflow, plan = plan)

    // Stale outputs of a required loop (or of a node that runs again) are dropped;
    // all other cached outputs carry into the run (copied)
    val droppedIds = (plan.droppedLoopSeedIds + plan.droppedStaleOutputIds).toSet()
    val seededOutputs = cachedOutputs.filterKeys { nodeId -> nodeId !in droppedIds }
    return PreparedPartialRun(seededOutputs = seededOutputs, executeNodeIds = plan.executeNodeIds.toSet())
  }
}
