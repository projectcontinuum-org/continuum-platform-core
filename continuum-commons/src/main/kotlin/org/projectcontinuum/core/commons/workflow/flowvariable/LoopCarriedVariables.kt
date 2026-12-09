package org.projectcontinuum.core.commons.workflow.flowvariable

import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.utils.FlowVariables
import org.projectcontinuum.core.commons.workflow.loop.LoopTopology

/**
 * The variables a loop carries from one iteration into the next. Pure; the orchestration service's loop runner keeps
 * the result per loop and hands it to [FlowVariableMerger] as `carriedByLoopId`. Public (not `internal`) so the
 * api-server's flow-variable preview endpoint can reuse the exact same rule when approximating a loop's carried
 * variables from a single cached-output snapshot instead of a real run's iteration history.
 *
 * After an iteration, the carried set is the previous carried set overridden by the own variables of every member of
 * the loop (at any depth, nested loops' members included) that produced outputs in that iteration, applied in the
 * loop's run order ([LoopTopology.topologicalOrder]), so on a name clash the member that runs later wins. A variable
 * set in an earlier iteration and not set again stays carried. Before the first iteration the set is empty.
 *
 * The runner clears the members' outputs between iterations, so [nodeToOutputsMap] holds exactly this iteration's
 * outputs of the members.
 */
object LoopCarriedVariables {

  fun afterIteration(
    loopId: String,
    loopTopology: LoopTopology,
    previouslyCarried: Map<String, Any>,
    nodeToOutputsMap: Map<String, Map<String, PortData>>
  ): Map<String, Any> =
    loopTopology.topologicalOrder(loopId = loopId)
      .mapNotNull { memberId -> nodeToOutputsMap[memberId] }
      .fold(initial = previouslyCarried) { carried, memberOutputs -> carried + FlowVariables.extract(memberOutputs) }
      .minus(FlowVariables.ITERATION)
}
