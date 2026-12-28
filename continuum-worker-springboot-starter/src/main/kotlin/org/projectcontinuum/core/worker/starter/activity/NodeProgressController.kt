package org.projectcontinuum.core.worker.starter.activity

import io.temporal.activity.Activity
import io.temporal.activity.ActivityExecutionContext
import io.temporal.client.ActivityCompletionException
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.protocol.progress.ContinuumNodeActivitySignal
import org.projectcontinuum.core.commons.protocol.progress.NodeProgress
import org.projectcontinuum.core.commons.protocol.progress.NodeProgressCallback
import org.projectcontinuum.core.commons.protocol.progress.StageStatus
import org.projectcontinuum.core.commons.utils.requireWorkflowId
import org.projectcontinuum.core.commons.workflow.IContinuumWorkflow
import org.slf4j.LoggerFactory
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Manages progress reporting and background heartbeats for a single node activity attempt.
 *
 * Extracted from [ContinuumNodeActivity] so the activity class stays focused on orchestration. This collaborator
 * owns two concerns:
 * - **Rate-limited progress callbacks**: the callback reports 0%, 100% and stage changes immediately, and
 *   intermediate updates only after the configured rate-limit interval, to avoid bloating Temporal workflow history.
 * - **Background heartbeat scheduler**: a daemon thread sends periodic heartbeats so Temporal does not consider the
 *   activity dead during long-running node operations that never call `report()`.
 *
 * Both also deliver Temporal cancellation: a heartbeat or a `report()` call that throws [ActivityCompletionException]
 * interrupts the activity thread so the node stops, and the exception is rethrown so Temporal records the
 * cancellation.
 *
 * @property progressReportRateLimitMs minimum milliseconds between progress reports
 * @property heartbeatIntervalMs interval in milliseconds for background heartbeats
 */
