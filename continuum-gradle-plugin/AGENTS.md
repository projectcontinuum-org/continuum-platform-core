## Purpose

Convention Gradle plugins for feature modules and worker apps. Centralises dependency management, publishing configuration, Jib setup, and the `@ContinuumNode` annotation validation task across all feature repos.

## Ownership

Core platform team. Published to Maven Central as `org.projectcontinuum.core:continuum-gradle-plugin`.

## Local Contracts

- `org.projectcontinuum.feature` (`ContinuumFeaturePlugin`) — Kotlin library: applies kotlin-jvm, kotlin-spring, dependency-management, maven-publish, JReleaser; adds Spring Boot starters, continuum-commons, Jackson, kotlin-reflect, BOMs.
- `org.projectcontinuum.worker` (`ContinuumWorkerPlugin`) — extends the feature plugin; additionally applies `org.springframework.boot` and Jib; adds AWS SDK BOM and `continuum-worker-springboot-starter`.
- `org.projectcontinuum.feature.java` (`ContinuumFeatureJavaPlugin`) — same as feature but for Java (no Kotlin compiler setup).
- `org.projectcontinuum.worker.java` (`ContinuumWorkerJavaPlugin`) — worker variant for Java.
- `ContinuumExtension` — DSL block `continuum { }` exposing: `continuumVersion`, `continuumGroup`, `springBootVersion`, `springCloudVersion`, `temporalVersion`, `awsSdkVersion`, `jacksonVersion`, `publishToMavenCentral`.
- `ContinuumPublishingConfig` — Maven publishing and JReleaser configuration (POM metadata, local staging, Sonatype Snapshots, signing/deploy); extracted from `ContinuumFeatureBase`.
- `ValidateContinuumNodeAnnotationTask` — wired before `classes` task. Scans compiled `.class` files for `ProcessNodeModel`/`TriggerNodeModel` subclasses missing `@ContinuumNode`. Fails the build if any are found.
- `NodeValidationMessageBuilder` — builds the Gradle failure message listing classes missing `@ContinuumNode`; extracted from `ValidateContinuumNodeAnnotationTask`.
- Publishing target: Maven Central via JReleaser (staging to `build/staging-deploy`, then JReleaser deploy). SNAPSHOT versions also publish to Sonatype Snapshots.
- Container images: Jib to `docker.io/{repoName}:{version}`. `repoName` from `GITHUB_REPOSITORY` env or `gradle.properties`.

## Work Guidance

- README: every change here updates the repository root `README.md` (module table, plugin ids and defaults) in the same change (root `AGENTS.md`, "User Preferences").
- The plugin uses `afterEvaluate` to read `continuum { }` extension values — changes to extension defaults take effect in the next evaluation, not immediately in `apply()`.
- `DEFAULT_*` constants define current ecosystem defaults. Update them when bumping platform-wide versions. Current defaults: Spring Boot 4.2.0, Spring Cloud 2026.0.0, Temporal 1.42.0, Kotlin 2.4.21, Jackson 3.1.8, AWS SDK 2.30.7, Jib base image `eclipse-temurin:25-jre`, Java toolchain 25 (`JAVA_TOOLCHAIN_VERSION`). The plugin's own classpath carries Kotlin/allopen 2.4.21, the Spring Boot plugin 4.2.0 and Jib 3.5.5, and it is built with a Java 25 toolchain, so consumers need JDK 25 and Gradle 9.x.
- `ContinuumFeatureBaseDefaultsTest` pins these defaults; change it with the constants.
- The plugin sets `protobuf-java.version` to 4.36.2 (`PROTOBUF_JAVA_VERSION`) before it imports the Spring Boot BOM: the workspace runs one protobuf line, and the property keeps it fixed even when a feature repository overrides `springBootVersion`. The property must stay ahead of the `imports` block. `ContinuumProtobufPinTest` guards that the constant equals the `protobuf` entry of the platform `gradle/libs.versions.toml` (read through a test system property) and the value the default Spring Boot BOM manages; change all three together.
- Tests (`ContinuumFeaturePluginTest`, `ContinuumWorkerPluginTest`) use Gradle TestKit — they apply the plugin to a temporary project and verify task outcomes.

## Verification

```bash
./gradlew :continuum-gradle-plugin:test
```
