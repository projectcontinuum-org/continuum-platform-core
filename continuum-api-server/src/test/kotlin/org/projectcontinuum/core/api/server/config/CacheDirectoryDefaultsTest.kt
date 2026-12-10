package org.projectcontinuum.core.api.server.config

import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull

/**
 * The api-server and a worker on the same machine must not share a cache folder by default: the api-server would
 * serve a file the worker is still writing, and each side's cleanup (the worker's node-folder delete, the api-server's
 * pruner) would delete the other's files.
 */
class CacheDirectoryDefaultsTest {

  /** The default of `${'$'}{ENV:default}` on the line of [key] in the YAML file at [path]. */
  private fun defaultOf(path: Path, key: String): String {
    val line = Files.readAllLines(path).firstOrNull { line -> line.trimStart().startsWith("$key:") }
    assertNotNull(actual = line, message = "$key not found in $path")
    val match = Regex("""\$\{[A-Z0-9_]+:([^}]+)}""").find(line)
    assertNotNull(actual = match, message = "$key in $path has no \${ENV:default} value")
    return match.groupValues[1].trim()
  }

  @Test
  fun `the api-server and the worker default to different cache folders, neither inside the other`() {
    val apiServerDefault = Path.of(
      defaultOf(path = Path.of("src/main/resources/application.yml"), key = "cache-directory-base-path"),
    ).normalize()
    val workerConfig = Path.of(System.getProperty("continuum.test.worker-starter-config"))
    val workerDefault = Path.of(defaultOf(path = workerConfig, key = "cache-storage-path")).normalize()

    assertNotEquals(illegal = apiServerDefault, actual = workerDefault)
    assertFalse(actual = workerDefault.startsWith(apiServerDefault), message = "$workerDefault is inside $apiServerDefault")
    assertFalse(actual = apiServerDefault.startsWith(workerDefault), message = "$apiServerDefault is inside $workerDefault")
  }
}
