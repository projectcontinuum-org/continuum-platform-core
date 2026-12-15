package org.projectcontinuum.gradle

import io.spring.gradle.dependencymanagement.DependencyManagementPlugin
import io.spring.gradle.dependencymanagement.dsl.DependencyManagementExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.kotlin.dsl.*
import org.jreleaser.gradle.plugin.JReleaserPlugin

/**
 * Shared base logic for both Kotlin and Java feature plugins.
 * Not applied directly — used by [ContinuumFeaturePlugin] and [ContinuumFeatureJavaPlugin].
 */
object ContinuumFeatureBase {

  const val EXTENSION_NAME = "continuum"

  // Default versions — matching the current ecosystem
  const val DEFAULT_CONTINUUM_VERSION = "0.0.6"
  const val DEFAULT_CONTINUUM_GROUP = "org.projectcontinuum.core"
  const val DEFAULT_SPRING_BOOT_VERSION = "4.2.0"
  const val DEFAULT_SPRING_CLOUD_VERSION = "2026.0.0"
  const val DEFAULT_TEMPORAL_VERSION = "1.42.0"
  const val DEFAULT_AWS_SDK_VERSION = "2.30.7"
  const val DEFAULT_JACKSON_VERSION = "3.1.8"
  const val DEFAULT_KOTLIN_VERSION = "2.4.21"
  const val DEFAULT_JIB_FROM_IMAGE = "eclipse-temurin:25-jre"

  /**
   * The one protobuf-java line of the whole workspace. It must equal the `protobuf` entry of the platform's
   * `gradle/libs.versions.toml` (ContinuumProtobufPinTest fails when either changes alone) and the value the default
   * Spring Boot BOM manages. It is still set explicitly before the BOM import so a feature repository that overrides
   * `springBootVersion` cannot silently move protobuf to another line.
   */
  const val PROTOBUF_JAVA_VERSION = "4.36.2"

  /** Java version of the toolchain every feature and worker module compiles and runs tests with. */
  const val JAVA_TOOLCHAIN_VERSION = 25

  /**
   * Creates and configures the shared ContinuumExtension if it doesn't already exist.
   */
  fun getOrCreateExtension(project: Project, isKotlin: Boolean): ContinuumExtension {
    val existing = project.extensions.findByType<ContinuumExtension>()
    if (existing != null) return existing

    return project.extensions.create<ContinuumExtension>(EXTENSION_NAME).apply {
      continuumVersion.convention(DEFAULT_CONTINUUM_VERSION)
      continuumGroup.convention(DEFAULT_CONTINUUM_GROUP)
      useKotlin.convention(isKotlin)
      springBootVersion.convention(DEFAULT_SPRING_BOOT_VERSION)
      springCloudVersion.convention(DEFAULT_SPRING_CLOUD_VERSION)
      temporalVersion.convention(DEFAULT_TEMPORAL_VERSION)
      awsSdkVersion.convention(DEFAULT_AWS_SDK_VERSION)
      jacksonVersion.convention(DEFAULT_JACKSON_VERSION)
      publishToMavenCentral.convention(true)
      kotlinVersion.convention(DEFAULT_KOTLIN_VERSION)
      jibFromImage.convention(DEFAULT_JIB_FROM_IMAGE)
      // jibToImage is intentionally left unset — no inferred default. Worker plugins
      // only apply the jib plugin and configure container builds when it's set.
    }
  }

  /**
   * Apply language-neutral plugins and configuration shared between Java and Kotlin.
   */
  fun applyCommonPlugins(project: Project) {
    project.pluginManager.apply(DependencyManagementPlugin::class.java)
    project.pluginManager.apply("maven-publish")
    project.pluginManager.apply(JReleaserPlugin::class.java)
  }

  /**
   * Configure Java toolchain, repos, JUnit, and the annotation validation task.
   */
  fun configureCommon(project: Project) {
    // Configure Java toolchain
    project.extensions.configure<JavaPluginExtension> {
      toolchain {
        languageVersion.set(JavaLanguageVersion.of(JAVA_TOOLCHAIN_VERSION))
      }
      withJavadocJar()
      withSourcesJar()
    }

    // Configure repositories
    project.repositories.apply {
      mavenLocal()
      mavenCentral()
      maven { url = project.uri("https://packages.confluent.io/maven/") }
    }

    // Configure JUnit platform
    project.tasks.withType(Test::class.java).configureEach {
      useJUnitPlatform()
    }

    // Register ContinuumNode annotation validation task
    registerNodeAnnotationValidation(project)
  }

