plugins {
  id("org.jreleaser") version "1.23.0" apply false
  // Declared once here (versions come from pluginManagement in settings.gradle.kts) so the Kotlin Gradle plugin is
  // loaded by the root project's class loader and shared by all modules instead of once per module.
  kotlin("jvm") apply false
  kotlin("plugin.spring") apply false
  kotlin("plugin.jpa") apply false
  alias(libs.plugins.spotless)
}

// Code formatting: Spotless runs ktlint over the Kotlin sources and Gradle scripts of every module.
// Run `./gradlew spotlessApply` to reformat and `./gradlew spotlessCheck` to verify. The check is part of
// `check`/`build`, so a build fails on any unformatted file. The ktlint rules are set here (Spotless does
// not read them from .editorconfig); .editorconfig carries the matching editor settings for IntelliJ.
val ktlintVersion = libs.versions.ktlint.get()
val ktlintRules = mapOf(
  "ktlint_code_style" to "intellij_idea",
  "indent_size" to 2,
  "max_line_length" to 140,
  // Code is wrapped at 140 columns, but long string literals (OpenAPI descriptions and examples) stay allowed.
  "ktlint_standard_max-line-length" to "disabled",
  // No wildcard imports, except the Gradle Kotlin DSL extensions used by continuum-gradle-plugin.
  "ij_kotlin_packages_to_use_import_on_demand" to "org.gradle.kotlin.dsl.*",
)

// The root project has no other repositories; Spotless resolves ktlint from here.
repositories {
  mavenCentral()
}

allprojects {
  apply(plugin = "com.diffplug.spotless")

  configure<com.diffplug.gradle.spotless.SpotlessExtension> {
    kotlin {
      target("src/**/*.kt")
      targetExclude("**/build/**")
      ktlint(ktlintVersion).editorConfigOverride(ktlintRules)
    }
    kotlinGradle {
      target("*.gradle.kts", "gradle/*.gradle.kts")
      ktlint(ktlintVersion).editorConfigOverride(ktlintRules)
    }
  }
}

// JVM flags for every module's test JVM, set once here so no module repeats them. They silence JDK 25 notices that
// come from third-party libraries and cannot be fixed in this repository.
val testJvmFlags = listOf(
  // snappy-java loads its native library through System::load, which JDK 25 reports as a restricted method.
  "--enable-native-access=ALL-UNNAMED",
  // Mockito (ByteBuddy) attaches an agent to the running JVM; JDK 25 warns about dynamic agent loading unless allowed.
  "-XX:+EnableDynamicAgentLoading",
  // With the Mockito agent appended to the boot classpath, class-data sharing prints "Sharing is only supported for boot
  // loader classes"; turning sharing off removes the notice.
  "-Xshare:off",
)

allprojects {
  tasks.withType<Test>().configureEach {
    jvmArgs(testJvmFlags)
  }
}

// One protobuf line for every platform module: the root task `verifyProtobufVersions` (part of `check`) resolves each
// module's classpaths and fails on drift. See the protobuf entry of gradle/libs.versions.toml.
apply(from = "gradle/protobuf-alignment.gradle.kts")
