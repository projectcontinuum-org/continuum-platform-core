package org.projectcontinuum.core.commons.workflow

import io.temporal.workflow.QueryMethod
import io.temporal.workflow.SignalMethod
import org.projectcontinuum.core.commons.model.WorkflowSnapshot
import org.projectcontinuum.core.commons.protocol.progress.ContinuumNodeActivitySignal

/**
 * The query and signals every workflow run answers, whichever workflow type started it.
 *
 * It is deliberately not a `@WorkflowInterface`: Temporal only reads the annotated query/signal methods of such a
 * base interface and registers the workflow type from the interface that extends it. The API server and the node
 * workers address a run by its workflow id through these methods, so a full run and a partial run must expose exactly
 * the same names; declaring them once here keeps the two in step.
 */
interface IWorkflowRunControl {

  /** Current outputs of every node that finished so far, without affecting the run. */
  @QueryMethod
  fun getWorkflowSnapshot(): WorkflowSnapshot

  /** Progress (and the SCHEDULED to BUSY move) of a node, reported by the worker that executes it. */
  @SignalMethod
  fun updateNodeProgressSignal(
    continuumNodeActivitySignal: ContinuumNodeActivitySignal,
  )

  /** Sent just before a Temporal cancel so that no later status update can report a stale running state. */
  @SignalMethod
  fun notifyCancelling(reason: String? = null)

  /** Sent just before a Temporal terminate, after which no workflow code runs any more. */
  @SignalMethod
  fun notifyTerminating(reason: String? = null)
}