  /**
   * Configure dependencies and BOMs (called in afterEvaluate so extension values are resolved).
   */
  fun configureDependencies(project: Project, ext: ContinuumExtension) {
    val continuumVer = ext.continuumVersion.get()
    val continuumGrp = ext.continuumGroup.get()
    val jacksonVer = ext.jacksonVersion.get()
    val springBootVer = ext.springBootVersion.get()
    val temporalVer = ext.temporalVersion.get()
    val springCloudVer = ext.springCloudVersion.get()
//        val hadoopVer = ext.hadoopVersion.get()
    val isKotlin = ext.useKotlin.get()

    // The Spring Boot BOM manages kotlin-compiler-embeddable and friends at an older Kotlin version than the
    // scripting jars features pull in; mixing them breaks Kotlin scripting at runtime (NoSuchMethodError).
    if (isKotlin) {
      project.extensions.extraProperties["kotlin.version"] = ext.kotlinVersion.get()
    }

    // The workspace runs one protobuf-java line. The property is read by the dependency management plugin when the
    // BOM is imported, so it has to be set first; it keeps the line fixed even when a feature repository imports a
    // different Spring Boot version.
    project.extensions.extraProperties["protobuf-java.version"] = PROTOBUF_JAVA_VERSION

    // Import BOMs via Spring dependency management
    project.extensions.configure<DependencyManagementExtension> {
      imports {
        mavenBom("org.springframework.boot:spring-boot-dependencies:$springBootVer")
        mavenBom("io.temporal:temporal-bom:$temporalVer")
        mavenBom("org.springframework.cloud:spring-cloud-dependencies:$springCloudVer")
      }
    }

    // Add implementation dependencies
    project.dependencies.apply {
      add("implementation", "org.springframework.boot:spring-boot-starter")
      add("implementation", "org.springframework.boot:spring-boot-autoconfigure")
      add("implementation", "org.springframework.boot:spring-boot-starter-web")
      add("implementation", "org.springframework.boot:spring-boot-starter-actuator")
      add("implementation", "$continuumGrp:continuum-commons:$continuumVer")

      if (isKotlin) {
        add("implementation", "org.jetbrains.kotlin:kotlin-reflect")
        add("implementation", "tools.jackson.module:jackson-module-kotlin:$jacksonVer")
      } else {
        add("implementation", "tools.jackson.core:jackson-databind:$jacksonVer")
      }

      // Test dependencies
      add("testImplementation", "org.springframework.boot:spring-boot-starter-test")
      add("testRuntimeOnly", "org.junit.platform:junit-platform-launcher")

      if (isKotlin) {
        add("testImplementation", "org.jetbrains.kotlin:kotlin-test-junit5")
        add("testImplementation", "org.mockito.kotlin:mockito-kotlin:5.3.1")
      } else {
        add("testImplementation", "org.junit.jupiter:junit-jupiter")
        add("testImplementation", "org.mockito:mockito-core:5.11.0")
      }
    }
  }

  /**
   * Configure Maven publishing and JReleaser (delegates to [ContinuumPublishingConfig]).
   */
  fun configurePublishingAndRelease(project: Project, ext: ContinuumExtension) {
    ContinuumPublishingConfig.configure(project = project, ext = ext)
  }

  private fun registerNodeAnnotationValidation(project: Project) {
    val validateTask = project.tasks.register(
      "validateContinuumNodeAnnotations",
      ValidateContinuumNodeAnnotationTask::class.java,
    ) {
      compilationClasspath.from(
        project.configurations.named("compileClasspath"),
      )
    }

    // Wire up after the appropriate compile task produces output
    project.afterEvaluate {
      val ext = project.extensions.getByType<ContinuumExtension>()
      val isKotlin = ext.useKotlin.get()

      validateTask.configure {
        if (isKotlin) {
          val compileKotlin = project.tasks.findByName("compileKotlin")
          if (compileKotlin != null) {
            dependsOn(compileKotlin)
          }
          classesDir.set(project.layout.buildDirectory.dir("classes/kotlin/main"))
        } else {
          val compileJava = project.tasks.findByName("compileJava")
          if (compileJava != null) {
            dependsOn(compileJava)
          }
          classesDir.set(project.layout.buildDirectory.dir("classes/java/main"))
        }
      }
    }

    // Insert validation before classes
    project.tasks.named("classes") {
      dependsOn(validateTask)
    }
  }
}
