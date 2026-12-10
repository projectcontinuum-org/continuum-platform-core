package org.projectcontinuum.core.bridge.handler

import org.projectcontinuum.core.bridge.model.NodeRegistration
import org.projectcontinuum.core.bridge.registration.ExpiryDecision
import org.projectcontinuum.core.bridge.registration.KafkaRecordTimestamp
import org.projectcontinuum.core.bridge.registration.RegistrationExpiryPolicy
import org.projectcontinuum.core.bridge.service.NodeTreeSyncService
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.messaging.Message
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Clock
import java.time.Instant
import java.util.function.Consumer

/**
 * Stores every node registration in the node registry.
 *
 * A registration is repeated by its worker every interval, so the per-message logs are DEBUG; only problems (a
 * clamped time to live, a missing record timestamp, a failure) are logged above that. When the registration is stored
 * is decided by [RegistrationExpiryPolicy]: the registry lists a node only while its expiry is in the future, and a
 * replayed message that has already expired on arrival is not stored at all. `lastSeenAt` is the processing time and
 * is informational only; the expiry is what hides a node.
 */
@Component
class FeatureRegistrationHandler(
  private val nodeTreeSyncService: NodeTreeSyncService,
  private val objectMapper: ObjectMapper,
  private val expiryPolicy: RegistrationExpiryPolicy,
  private val clock: Clock = Clock.systemUTC(),
) {

  companion object {
    private val logger = LoggerFactory.getLogger(FeatureRegistrationHandler::class.java)
  }

  /**
   * Builds the consumer bean Spring Cloud Stream binds to the feature registration topic. The bean name (the
   * [Bean] annotation value) is what Spring Cloud Stream's function definition references; the method name is kept
   * different from the class name to avoid confusion.
   *
   * Failures are caught and logged so one bad message cannot stop the consumer; the worker repeats the announcement
   * at its next interval.
   */
  @Bean("continuum-core-event-FeatureRegistration-input")
  // A consumer boundary catch-all: any failure in one message (bad payload, database down) must not stop the
  // consumer, because the worker repeats the announcement at its next interval. Catching the broad Exception
  // base is intentional here — this is the last line of defence before the Kafka consumer loop.
  @Suppress("TooGenericExceptionCaught")
  fun handleRegistration(): Consumer<Message<FeatureRegistrationRequest>> = Consumer { message ->
    try {
      handle(message = message)
    } catch (e: Exception) {
      // A consumer boundary catch-all: any failure in one message (bad payload, database down) must not stop the
      // consumer, because the worker repeats the announcement at its next interval.
      logger.error("Error processing feature registration message", e)
    }
  }

  /** Processes one registration message: decide its expiry, then store the node under its category paths. */
  private fun handle(message: Message<FeatureRegistrationRequest>) {
    // Read the payload and take one processing time for the whole message.
    val request = message.payload
    val now = clock.instant()

    logger.debug(
      "Received feature registration: node='{}', taskQueue='{}', worker='{}'",
      request.getNodeId(),
      request.getTaskQueue(),
      request.getWorkerId(),
    )

    // Decide the expiry first: a replayed message that has already expired is skipped without parsing its manifest.
    val expiry = resolveExpiry(message = message, request = request, now = now)
    if (expiry is ExpiryDecision.AlreadyExpired) {
      logger.debug("Skipped registration of node '{}': its time to live ended at {}", request.getNodeId(), expiry.expiredAt)
      return
    }

    // Read the node's display title from its manifest; the registry stores the manifest text itself unchanged.
    val nodeManifest = request.nodeManifest.toString()
    val nodeData = objectMapper.readValue(nodeManifest, ContinuumWorkflowModel.NodeData::class.java)
    // Store the node under every category path of the message. A legacy message (no time to live) is stored with
    // no expiry, which keeps the node resolvable by id but unlisted.
    nodeTreeSyncService.sync(
      registration = NodeRegistration(
        nodeId = request.nodeId,
        name = nodeData.title,
        taskQueue = request.taskQueue,
        workerId = request.workerId,
        featureId = request.featureId,
        nodeManifest = nodeManifest,
        documentationMarkdown = request.documentationMarkdown.toString(),
        extensions = request.extensions.toString(),
        registeredAt = request.registeredAtTimestampUtc,
        lastSeenAt = now,
        expiresAt = (expiry as? ExpiryDecision.ExpiresAt)?.instant,
      ),
      categories = request.categories.map { it.toString() },
    )

    logger.debug(
      "Synced node tree entries for node: {} on taskQueue '{}'",
      request.getNodeId(),
      request.getTaskQueue(),
    )
  }

  /**
   * Works out the expiry of the message and logs what an operator should know about it.
   *
   * @return the policy's decision for this message (expiry, no expiry, or already expired).
   */
  private fun resolveExpiry(
    message: Message<FeatureRegistrationRequest>,
    request: FeatureRegistrationRequest,
    now: Instant,
  ): ExpiryDecision {
    // The broker's record time is what the expiry is counted from (not the processing time, which a replay delays).
    val recordTimestamp = KafkaRecordTimestamp.from(headers = message.headers)
    // Warn only when it matters: a legacy message has no time to live, so a missing record time changes nothing.
    if (request.ttlSeconds != null && recordTimestamp == null) {
      logger.warn(
        "Registration of node '{}' has no Kafka record timestamp; its time to live is counted from now",
        request.getNodeId(),
      )
    }
    // The rules themselves (clamping, future timestamps, replays) live in the pure policy class.
    val decision = expiryPolicy.decide(ttlSeconds = request.ttlSeconds, recordTimestamp = recordTimestamp, now = now)
    // A time to live outside the allowed range was changed: say so, with the value the producer asked for.
    if (decision is ExpiryDecision.ExpiresAt && decision.clampedFrom != null) {
      logger.warn(
        "Registration of node '{}' asked for a time to live of {} s, which is outside the allowed range; " +
          "the node is listed until {}",
        request.getNodeId(),
        decision.clampedFrom,
        decision.instant,
      )
    }
    return decision
  }
}
