package org.projectcontinuum.gradle

import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** Pins the ecosystem defaults a feature repository inherits when it does not set its own in `continuum { }`. */
class ContinuumFeatureBaseDefaultsTest {

  @Test
  fun `the extension defaults to the current ecosystem versions`() {
    // Given a project that applies the Kotlin feature plugin without configuring the extension
    val project = ProjectBuilder.builder().build()
    project.pluginManager.apply("org.projectcontinuum.feature")

    // When the extension is read
    val extension = project.extensions.getByType(ContinuumExtension::class.java)

    // Then every default is the version the platform is built and tested with
    assertEquals("4.2.0", extension.springBootVersion.get())
    assertEquals("2026.0.0", extension.springCloudVersion.get())
    assertEquals("1.42.0", extension.temporalVersion.get())
    assertEquals("2.4.21", extension.kotlinVersion.get())
    assertEquals("3.1.8", extension.jacksonVersion.get())
    assertEquals("2.30.7", extension.awsSdkVersion.get())
    assertEquals("eclipse-temurin:25-jre", extension.jibFromImage.get())
  }

  @Test
  fun `the java toolchain is 25`() {
    // Given a project that applies the Kotlin feature plugin
    val project = ProjectBuilder.builder().build()
    project.pluginManager.apply("org.projectcontinuum.feature")

    // When the Java toolchain is read
    val toolchain = project.extensions.getByType(JavaPluginExtension::class.java).toolchain

    // Then it asks for Java 25
    assertEquals(25, toolchain.languageVersion.get().asInt())
  }
}
