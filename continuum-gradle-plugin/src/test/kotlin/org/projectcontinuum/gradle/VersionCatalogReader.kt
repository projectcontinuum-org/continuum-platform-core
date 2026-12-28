package org.projectcontinuum.gradle

import java.io.File

/**
 * Test helper that reads a single entry of the `[versions]` section of a Gradle version catalog (a toml file).
 *
 * It has one job: return the quoted value of `key = "value"`. No toml library is used because none is available for
 * the test classpath and the catalog entries read here are plain string assignments.
 */
object VersionCatalogReader {

  /**
   * Returns the version string assigned to [versionKey] in [catalogFile].
   *
   * @throws IllegalStateException when the key is not present, so a renamed catalog entry fails the test loudly.
   */
  fun readVersion(catalogFile: File, versionKey: String): String {
    // Match a line of the form `key = "value"`; the key is quoted for the regex so dots or dashes are literal
    val assignment = Regex(pattern = "^${Regex.escape(versionKey)}\\s*=\\s*\"([^\"]+)\"", option = RegexOption.MULTILINE)
    val match = assignment.find(input = catalogFile.readText())
    return checkNotNull(match) { "No version entry '$versionKey' found in ${catalogFile.path}" }.groupValues[1]
  }
}
