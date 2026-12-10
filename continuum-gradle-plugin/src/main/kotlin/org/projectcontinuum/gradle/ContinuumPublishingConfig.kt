package org.projectcontinuum.gradle

import org.gradle.api.Project
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.kotlin.dsl.*
import org.jreleaser.gradle.plugin.JReleaserExtension
import org.jreleaser.model.Active

/**
 * Configures Maven publishing and JReleaser deployment for a feature or worker module.
 *
 * Extracted from [ContinuumFeatureBase] so the base object can stay focused on plugin and
 * dependency wiring; publishing and release configuration is a separate responsibility.
 */
object ContinuumPublishingConfig {

  /**
   * Configures Maven publishing and, when the extension opts in, JReleaser staging and signing.
   *
   * Publishing always targets a local staging directory (consumed by JReleaser) and additionally
   * Sonatype Snapshots when the project version is a `-SNAPSHOT`. JReleaser is only configured
   * when `ext.publishToMavenCentral` is true.
   *
   * @param project the Gradle project whose publishing and release extensions are configured.
   * @param ext the Continuum DSL extension; `publishToMavenCentral` gates JReleaser setup.
   */
  fun configure(project: Project, ext: ContinuumExtension) {
    configurePublishing(project = project)
    if (ext.publishToMavenCentral.get()) {
      configureJReleaser(project = project)
    }
  }

  /**
   * Configures the `maven-publish` extension: one `mavenJava` publication derived from the
   * `java` component, with POM metadata (name, description, license, developer, SCM), and
   * repositories for local staging and Sonatype Snapshots.
   */
  private fun configurePublishing(project: Project) {
    // Resolve the repository name from the environment or Gradle property, falling back to empty.
    val repoName = System.getenv("GITHUB_REPOSITORY")
      ?: project.findProperty("repoName")?.toString()
      ?: ""

    project.extensions.configure<PublishingExtension> {
      publications {
        create<MavenPublication>("mavenJava") {
          from(project.components.getByName("java"))
          groupId = project.group.toString()
          version = project.version.toString()
          pom {
            name.set(project.name)
            description.set(project.description)
            url.set("https://github.com/$repoName")
            licenses {
              license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
              }
            }
            developers {
              developer {
                id.set("continuum-developer")
                name.set("Continuum Developer")
                email.set("projectdevcontinuum@gmail.com")
              }
            }
            scm {
              connection.set("scm:git:git://github.com/$repoName.git")
              developerConnection.set("scm:git:ssh://github.com/$repoName.git")
              url.set("https://github.com/$repoName")
            }
          }
        }
      }
      repositories {
        // Local staging directory is always present; JReleaser reads from here.
        maven {
          name = "localStaging"
          url = project.uri(project.layout.buildDirectory.dir("staging-deploy"))
        }
        // Snapshot builds also publish to Sonatype's snapshot repository.
        if (project.version.toString().endsWith("-SNAPSHOT")) {
          maven {
            name = "SonatypeSnapshots"
            url = project.uri("https://central.sonatype.com/repository/maven-snapshots/")
            credentials {
              username = System.getenv("MAVEN_REPO_USERNAME") ?: ""
              password = System.getenv("MAVEN_REPO_PASSWORD") ?: ""
            }
          }
        }
      }
    }
  }

  /**
   * Configures the JReleaser extension for signing and Maven Central deployment.
   *
   * Signing is always active with an armored PGP key. Deployment targets the Sonatype Nexus
   * publisher API, staging from `build/staging-deploy`.
   */
  private fun configureJReleaser(project: Project) {
    project.extensions.configure<JReleaserExtension> {
      signing {
        active.set(Active.ALWAYS)
        pgp {
          armored.set(true)
        }
      }
      deploy {
        maven {
          mavenCentral {
            create("sonatype") {
              active.set(Active.ALWAYS)
              url.set("https://central.sonatype.com/api/v1/publisher")
              stagingRepository("build/staging-deploy")
              skipPublicationCheck.set(false)
              retryDelay.set(0)
              maxRetries.set(0)
            }
          }
        }
      }
    }
  }
}
