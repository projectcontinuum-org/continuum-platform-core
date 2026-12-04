package org.projectcontinuum.core.worker.starter.activity

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID

/**
 * Builds and recognises the name of an execution folder: the folder one attempt of one node keeps its files in.
 *
 * Every activity attempt (first run, retry, loop iteration) gets its own folder, so no attempt ever overwrites the
 * files of another, locally or in object storage. The name is `<yyyyMMdd>T<HHmmssSSS>Z-<uuid v4>`, for example
 * `20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b`:
 * - the UTC start time comes first, so the folders of one node sort by time when listed;
 * - it has no `:` (unlike ISO-8601 extended time), so it is a plain folder name on every file system and S3 key;
 * - the random UUID makes it unique even for two attempts that start in the same millisecond.
 *
 * Pure: the caller passes the instant and the UUID, so tests can fix both.
 */
object ExecutionFolderName {

  /** The pattern every execution folder name matches: UTC timestamp, `Z`, `-`, a lower-case version 4 UUID. */
  const val PATTERN_TEXT =
    "^\\d{8}T\\d{9}Z-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$"

  private val PATTERN = Regex(pattern = PATTERN_TEXT)

  /** `yyyyMMdd'T'HHmmssSSS'Z'` in UTC, whatever the offset of the instant or the zone of the JVM. */
  private val TIMESTAMP_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmssSSS'Z'").withZone(ZoneOffset.UTC)

  /**
   * The execution folder name for an attempt that started at [startedAt], made unique by [uuid].
   *
   * @param startedAt When the attempt started; rendered in UTC with millisecond precision.
   * @param uuid A random (version 4) UUID; rendered in lower case.
   * @return The folder name, matching [PATTERN_TEXT].
   */
  fun of(startedAt: Instant, uuid: UUID): String {
    val timestamp = TIMESTAMP_FORMAT.format(startedAt)
    val uniquePart = uuid.toString().lowercase()
    return "$timestamp-$uniquePart"
  }

  /**
   * True when [name] has the shape of an execution folder name ([PATTERN_TEXT]). Anything else, for example `.`,
   * `..`, a name with a separator or a control character, or an upper-case UUID, is refused.
   *
   * @param name The candidate folder name.
   */
  fun isValid(name: String): Boolean = PATTERN.matches(input = name)
}
