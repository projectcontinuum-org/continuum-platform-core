package org.projectcontinuum.core.bridge.registration

import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.MessageHeaders
import java.time.Instant

/**
 * Reads the time the broker recorded for a Kafka record from the message headers.
 *
 * The expiry of a registration is counted from this time and not from when the bridge happens to process the message,
 * so a bridge that was down and replays a backlog still expires old announcements on time. The header is set by the
 * Kafka consumer; a missing, non-numeric or "no timestamp" (negative) value is reported as null.
 */
object KafkaRecordTimestamp {

  /**
   * @param headers the headers of the consumed message.
   * @return the record time, or null when the header is missing, not a number, or not a positive epoch value.
   */
  fun from(headers: MessageHeaders): Instant? {
    // Only a number counts; anything else (absent, text) means "unknown".
    val epochMillis = (headers[KafkaHeaders.RECEIVED_TIMESTAMP] as? Number)?.toLong() ?: return null
    // Kafka uses -1 for "no timestamp"; zero is not a real record time either.
    return if (epochMillis > 0) Instant.ofEpochMilli(epochMillis) else null
  }
}
