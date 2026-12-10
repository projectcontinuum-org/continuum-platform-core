package org.projectcontinuum.core.worker.starter.registration

import org.projectcontinuum.core.commons.event.Channels
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import org.springframework.cloud.stream.function.StreamBridge
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.support.MessageBuilder
import org.springframework.stereotype.Component

/** The outcome of sending one registration message. */
sealed interface FeatureRegistrationSendResult {
  /** The binder accepted the message. */
  data object Sent : FeatureRegistrationSendResult

  /** The binder refused the message without an exception. */
  data object NotAccepted : FeatureRegistrationSendResult

  /** Sending threw; [exception] is kept for the log. */
  data class Failed(val exception: Exception) : FeatureRegistrationSendResult
}

/** Sends one registration message. Never throws: a send problem is a [FeatureRegistrationSendResult]. */
fun interface FeatureRegistrationSender {

  /** Sends [request] and reports what happened. */
  fun send(request: FeatureRegistrationRequest): FeatureRegistrationSendResult
}

/** Sends the registration to the feature registration binding, keyed by node id. */
@Component
class StreamBridgeFeatureRegistrationSender(
  private val streamBridge: StreamBridge,
) : FeatureRegistrationSender {

  @Suppress("TooGenericExceptionCaught") // the sender contract is to never throw; any runtime failure is a result
  override fun send(request: FeatureRegistrationRequest): FeatureRegistrationSendResult = try {
    // Key the Kafka record by node id so all announcements of one node land on the same partition, in order.
    val message = MessageBuilder
      .withPayload(request)
      .setHeader(KafkaHeaders.KEY, request.getNodeId())
      .build()
    // Hand it to the binder; false means the binder refused it without throwing.
    val accepted = streamBridge.send(Channels.CONTINUUM_FEATURE_REGISTRATION_OUTPUT, message)
    if (accepted) FeatureRegistrationSendResult.Sent else FeatureRegistrationSendResult.NotAccepted
  } catch (exception: RuntimeException) {
    // Turn the exception into a result so the caller's round carries on with the next node.
    FeatureRegistrationSendResult.Failed(exception = exception)
  }
}
