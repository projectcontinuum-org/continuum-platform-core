package org.projectcontinuum.core.orchestration.registration

import org.projectcontinuum.core.commons.event.Channels
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.support.MessageBuilder
import java.time.Instant

/** The result of one registration send. */
sealed interface RegistrationSendResult {
  /** The binder accepted the message. */
  data object Sent : RegistrationSendResult

  /** The binder refused the message without an exception. */
  data object NotAccepted : RegistrationSendResult

  /** Sending threw; [exception] is kept for the log. */
  data class Failed(val exception: Exception) : RegistrationSendResult
}

/** Why a send did not succeed, for log messages. */
internal fun RegistrationSendResult.describe(): String = when (this) {
  is RegistrationSendResult.Failed -> exception.message ?: exception.javaClass.simpleName
  RegistrationSendResult.NotAccepted -> "not accepted by the binder"
  RegistrationSendResult.Sent -> "sent"
}

/** Sends one built-in node registration. Never throws. */
fun interface RegistrationSender {

  /**
   * Sends the registration of [definition].
   *
   * @param workerId the worker id of this start, the same for every send of one process.
   * @param registeredAt the time of this announcement.
   * @param ttlSeconds how long the registry keeps listing the node after this message.
   */
  fun send(
    definition: BuiltinNodeDefinition,
    workerId: String,
    registeredAt: Instant,
    ttlSeconds: Int,
  ): RegistrationSendResult
}

/**
 * One send of one built-in node registration: a `FeatureRegistrationRequest` on the feature registration binding,
 * keyed by node id, exactly like a feature worker's registration.
 */
class BuiltinNodeRegistrationSender(
  private val streamBridge: StreamBridge,
) : RegistrationSender {

  // A broad catch is intentional here: this sender must never throw, so every exception type is caught and returned
  // as a Failed result for the caller (retry or heartbeat) to decide what to do with it.
  @Suppress("TooGenericExceptionCaught")
  override fun send(
    definition: BuiltinNodeDefinition,
    workerId: String,
    registeredAt: Instant,
    ttlSeconds: Int,
  ): RegistrationSendResult = try {
    // Build the Avro message for this node and announcement.
    val request = BuiltinNodeRegistrationRequests.build(
      definition = definition,
      workerId = workerId,
      registeredAt = registeredAt,
      ttlSeconds = ttlSeconds,
    )
    // Key by node id, as a worker does, so all announcements of one node stay in order on one partition.
    val message = MessageBuilder
      .withPayload(request)
      .setHeader(KafkaHeaders.KEY, request.getNodeId())
      .build()
    // Send; a refusal by the binder is a result, not an exception.
    val accepted = streamBridge.send(Channels.CONTINUUM_FEATURE_REGISTRATION_OUTPUT, message)
    if (accepted) RegistrationSendResult.Sent else RegistrationSendResult.NotAccepted
  } catch (exception: Exception) {
    // Never throw: the caller (retry or heartbeat) decides what a failure means, so every exception type is caught here.
    RegistrationSendResult.Failed(exception = exception)
  }
}
