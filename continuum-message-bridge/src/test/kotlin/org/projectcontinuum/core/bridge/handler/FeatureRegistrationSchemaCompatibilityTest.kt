package org.projectcontinuum.core.bridge.handler

import org.apache.avro.Schema
import org.apache.avro.generic.GenericData
import org.apache.avro.generic.GenericDatumReader
import org.apache.avro.generic.GenericDatumWriter
import org.apache.avro.generic.GenericRecord
import org.apache.avro.io.DecoderFactory
import org.apache.avro.io.EncoderFactory
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.protocol.event.FeatureRegistrationRequest
import java.io.ByteArrayOutputStream
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * Pins the wire compatibility of the registration message between workers and bridges that run different
 * platform versions: a producer on the previous schema and a consumer on the current one (and the reverse) must
 * keep working through a rolling upgrade.
 */
class FeatureRegistrationSchemaCompatibilityTest {

  private val previousSchema: Schema = Schema.Parser().parse(PREVIOUS_SCHEMA_JSON)
  private val currentSchema: Schema = FeatureRegistrationRequest.getClassSchema()

  @Test
  fun `a message written with the previous schema decodes with no time to live`() {
    // Given a message written with the previous schema (no ttl field); when it is read with the current schema;
    // then the time to live is null and every other field is intact (an old worker still works with a new bridge).
    val previousRecord = previousRecord()

    val decoded = roundTrip(
      record = previousRecord,
      writerSchema = previousSchema,
      readerSchema = currentSchema,
    )

    assertNull(actual = decoded.get("ttlSeconds"))
    assertEquals(expected = "node-1", actual = decoded.get("nodeId").toString())
    assertEquals(expected = "worker-1", actual = decoded.get("workerId").toString())
    assertEquals(expected = "org.example.feature", actual = decoded.get("featureId").toString())
    assertEquals(expected = "queue-1", actual = decoded.get("taskQueue").toString())
    assertEquals(expected = "{\"title\":\"Node\"}", actual = decoded.get("nodeManifest").toString())
    assertEquals(expected = "# Docs", actual = decoded.get("documentationMarkdown").toString())
    assertEquals(expected = 1_700_000_000_000L, actual = decoded.get("registeredAtTimestampUtc"))
    assertEquals(
      expected = listOf("analytics/data"),
      actual = (decoded.get("categories") as Collection<*>).map { it.toString() },
    )
  }

  @Test
  fun `a message with a time to live decodes with the previous schema and the field is ignored`() {
    // Given a message written with the current schema including a time to live; when it is read with the previous
    // schema; then it decodes without error and the unknown field is simply not there (a new worker still works
    // with an old bridge).
    val currentRecord = currentRecord(ttlSeconds = 180)

    val decoded = roundTrip(
      record = currentRecord,
      writerSchema = currentSchema,
      readerSchema = previousSchema,
    )

    assertEquals(expected = "node-1", actual = decoded.get("nodeId").toString())
    assertEquals(expected = "worker-1", actual = decoded.get("workerId").toString())
    assertNull(actual = decoded.schema.getField("ttlSeconds"))
  }

  @Test
  fun `a message with a time to live keeps the value through the current schema`() {
    // Given a message with a 180 s time to live; when it is written and read with the current schema;
    // then the value is still 180.
    val currentRecord = currentRecord(ttlSeconds = 180)

    val decoded = roundTrip(
      record = currentRecord,
      writerSchema = currentSchema,
      readerSchema = currentSchema,
    )

    assertEquals(expected = 180, actual = decoded.get("ttlSeconds"))
  }

  @Test
  fun `the generated request builder keeps the time to live and defaults it to null`() {
    // Given the generated Avro builder; when a message is built with and without setting the time to live;
    // then the set value is kept and an unset one is null.
    val withTtl = builder().setTtlSeconds(90).build()
    val withoutTtl = builder().build()

    assertEquals(expected = 90, actual = withTtl.ttlSeconds)
    assertNull(actual = withoutTtl.ttlSeconds)
  }

  /** A generated-request builder with every required field set, but no time to live. */
  private fun builder(): FeatureRegistrationRequest.Builder = FeatureRegistrationRequest.newBuilder()
    .setNodeId("node-1")
    .setWorkerId("worker-1")
    .setFeatureId("org.example.feature")
    .setTaskQueue("queue-1")
    .setNodeManifest("{\"title\":\"Node\"}")
    .setDocumentationMarkdown("# Docs")
    .setRegisteredAtTimestampUtc(Instant.ofEpochMilli(1_700_000_000_000L))

  /** A record in the previous schema (no ttl field), filled with sample values. */
  private fun previousRecord(): GenericRecord {
    val record = GenericData.Record(previousSchema)
    record.put("nodeId", "node-1")
    record.put("workerId", "worker-1")
    record.put("featureId", "org.example.feature")
    record.put("taskQueue", "queue-1")
    record.put("nodeManifest", "{\"title\":\"Node\"}")
    record.put("documentationMarkdown", "# Docs")
    record.put("registeredAtTimestampUtc", 1_700_000_000_000L)
    record.put("categories", listOf("analytics/data"))
    record.put("extensions", emptyMap<String, String>())
    return record
  }

  /** A record in the current schema with the given time to live, filled with the same sample values. */
  private fun currentRecord(ttlSeconds: Int): GenericRecord {
    val record = GenericData.Record(currentSchema)
    record.put("nodeId", "node-1")
    record.put("workerId", "worker-1")
    record.put("featureId", "org.example.feature")
    record.put("taskQueue", "queue-1")
    record.put("nodeManifest", "{\"title\":\"Node\"}")
    record.put("documentationMarkdown", "# Docs")
    record.put("registeredAtTimestampUtc", 1_700_000_000_000L)
    record.put("categories", listOf("analytics/data"))
    record.put("extensions", emptyMap<String, String>())
    record.put("ttlSeconds", ttlSeconds)
    return record
  }

  /**
   * Encodes [record] with [writerSchema] and decodes the bytes with [readerSchema], exactly as Kafka would carry a
   * message between a producer and a consumer on different schema versions.
   */
  private fun roundTrip(
    record: GenericRecord,
    writerSchema: Schema,
    readerSchema: Schema,
  ): GenericRecord {
    val output = ByteArrayOutputStream()
    val encoder = EncoderFactory.get().binaryEncoder(output, null)
    GenericDatumWriter<GenericRecord>(writerSchema).write(record, encoder)
    encoder.flush()

    val decoder = DecoderFactory.get().binaryDecoder(output.toByteArray(), null)
    return GenericDatumReader<GenericRecord>(writerSchema, readerSchema).read(null, decoder)
  }

  companion object {
    /** The registration record as it was before the time to live field existed. */
    private const val PREVIOUS_SCHEMA_JSON = """
      {
        "type": "record",
        "name": "FeatureRegistrationRequest",
        "namespace": "org.projectcontinuum.core.protocol.event",
        "fields": [
          {"name": "nodeId", "type": "string"},
          {"name": "workerId", "type": "string"},
          {"name": "featureId", "type": "string"},
          {"name": "taskQueue", "type": "string"},
          {"name": "nodeManifest", "type": "string"},
          {"name": "documentationMarkdown", "type": "string"},
          {"name": "registeredAtTimestampUtc", "type": {"type": "long", "logicalType": "timestamp-millis"}},
          {"name": "categories", "type": {"type": "array", "items": "string"}, "default": []},
          {"name": "extensions", "type": {"type": "map", "values": "string"}, "default": {}}
        ]
      }
    """
  }
}
