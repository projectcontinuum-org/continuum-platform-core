pluginManagement {
  repositories {
    gradlePluginPortal()
    mavenCentral()
  }
  plugins {
    kotlin("jvm") version "2.2.0"
    kotlin("plugin.spring") version "2.2.0"
    kotlin("plugin.jpa") version "2.2.0"
  }
}

// The Detekt plugin (1.23.8) was compiled against the Kotlin Gradle Plugin 2.0.21. When it registers
// JVM tasks it loads org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension, which lives in the
// Kotlin Gradle Plugin jar. The Kotlin plugins are resolved per-subproject via pluginManagement, but
// the Detekt plugin's classloader cannot see them. Putting the KGP on the settings buildscript classpath
// makes it visible to every plugin applied in the build. The version must match the project's Kotlin
// version (2.2.0) to avoid a Kotlin Build Tools API classpath-snapshot transform mismatch; the
// kotlin-dsl plugin in continuum-gradle-plugin prints a benign version-mismatch warning about it.
buildscript {
  repositories {
    mavenCentral()
  }
  dependencies {
    classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.20")
  }
}

rootProject.name = "continuum-platform-core"

include(":continuum-commons")
include(":continuum-message-bridge")
include(":continuum-avro-schemas")
include(":continuum-worker-springboot-starter")
include(":continuum-api-server")
include(":continuum-orchestration-service")
include(":continuum-loop-condition")
include(":continuum-gradle-plugin")
include(":continuum-cluster-manager")
include(":continuum-credentials-server")
