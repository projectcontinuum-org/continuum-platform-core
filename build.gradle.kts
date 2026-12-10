plugins {
  id("org.jreleaser") version "1.23.0" apply false
  alias(libs.plugins.spotless)
  alias(libs.plugins.detekt) apply false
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

// Static analysis: Detekt analyzes every subproject's Kotlin sources for code-quality issues.
// Run `./gradlew detekt` to analyze on demand. The detekt-formatting ruleset is intentionally NOT added
// (it bundles ktlint 0.50.0, which conflicts with the project's Spotless/ktlint 1.8.0 — Spotless owns
// formatting). Detekt is wired into `check`/`build`, so `./gradlew check` runs it alongside spotlessCheck
// and tests. Applied to subprojects only — the root project has no Kotlin source, and applying the
// Detekt plugin to it triggers a Kotlin Gradle Plugin classloading conflict on projects that do not
// apply kotlin("jvm").
subprojects {
  apply(plugin = "io.gitlab.arturbosch.detekt")

  configure<io.gitlab.arturbosch.detekt.extensions.DetektExtension> {
    // Layer the project config on top of Detekt's default config so only overrides need to be listed.
    buildUponDefaultConfig = true
    // Analyze modules in parallel to speed up the full run.
    parallel = true
    // The config path is relative to the root project (not the subproject), so resolve it from the
    // root project's directory.
    config.setFrom(rootProject.files("config/detekt/detekt.yml"))
  }

  // Configure Detekt reports (XML + SARIF) on the detekt task in each module, and pin the embedded
  // Kotlin compiler to the version Detekt 1.23.8 was compiled against (2.0.21).
  tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    reports {
      // XML report for CI artifact upload and parsing.
      xml {
        required = true
      }
      // SARIF report for GitHub code scanning integration.
      sarif {
        required = true
      }
    }
  }

  // Pin the Kotlin compiler embedded in Detekt's analysis classpath to the version Detekt 1.23.8 was
  // compiled against (2.0.21). The project's Kotlin 2.2.0 Gradle plugin adds a `strictly` version
  // constraint for kotlin-stdlib and the compiler to every configuration, which upgrades
  // kotlin-compiler-embeddable to 2.2.0 and makes Detekt refuse to run ("compiled with Kotlin 2.0.21
  // but currently running with 2.2.0"). Adding direct dependencies on the 2.0.21 Kotlin artifacts
  // to the `detekt` configuration overrides the Kotlin plugin's transitive constraint — a direct
  // dependency's version wins over a transitive `strictly` constraint. The embedded compiler parses
  // source files for analysis only; it does not affect the project's own Kotlin compilation version.
  configurations.matching { it.name == "detekt" }.configureEach {
    withDependencies {
      // Use the project's DependencyHandler to create proper Dependency objects from notation strings.
      add(project.dependencies.create("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.0.21"))
      add(project.dependencies.create("org.jetbrains.kotlin:kotlin-stdlib:2.0.21"))
      add(project.dependencies.create("org.jetbrains.kotlin:kotlin-script-runtime:2.0.21"))
      add(project.dependencies.create("org.jetbrains.kotlin:kotlin-reflect:2.0.21"))
    }
  }

  // Detekt 1.23.x automatically adds the `detekt` task as a dependency of `check`. This wiring makes
  // `./gradlew check` and `./gradlew build` run Detekt alongside spotlessCheck and tests.
}
