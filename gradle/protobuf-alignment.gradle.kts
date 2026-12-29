// Cross-module guard for the single protobuf line of the platform (see the `protobuf` entry of libs.versions.toml).
//
// A unit test inside one module cannot resolve the classpaths of the other modules, so this root task does it: for every
// listed platform module it resolves the compile and runtime classpath and fails when protobuf-java or protobuf-java-util
// resolves to anything but the catalog version. The task runs as part of `check`.

import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult

/** The platform modules whose classpaths must carry the single protobuf line. */
val protobufGuardedModules = listOf(
  ":continuum-commons",
  ":continuum-worker-springboot-starter",
  ":continuum-message-bridge",
  ":continuum-orchestration-service",
  ":continuum-api-server",
  ":continuum-loop-condition",
)

/** The classpaths that end up in a build or an image; both must agree on the protobuf line. */
val protobufGuardedConfigurations = listOf("compileClasspath", "runtimeClasspath")

/** The Maven group of the guarded artifacts and the artifact names that must all sit on the catalog version. */
val protobufGroup = "com.google.protobuf"
val protobufArtifacts = setOf("protobuf-java", "protobuf-java-util")

/** One resolved protobuf artifact found on one classpath of one module. */
data class ResolvedProtobuf(
  val module: String,
  val configuration: String,
  val artifact: String,
  val version: String,
)

/**
 * Pure comparison: returns one human readable message per entry of [resolved] whose version differs from
 * [expectedVersion]. Kept free of Gradle types so the rule is easy to read and to test.
 */
fun protobufMismatches(resolved: List<ResolvedProtobuf>, expectedVersion: String): List<String> = resolved
  .filter { entry -> entry.version != expectedVersion }
  .map { entry ->
    "${entry.module} ${entry.configuration}: ${entry.artifact} resolves ${entry.version}, expected $expectedVersion"
  }

/** Collects the protobuf artifacts that [configurationName] of [moduleProject] resolves; empty when it cannot be resolved. */
fun collectResolvedProtobuf(moduleProject: Project, configurationName: String): List<ResolvedProtobuf> {
  // Skip a configuration the module does not have (for example a module without Java sources)
  val configuration = moduleProject.configurations.findByName(configurationName) ?: return emptyList()
  if (!configuration.isCanBeResolved) return emptyList()

  // Walk every resolved component of the dependency graph and keep the protobuf ones
  val components: Set<ResolvedComponentResult> = configuration.incoming.resolutionResult.allComponents
  return components
    .mapNotNull { component -> component.id as? ModuleComponentIdentifier }
    .filter { id -> id.group == protobufGroup && id.module in protobufArtifacts }
    .map { id ->
      ResolvedProtobuf(
        module = moduleProject.path,
        configuration = configurationName,
        artifact = id.module,
        version = id.version,
      )
    }
}

// Captured at configuration time: using Task.project inside doLast is a deprecated execution-time access in Gradle 9
val buildProject: Project = project

tasks.register("verifyProtobufVersions") {
  group = "verification"
  description = "Fails when a platform module resolves protobuf-java or protobuf-java-util on another line than the catalog."
  // Resolution depends on the dependency cache and the repositories, not on declared task inputs
  notCompatibleWithConfigurationCache("resolves the classpaths of other projects while the task runs")
  outputs.upToDateWhen { false }

  doLast {
    // Read the one expected version from the shared catalog
    val expectedVersion = buildProject.extensions.getByType<VersionCatalogsExtension>()
      .named("libs").findVersion("protobuf").get().requiredVersion

    val mismatches = mutableListOf<String>()
    for (modulePath in protobufGuardedModules) {
      // Resolve both classpaths of the module and gather every protobuf artifact on them
      val moduleProject = buildProject.project(modulePath)
      val resolved = protobufGuardedConfigurations.flatMap { configurationName ->
        collectResolvedProtobuf(moduleProject = moduleProject, configurationName = configurationName)
      }

      // A module that resolves no protobuf-java at all means the guard no longer looks at what it should
      // (renamed module or configuration), so that fails too instead of passing silently
      if (resolved.none { entry -> entry.artifact == "protobuf-java" }) {
        mismatches += "$modulePath: no protobuf-java found on any guarded classpath, the guard no longer covers this module"
      }
      mismatches += protobufMismatches(resolved = resolved, expectedVersion = expectedVersion)
    }

    // Report every violation at once so one run shows the whole picture
    if (mismatches.isNotEmpty()) {
      throw GradleException(
        "protobuf versions are not aligned on $expectedVersion:\n" + mismatches.distinct().joinToString(separator = "\n") { "  - $it" },
      )
    }
    logger.lifecycle("protobuf-java and protobuf-java-util resolve $expectedVersion in ${protobufGuardedModules.size} modules")
  }
}

// `check` is the lifecycle task every module and the root build run in CI, so the guard cannot be forgotten
tasks.named("check") { dependsOn("verifyProtobufVersions") }
