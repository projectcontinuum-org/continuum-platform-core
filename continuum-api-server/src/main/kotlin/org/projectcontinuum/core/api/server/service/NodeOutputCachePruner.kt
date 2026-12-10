package org.projectcontinuum.core.api.server.service

import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries

/**
 * Keeps the api-server's local node-output cache (`cache-directory-base-path`) from growing without bound.
 *
 * Every [Scheduled] round deletes each file under the cache directory that has not been used for [maxAge]: cached
 * outputs nobody read since (a cache hit refreshes the file's modified time, see `NodeOutputRepository`), and `.tmp` /
 * `.fresh` files a crashed request left behind. Folders left empty are
 * deleted too. A deleted output is simply downloaded again on its next read, so pruning never loses data; it only costs
 * one download. A request reading a file that is pruned at that moment still has it open, so its read completes.
 */
@Component
class NodeOutputCachePruner(
  @param:Value("\${continuum.core.api-server.cache-directory-base-path}")
  private val cacheDirectoryBasePath: String,
  @param:Value("\${continuum.core.api-server.cache-max-age:PT24H}")
  private val maxAge: Duration,
) {

  companion object {
    private val logger = LoggerFactory.getLogger(NodeOutputCachePruner::class.java)
  }

  /** Runs [prune] on the configured interval (default hourly), first one interval after start. */
  @Scheduled(
    fixedDelayString = "\${continuum.core.api-server.cache-prune-interval:PT1H}",
    initialDelayString = "\${continuum.core.api-server.cache-prune-interval:PT1H}",
  )
  fun scheduledPrune() {
    try {
      val deleted = prune()
      if (deleted > 0) {
        logger.info("Pruned {} node output cache file(s) older than {}", deleted, maxAge)
      }
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
      // A failed round must not stop the next one; any exception (I/O, security, etc.) is handled the same way.
      logger.warn("Pruning the node output cache failed", e)
    }
  }

  /**
   * Deletes every file under the cache directory last modified more than [maxAge] ago, then every folder below it
   * that is empty afterwards, measured from [now]. Links are never followed. Returns the number of files deleted.
   */
  fun prune(now: Instant = Instant.now()): Int {
    val cacheRoot = Path.of(cacheDirectoryBasePath)
    if (!Files.isDirectory(cacheRoot, LinkOption.NOFOLLOW_LINKS)) return 0
    val cutoff = FileTime.from(now.minus(maxAge))
    var deleted = 0
    Files.walk(cacheRoot).use { entries ->
      entries
        .filter { entry -> entry.isRegularFile(LinkOption.NOFOLLOW_LINKS) }
        .filter { file -> Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS) < cutoff }
        .forEach { file -> deleted += deleteIfOlder(file = file) }
    }
    deleteEmptyFolders(folder = cacheRoot, isRoot = true)
    return deleted
  }

  /** Deletes [file] if it still exists; returns 1 when it was deleted, 0 otherwise. */
  private fun deleteIfOlder(file: Path): Int = try {
    if (Files.deleteIfExists(file)) 1 else 0
  } catch (e: IOException) {
    logger.debug("Could not prune '{}'", file, e)
    0
  }

  /** Deletes the empty folders below [folder], deepest first; the cache root itself is kept. */
  private fun deleteEmptyFolders(folder: Path, isRoot: Boolean) {
    folder.listDirectoryEntries()
      .filter { entry -> entry.isDirectory(LinkOption.NOFOLLOW_LINKS) }
      .forEach { child -> deleteEmptyFolders(folder = child, isRoot = false) }
    if (!isRoot && folder.listDirectoryEntries().isEmpty()) {
      // A request may be creating a file in it right now; then it is not empty any more and stays
      runCatching { Files.deleteIfExists(folder) }
    }
  }
}
