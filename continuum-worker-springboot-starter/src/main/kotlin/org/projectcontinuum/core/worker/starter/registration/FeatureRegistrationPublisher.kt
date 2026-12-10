package org.projectcontinuum.core.worker.starter.registration

import jakarta.annotation.PreDestroy
import org.projectcontinuum.core.commons.registration.DelayedTaskScheduler
import org.projectcontinuum.core.commons.registration.RegistrationHeartbeat
import org.projectcontinuum.core.commons.registration.RegistrationTiming
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Keeps this worker's nodes announced in the node registry for as long as the process runs.
 *
 * Once the application is ready it reads every node's registration data once ([NodeRegistrationSnapshots]) and then
 * announces all of them immediately and again every registration interval. Each announcement carries the time to live
 * ([RegistrationTiming.ttlSeconds]): the registry hides a node whose announcement has expired, so a worker that stops
 * (or loses Kafka for longer than the time to live) disappears from the palette and returns by itself when its next
 * announcement arrives.
 *
 * One worker id is created per process and used in every announcement, so the registry sees one worker, not a new one
 * every minute. A node whose send fails does not stop the other nodes of that round, and a failed round does not stop
 * the next one. The first round logs every node at INFO; later rounds only log problems (and a DEBUG line per node).
 *
 * @property taskQueue the Temporal activity task queue this worker subscribes to.
 */
@Component
class FeatureRegistrationPublisher(
  private val snapshots: NodeRegistrationSnapshots,
  private val sender: FeatureRegistrationSender,
  timingProperties: RegistrationTimingProperties,
  @param:Qualifier(FeatureRegistrationSchedulerConfig.SCHEDULER_BEAN_NAME)
  private val scheduler: DelayedTaskScheduler,
  @param:Value("\${continuum.core.worker.node-task-queue:ACTIVITY_TASK_QUEUE}")
  private val taskQueue: String,
  private val clock: Clock = Clock.systemUTC(),
) {

  /** The timing (interval, time to live, jitter) validated at bean creation. */
  private val timing: RegistrationTiming = timingProperties.timing

  /** Identifies this process in every announcement; created once so the registry sees a single, stable worker. */
  private val workerId: String = "worker-${UUID.randomUUID()}"

  // Only touched by the scheduler's single thread once the heartbeat has started.
  private var announcedNodes: List<NodeRegistrationSnapshot> = emptyList()
  private var roundNumber = 0

  /** The running heartbeat; null until the application is ready. Also guards against a second ready event. */
  @Volatile
  private var heartbeat: RegistrationHeartbeat? = null

  /**
   * Starts announcing this worker's nodes once the application is fully started (Kafka binder ready).
   * The first round runs at once; later rounds follow every interval until shutdown.
   */
  @EventListener(ApplicationReadyEvent::class)
  fun publishFeatureRegistrations() {
    // A second ready event (for example from a child context) must not start a second heartbeat.
    if (heartbeat != null) {
      return
    }
    // Read every node's registration data once; the announcements below reuse it.
    announcedNodes = snapshots.capture()
    // Tell operators what this worker is about to register and how often.
    logger.info(
      "Registering {} node(s) of worker '{}' on task queue '{}' every {} s (valid for {} s)",
      announcedNodes.size,
      workerId,
      taskQueue,
      timing.intervalSeconds,
      timing.ttlSeconds,
    )
    // Repeat the announcement for as long as the process lives; the heartbeat keeps going after a failed round.
    val newHeartbeat = RegistrationHeartbeat(
      name = "feature registration of worker '$workerId'",
      timing = timing,
      scheduler = scheduler,
      beat = { announceAllNodes() },
    )
    heartbeat = newHeartbeat
    // Delay zero: the nodes should appear in the palette as soon as the worker is ready, not one interval later.
    newHeartbeat.start(initialDelay = Duration.ZERO)
  }

  /** Stops the repeated announcement when the application shuts down. */
  @PreDestroy
  fun stopFeatureRegistrations() {
    heartbeat?.stop()
  }

  /**
   * One round: sends one announcement for every node. Runs on the heartbeat's scheduler thread, so rounds never
   * overlap. The nodes are sent one after the other; a slow broker therefore stretches the round.
   */
  private fun announceAllNodes() {
    // Count rounds so only the first one logs per node at INFO.
    roundNumber++
    val firstRound = roundNumber == 1
    // All announcements of one round carry the same time, taken once.
    val now = clock.instant()
    var sentCount = 0
    // Build and send one message per node; a failure for one node is handled in sendOne and does not stop the loop.
    announcedNodes.forEach { node ->
      val request = FeatureRegistrationRequestFactory.create(
        snapshot = node,
        workerId = workerId,
        taskQueue = taskQueue,
        ttlSeconds = timing.ttlSeconds,
        now = now,
      )
      if (sendOne(node = node, request = request, firstRound = firstRound)) {
        sentCount++
      }
    }
    // Summarise the round: DEBUG every time, INFO once after the first round.
    logger.debug("Feature registration round {}: sent {} of {} node(s)", roundNumber, sentCount, announcedNodes.size)
    if (firstRound) {
      logger.info("Feature registration complete. Sent {} of {} node(s).", sentCount, announcedNodes.size)
    }
  }

  /**
   * Sends one node's announcement and logs the outcome.
   *
   * @return true when the binder accepted the message; false for a refused or failed send, which is simply repeated
   *   by the next round.
   */
  @Suppress("TooGenericExceptionCaught") // a misbehaving sender may throw any runtime exception; the round continues
  private fun sendOne(node: NodeRegistrationSnapshot, request: FeatureRegistrationRequest, firstRound: Boolean): Boolean {
    // The sender's contract is to never throw; the catch keeps one misbehaving implementation from skipping the
    // remaining nodes of the round.
    val result = try {
      sender.send(request = request)
    } catch (exception: RuntimeException) {
      FeatureRegistrationSendResult.Failed(exception = exception)
    }
    // Log according to the outcome: a refused send is a warning, an exception an error, success is routine.
    when (result) {
      FeatureRegistrationSendResult.Sent -> logSent(node = node, firstRound = firstRound)

      FeatureRegistrationSendResult.NotAccepted ->
        logger.warn("Feature registration of node '{}' was not accepted by the binder; it is sent again next round", node.nodeId)

      is FeatureRegistrationSendResult.Failed ->
        logger.error("Failed to publish feature registration for node: ${node.nodeId}", result.exception)
    }
    return result == FeatureRegistrationSendResult.Sent
  }

  /** Logs a successful send: INFO in the first round (one line per node at start-up), DEBUG afterwards. */
  private fun logSent(node: NodeRegistrationSnapshot, firstRound: Boolean) {
    if (firstRound) {
      logger.info("Published feature registration for node: {} ({})", node.title, node.nodeId)
    } else {
      logger.debug("Published feature registration for node: {} ({})", node.title, node.nodeId)
    }
  }

  companion object {
    private val logger = LoggerFactory.getLogger(FeatureRegistrationPublisher::class.java)
  }
}
