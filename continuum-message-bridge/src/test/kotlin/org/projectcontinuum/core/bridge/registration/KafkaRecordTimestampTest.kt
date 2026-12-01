package org.projectcontinuum.core.bridge.registration

import org.junit.jupiter.api.Test
import org.springframework.kafka.support.KafkaHeaders
import org.springframework.messaging.MessageHeaders
import java.time.Instant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull

class KafkaRecordTimestampTest {

  private fun headersOf(value: Any?): MessageHeaders {
    val headers = if (value == null) emptyMap() else mapOf<String, Any>(KafkaHeaders.RECEIVED_TIMESTAMP to value)
    return MessageHeaders(headers)
  }

  @Test
  fun `a long header is read as epoch milliseconds`() {
    // Given a header holding a Long epoch-millisecond value; when it is read; then it becomes that Instant.
    val timestamp = KafkaRecordTimestamp.from(headers = headersOf(value = 1_780_315_200_000L))

    assertEquals(Instant.ofEpochMilli(1_780_315_200_000L), timestamp)
  }

  @Test
  fun `any number type is accepted`() {
    // Given a header holding an Int rather than a Long; when it is read; then it is still taken as epoch milliseconds.
    assertEquals(Instant.ofEpochMilli(1234), KafkaRecordTimestamp.from(headers = headersOf(value = 1234)))
  }

  @Test
  fun `a missing header gives no timestamp`() {
    // Given headers without the Kafka timestamp; when it is read; then the result is null.
    assertNull(KafkaRecordTimestamp.from(headers = headersOf(value = null)))
  }

  @Test
  fun `a header that is not a number gives no timestamp`() {
    // Given a header holding text; when it is read; then the result is null (unknown), not an error.
    assertNull(KafkaRecordTimestamp.from(headers = headersOf(value = "yesterday")))
  }

  @Test
  fun `the broker's no-timestamp value gives no timestamp`() {
    // Given headers holding -1 (Kafka's "no timestamp") and 0; when they are read; then both give null.
    assertNull(KafkaRecordTimestamp.from(headers = headersOf(value = -1L)))
    assertNull(KafkaRecordTimestamp.from(headers = headersOf(value = 0L)))
  }
}