internal class NodeProgressController(
  private val progressReportRateLimitMs: Long,
  private val heartbeatIntervalMs: Long,
) {
  companion object {
    private val logger = LoggerFactory.getLogger(NodeProgressController::class.java)
  }

  /**
   * Carries a Temporal cancellation (or timeout / worker shutdown) seen by a heartbeat to the activity thread.
   *
   * Heartbeats are how Temporal delivers cancellation: [ActivityExecutionContext.heartbeat] throws an
   * [ActivityCompletionException]. The background scheduler runs on its own thread, so on its first such
   * exception it interrupts the activity thread — a node blocked in I/O, `Process.waitFor` or `Thread.sleep`
   * stops — and the activity rethrows the exception so Temporal records the cancellation, even when the node
   * swallowed the interrupt or the exception from [NodeProgressCallback.report].
   *
   * @param activityThread the thread running the node, so a heartbeat cancellation can interrupt it
   */
  internal class ActivityCancellation(private val activityThread: Thread) {
    private val lock = Any()
    private var exception: ActivityCompletionException? = null
    private var closed = false
    private var interrupted = false

    /** Records [e]; with [interrupt], interrupts the activity thread unless the activity already finished. */
    fun cancel(e: ActivityCompletionException, interrupt: Boolean) {
      synchronized(lock) {
        // Only the first cancellation counts, and nothing happens once the activity has finished.
        if (closed || exception != null) return
        exception = e
        if (interrupt) {
          interrupted = true
          activityThread.interrupt()
        }
      }
    }

    fun rethrowIfCancelled() {
      synchronized(lock) { exception }?.let { throw it }
    }

    /** Ends the activity: no later interrupts; clears the one sent so it does not leak into the next task on this thread. */
    fun close() = synchronized(lock) {
      closed = true
      if (interrupted) Thread.interrupted()
    }
  }

  /**
   * Starts a background scheduler that sends periodic heartbeats to Temporal.
   *
   * This ensures the activity stays alive even during long-running operations where the node doesn't call
   * [NodeProgressCallback.report] for extended periods (e.g., downloading a large model, long training steps).
   *
   * A heartbeat failing with [ActivityCompletionException] (activity cancelled, timed out or the worker shutting
   * down) is handed to [cancellation], which stops the node; other failures are logged and retried on the next tick.
   *
   * @param nodeId the ID of the node being executed (for logging)
   * @param activityContext the activity execution context captured on the activity thread
   * @param cancellation receives a cancellation seen by a heartbeat
   * @return the scheduler, which must be shut down when execution completes
   */
  @Suppress("TooGenericExceptionCaught") // heartbeat failures cover all SDK runtime errors; no common superclass exists
  fun startHeartbeatScheduler(
    nodeId: String,
    activityContext: ActivityExecutionContext,
    cancellation: ActivityCancellation,
  ): ScheduledExecutorService {
    val scheduler = Executors.newSingleThreadScheduledExecutor { runnable ->
      Thread(runnable, "heartbeat-$nodeId").apply { isDaemon = true }
    }

    scheduler.scheduleAtFixedRate({
      try {
        activityContext.heartbeat("heartbeat for node $nodeId")
        logger.debug("Background heartbeat sent for node: $nodeId")
      } catch (e: ActivityCompletionException) {
        logger.warn("Stopping node $nodeId: ${e.javaClass.simpleName} from heartbeat")
        cancellation.cancel(e, interrupt = true)
        scheduler.shutdown()
      } catch (e: RuntimeException) {
        logger.warn("Failed to send background heartbeat for node $nodeId: ${e.message}")
      }
    }, heartbeatIntervalMs, heartbeatIntervalMs, TimeUnit.MILLISECONDS)

    return scheduler
  }

  /**
   * Creates a rate-limited progress callback for reporting node execution progress.
   *
   * The callback always reports 0% (start) and 100% (completion), stage status changes, and intermediate updates
   * only if [progressReportRateLimitMs] has elapsed. Every call also sends a heartbeat to Temporal to keep the
   * activity alive.
   *
   * The heartbeat runs on the node's own thread, so a cancellation it reports is thrown straight into the node and
   * also recorded in [cancellation], in case the node catches it.
   *
   * @param nodeId the ID of the node being executed
   * @param executionStartTime when the node's own execution started (set just before the node runs)
   * @param cancellation receives a cancellation seen by a heartbeat
   * @return a [NodeProgressCallback] instance
   */
  fun createProgressCallback(
    nodeId: String,
    executionStartTime: AtomicLong,
    cancellation: ActivityCancellation,
  ): NodeProgressCallback {
    val lastReportTime = AtomicLong(0)
    val lastReportedStages = AtomicReference<Map<String, StageStatus>?>(null)

    return object : NodeProgressCallback {
      override fun report(nodeProgress: NodeProgress) {
        val now = System.currentTimeMillis()
        val startTime = executionStartTime.get()
        val elapsed = if (startTime > 0) now - startTime else 0

        // Preserve last known stage status when reporting 100% without stage info
        val effectiveStageStatus = if (nodeProgress.progressPercentage == 100 && nodeProgress.stageStatus == null) {
          lastReportedStages.get()
        } else {
          nodeProgress.stageStatus
        }
        val progressWithDuration = nodeProgress.copy(
          totalDurationMs = elapsed,
          stageStatus = effectiveStageStatus,
        )

        // Always send a heartbeat to Temporal to keep the activity alive.
        // This is independent of rate limiting - heartbeats are cheap and
        // prevent Temporal from thinking the activity is dead.
        try {
          Activity.getExecutionContext().heartbeat(progressWithDuration)
        } catch (e: ActivityCompletionException) {
          cancellation.cancel(e, interrupt = false)
          throw e
        }

        val lastTime = lastReportTime.get()
        val currentStages = progressWithDuration.stageStatus
        val previousStages = lastReportedStages.get()
        val stageChanged = currentStages != null && currentStages != previousStages

        val shouldReport = progressWithDuration.progressPercentage == 0 ||
          progressWithDuration.progressPercentage == 100 ||
          stageChanged ||
          (now - lastTime) >= progressReportRateLimitMs

        if (!shouldReport) {
          logger.debug("Skipping progress report (rate limited) - Node: $nodeId, Progress: ${progressWithDuration.progressPercentage}%")
          return
        }

        lastReportTime.set(now)
        lastReportedStages.set(currentStages)
        logger.info("Progress report - Node: $nodeId, Progress: ${progressWithDuration.progressPercentage}%, Message: ${progressWithDuration.message}")

        sendProgressSignal(nodeId, progressWithDuration)
      }

      override fun report(progressPercentage: Int) {
        report(NodeProgress(progressPercentage))
      }
    }
  }

  /** Tells the workflow this node's activity has started. Best effort: a failed signal must not fail the node. */
  @Suppress("TooGenericExceptionCaught") // a failed signal can come from any part of the Temporal client stack
  fun reportBusy(nodeId: String) {
    try {
      Activity.getExecutionContext().workflowClient.newWorkflowStub(
        IContinuumWorkflow::class.java,
        requireWorkflowId(nodeId = nodeId, purpose = "the BUSY signal target"),
      ).updateNodeProgressSignal(
        ContinuumNodeActivitySignal(
          nodeId = nodeId,
          nodeProgress = NodeProgress(progressPercentage = 0),
          nodeStatus = ContinuumWorkflowModel.NodeStatus.BUSY,
        ),
      )
    } catch (e: RuntimeException) {
      // Best effort: a failed BUSY signal must not fail the node, only log a warning.
      logger.warn("Failed to report BUSY for node $nodeId: ${e.message}")
    }
  }

  /** Sends a progress signal to the parent workflow. */
  private fun sendProgressSignal(nodeId: String, nodeProgress: NodeProgress) {
    Activity.getExecutionContext().workflowClient.newWorkflowStub(
      IContinuumWorkflow::class.java,
      requireWorkflowId(nodeId = nodeId, purpose = "the progress signal target"),
    ).updateNodeProgressSignal(
      continuumNodeActivitySignal = ContinuumNodeActivitySignal(
        nodeId = nodeId,
        nodeProgress = nodeProgress,
      ),
    )
  }

  /**
   * Creates a cancellation handle for the current activity thread. The handle is used by both the heartbeat
   * scheduler and the progress callback to deliver cancellation to the activity thread.
   */
  fun createCancellation(): ActivityCancellation = ActivityCancellation(Thread.currentThread())
}
