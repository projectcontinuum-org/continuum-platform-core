package org.projectcontinuum.core.api.server.service

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The api-server's node-output cache is pruned by age, so it cannot grow without bound. */
class NodeOutputCachePrunerTest {

  @TempDir
  lateinit var cacheDir: Path

  private val now: Instant = Instant.parse("2026-12-02T12:00:00Z")

  private fun pruner(maxAge: Duration = Duration.ofHours(24)) =
    NodeOutputCachePruner(cacheDirectoryBasePath = cacheDir.toString(), maxAge = maxAge)

  /** Writes [relativePath] under the cache directory with its modified time set [age] before [now]. */
  private fun cachedFile(relativePath: String, age: Duration): Path {
    val file = cacheDir.resolve(relativePath)
    Files.createDirectories(file.parent)
    Files.writeString(file, "parquet")
    Files.setLastModifiedTime(file, FileTime.from(now.minus(age)))
    return file
  }

  @Test
  fun `files not used for longer than the max age are deleted, newer ones are kept`() {
    // Given an output read 2 days ago and one read an hour ago
    val old = cachedFile(relativePath = "wf-old/n1/output.data.parquet", age = Duration.ofDays(2))
    val recent = cachedFile(relativePath = "wf-new/n1/output.data.parquet", age = Duration.ofHours(1))

    // When the cache is pruned with a 24 h max age
    val deleted = pruner().prune(now = now)

    // Then only the old one is gone
    assertEquals(expected = 1, actual = deleted)
    assertFalse(actual = Files.exists(old))
    assertTrue(actual = Files.exists(recent))
  }

  @Test
  fun `folders left empty are deleted, the cache root is kept`() {
    // Given a run whose only output is old
    cachedFile(relativePath = "wf-old/n1/output.data.parquet", age = Duration.ofDays(2))

    // When the cache is pruned
    pruner().prune(now = now)

    // Then its node and run folders are gone, but the cache directory itself stays
    assertFalse(actual = Files.exists(cacheDir.resolve("wf-old")))
    assertTrue(actual = Files.isDirectory(cacheDir))
  }

  @Test
  fun `leftover temporary downloads of crashed requests are pruned too`() {
    // Given a temporary and a private fresh download a crashed request left behind
    val temporary = cachedFile(relativePath = "wf-1/n1/output.data.parquet.1b2c.tmp", age = Duration.ofDays(2))
    val fresh = cachedFile(relativePath = "wf-1/n1/output.data.parquet.3d4e.fresh", age = Duration.ofDays(2))

    // When the cache is pruned, then both are gone
    assertEquals(expected = 2, actual = pruner().prune(now = now))
    assertFalse(actual = Files.exists(temporary))
    assertFalse(actual = Files.exists(fresh))
  }

  @Test
  fun `a missing cache directory is not an error`() {
    val pruner = NodeOutputCachePruner(cacheDirectoryBasePath = cacheDir.resolve("never-created").toString(), maxAge = Duration.ofHours(1))

    assertEquals(expected = 0, actual = pruner.prune(now = now))
  }

  @Test
  fun `a link is not followed out of the cache directory`() {
    // Given an old file outside the cache directory and a link to its folder inside it
    val outside = Files.createTempDirectory("outside-cache")
    val target = outside.resolve("keep.parquet").also { file ->
      Files.writeString(file, "not ours")
      Files.setLastModifiedTime(file, FileTime.from(now.minus(Duration.ofDays(30))))
    }
    Files.createSymbolicLink(cacheDir.resolve("link"), outside)

    // When the cache is pruned, then the file behind the link is untouched
    pruner().prune(now = now)
    assertTrue(actual = Files.exists(target))
  }
}
