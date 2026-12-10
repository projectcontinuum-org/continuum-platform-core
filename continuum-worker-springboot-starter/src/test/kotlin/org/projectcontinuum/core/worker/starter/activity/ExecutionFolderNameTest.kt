package org.projectcontinuum.core.worker.starter.activity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * The name of the folder one attempt of a node keeps its files in: the UTC start time to the millisecond, then a
 * random UUID, with no character a file system or S3 key could misread.
 */
class ExecutionFolderNameTest {

  private val uuid = UUID.fromString("6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b")

  @Test
  fun `the name is the UTC start time to the millisecond followed by the uuid`() {
    // Given an attempt that started at a known instant
    val startedAt = Instant.parse("2026-12-03T14:25:01.123Z")

    // When its folder name is built
    val name = ExecutionFolderName.of(startedAt = startedAt, uuid = uuid)

    // Then it is <yyyyMMdd>T<HHmmssSSS>Z-<uuid>
    assertEquals("20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b", name)
  }

  @Test
  fun `an instant given in another offset is rendered in UTC`() {
    // Given the same moment written with a +05:30 offset
    val startedAt = OffsetDateTime.of(2026, 12, 3, 19, 55, 1, 123_000_000, ZoneOffset.ofHoursMinutes(5, 30)).toInstant()

    // Then the name shows the UTC time, the same as for 14:25:01.123Z
    assertEquals("20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b", ExecutionFolderName.of(startedAt = startedAt, uuid = uuid))
  }

  @Test
  fun `a generated name has no colon and matches the published pattern`() {
    // Given a name built from the current time and a random UUID
    val name = ExecutionFolderName.of(startedAt = Instant.now(), uuid = UUID.randomUUID())

    // Then it is a plain folder name and is recognised as an execution folder
    assertFalse(name.contains(char = ':'), name)
    assertTrue(Regex(pattern = ExecutionFolderName.PATTERN_TEXT).matches(input = name), name)
    assertTrue(ExecutionFolderName.isValid(name = name), name)
  }

  @Test
  fun `the uuid is rendered in lower case`() {
    // Given a UUID whose text form could be upper case elsewhere
    val name = ExecutionFolderName.of(startedAt = Instant.EPOCH, uuid = uuid)

    // Then the name is all lower case after the timestamp
    assertEquals("19700101T000000000Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b", name)
  }

  @Test
  fun `two attempts that start in the same millisecond still get different names`() {
    // Given two attempts with the same start time
    val startedAt = Instant.parse("2026-12-03T14:25:01.123Z")

    // When each gets its own random UUID
    val first = ExecutionFolderName.of(startedAt = startedAt, uuid = UUID.randomUUID())
    val second = ExecutionFolderName.of(startedAt = startedAt, uuid = UUID.randomUUID())

    // Then the names differ
    assertNotEquals(first, second)
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "", ".", "..", "a/b", "a\u0000b",
      // upper-case UUID
      "20261203T142501123Z-6F1C2A3B-4D5E-4F60-8A7B-9C0D1E2F3A4B",
      // missing parts
      "20261203T142501123Z", "6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b", "20261203T142501123Z-",
      // seconds only, no milliseconds
      "20261203T142501Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b",
      // ISO-8601 extended time with colons
      "2026-12-03T14:25:01.123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b",
      // not a version 4 UUID
      "20261203T142501123Z-6f1c2a3b-4d5e-1f60-8a7b-9c0d1e2f3a4b",
      // a path hidden behind a valid name
      "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b/..",
    ],
  )
  fun `anything that is not a generated name is not an execution folder`(candidate: String) {
    assertFalse(ExecutionFolderName.isValid(name = candidate), candidate)
  }
}
