package org.projectcontinuum.gradle

import io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension
import org.gradle.api.Project
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

/**
 * Guards the single protobuf-java line of the workspace. Three numbers must agree: the plugin constant, the `protobuf`
 * entry of the platform version catalog and the value the default Spring Boot BOM manages. A mismatch means a feature
 * repository would run another protobuf line than the platform modules, which fails at runtime rather than at compile
 * time.
 */
class ContinuumProtobufPinTest {

  private val protobufJavaCoordinate = "com.google.protobuf:protobuf-java"
  private val protobufJavaUtilCoordinate = "com.google.protobuf:protobuf-java-util"

  /** Returns the version `project` has managed for [coordinate] after evaluation. */
  private fun managedVersion(project: Project, coordinate: String): String? = project.extensions.getByType(DependencyManagementExtension::class.java).managedVersions[coordinate]

  @Test
  fun `a feature project resolves protobuf-java and protobuf-java-util 4_36_2 from the imported platform`() {
    // Given a project that applies the feature plugin and is evaluated (dependencies are configured after evaluation)
    val project = ProjectBuilder.builder().build()
    project.pluginManager.apply("org.projectcontinuum.feature")
    (project as ProjectInternal).evaluate()

    // When the dependency-management plugin resolves the versions managed for both protobuf artifacts
    val managedProtobufJava = managedVersion(project = project, coordinate = protobufJavaCoordinate)
    val managedProtobufJavaUtil = managedVersion(project = project, coordinate = protobufJavaUtilCoordinate)

    // Then both sit on the plugin constant, which is the literal workspace line
    assertEquals("4.36.2", managedProtobufJava)
    assertEquals("4.36.2", managedProtobufJavaUtil)
    assertEquals("4.36.2", ContinuumFeatureBase.PROTOBUF_JAVA_VERSION)
  }

  @Test
  fun `the plugin constant equals the version catalog entry`() {
    // Given the platform's version catalog, whose path the plugin build passes in as a system property
    val catalogFile = File(checkNotNull(System.getProperty("continuum.versionCatalog")) { "catalog path property missing" })

    // When the protobuf entry is read from it
    val catalogVersion = VersionCatalogReader.readVersion(catalogFile = catalogFile, versionKey = "protobuf")

    // Then it equals the plugin constant, so changing only one of the two fails the build
    assertEquals(catalogVersion, ContinuumFeatureBase.PROTOBUF_JAVA_VERSION)
  }

  @Test
  fun `the unmodified Spring Boot BOM manages the plugin constant`() {
    // Given a plain project that imports the default Spring Boot BOM and sets no protobuf property
    val project = ProjectBuilder.builder().build()
    project.pluginManager.apply("io.spring.dependency-management")
    // The BOM is fetched from the project's repositories (served by the offline Gradle cache when running offline)
    project.repositories.mavenCentral()
    project.extensions.configure(DependencyManagementExtension::class.java) {
      imports {
        mavenBom("org.springframework.boot:spring-boot-dependencies:${ContinuumFeatureBase.DEFAULT_SPRING_BOOT_VERSION}")
      }
    }

    // When the BOM's own managed protobuf-java version is resolved
    val bomVersion = managedVersion(project = project, coordinate = protobufJavaCoordinate)

    // Then it equals the plugin constant; a Spring Boot bump that moves protobuf fails here until the constant and the
    // catalog are updated deliberately
    assertEquals(ContinuumFeatureBase.PROTOBUF_JAVA_VERSION, bomVersion)
  }
}
