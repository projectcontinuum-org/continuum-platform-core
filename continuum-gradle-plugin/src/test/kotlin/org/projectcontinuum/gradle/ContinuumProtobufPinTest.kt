package org.projectcontinuum.gradle

import io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.testfixtures.ProjectBuilder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/**
 * Guards the protobuf boundary for feature workers: the Spring Boot 4.2 BOM manages protobuf-java 4.x, but workers
 * must stay on 3.25.8. The pin only works when it is set before the BOM is imported.
 */
class ContinuumProtobufPinTest {

  @Test
  fun `a feature project resolves protobuf-java 3_25_8 from the imported platform`() {
    // Given a project that applies the feature plugin and is evaluated (dependencies are configured after evaluation)
    val project = ProjectBuilder.builder().build()
    project.pluginManager.apply("org.projectcontinuum.feature")
    (project as ProjectInternal).evaluate()

    // When the dependency-management plugin resolves the version managed for protobuf-java
    val managed = project.extensions.getByType(DependencyManagementExtension::class.java)
      .managedVersions["com.google.protobuf:protobuf-java"]

    // Then the pin won over the Spring Boot BOM's own 4.x value
    assertEquals("3.25.8", managed)
    assertEquals("3.25.8", ContinuumFeatureBase.PROTOBUF_JAVA_VERSION)
  }
}
