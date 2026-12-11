import com.github.gradle.node.npm.task.NpmTask

plugins {
  kotlin("jvm")
  kotlin("plugin.spring")
  id("org.springframework.boot") version "4.2.0"
  id("io.spring.dependency-management") version "1.1.7"
  id("com.google.cloud.tools.jib") version "3.5.5"
  id("com.github.node-gradle.node") version "3.2.1"
}

group = "org.projectcontinuum.core"
description = "Continuum Credentials Server — centralized multi-user credential management with encryption at rest"
version = property("platformVersion").toString()

java {
  toolchain {
    languageVersion = JavaLanguageVersion.of(25)
  }
}

repositories {
  mavenCentral()
}

dependencies {
  implementation("org.springframework.boot:spring-boot-starter")
  implementation("org.jetbrains.kotlin:kotlin-reflect")
  implementation("org.springframework.boot:spring-boot-starter-web")
  implementation("org.springframework.boot:spring-boot-starter-actuator")
  implementation("org.springframework.boot:spring-boot-starter-validation")

  // Swagger-UI Dependencies (springdoc 3.2.x = Spring Boot 4.2.x; version in gradle/libs.versions.toml)
  implementation(libs.springdoc.openapi.starter.webmvc.ui)
  // springdoc/swagger-core read models with Jackson 2. Its Kotlin module makes non-null Kotlin fields `required`
  // in the spec (version from the Spring Boot BOM; the app itself serializes with Jackson 3, tools.jackson).
  runtimeOnly("com.fasterxml.jackson.module:jackson-module-kotlin")

  // JSON
  implementation("org.springframework.boot:spring-boot-starter-json")
  implementation("tools.jackson.module:jackson-module-kotlin")

  // JSON Schema validation
  implementation("com.networknt:json-schema-validator:1.5.6")

  // Database
  implementation("org.springframework.boot:spring-boot-starter-data-jdbc")
  implementation("org.postgresql:postgresql")

  // Test dependencies
  testImplementation("org.springframework.boot:spring-boot-starter-test")
  testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
  testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
  testImplementation("org.mockito.kotlin:mockito-kotlin:5.3.1")
  testImplementation("com.h2database:h2")
  // Real PostgreSQL for the checks H2 cannot make (jsonb and text reject a NUL character); same versions as the
  // api-server and the message bridge
  testImplementation("org.testcontainers:junit-jupiter:1.21.3")
  testImplementation("org.testcontainers:postgresql:1.21.3")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// META-INF/build-info.properties: the OpenAPI `info.version` is the build's platformVersion.
// No timestamp, so the generated spec (docs/api/continuum-credentials-server.openapi.yaml) is reproducible.
springBoot {
  buildInfo {
    excludes.set(setOf("time"))
  }
}

kotlin {
  compilerOptions {
    freeCompilerArgs.addAll("-Xjsr305=strict")
  }
}

// The committed OpenAPI spec that OpenApiSpecTest compares the generated one with.
// Regenerate after an intended API change: ./gradlew :continuum-credentials-server:test --tests '*OpenApiSpecTest*' -PupdateOpenApiSpec
val committedOpenApiSpec = rootProject.file("docs/api/${project.name}.openapi.yaml")

tasks.withType<Test> {
  useJUnitPlatform()
  systemProperty("continuum.openapi.spec-file", committedOpenApiSpec.absolutePath)
  systemProperty("continuum.openapi.update-spec", project.hasProperty("updateOpenApiSpec").toString())
  // Optional: -PdumpOpenApiSpecs=<dir> writes every fetched spec as JSON, for inspection while editing annotations.
  findProperty("dumpOpenApiSpecs")?.let { dumpDir -> systemProperty("continuum.openapi.dump-dir", dumpDir.toString()) }
  // A changed committed spec re-runs the tests (on the first generation the file does not exist yet).
  inputs.files(fileTree(committedOpenApiSpec.parentFile) { include(committedOpenApiSpec.name) })
    .withPropertyName("committedOpenApiSpec")
  if (project.hasProperty("updateOpenApiSpec")) {
    outputs.upToDateWhen { false }
  }
}

// `check` (so `build`) regenerates the committed spec first: see gradle/openapi-spec.gradle.kts.
apply(from = rootProject.file("gradle/openapi-spec.gradle.kts"))

// ============================================================================
// Frontend build tasks (uses node-gradle plugin to auto-download Node.js)
// ============================================================================
node {
  version.set("22.12.0")
  download.set(true)
  nodeProjectDir.set(file("frontend"))
}

val frontendDist = file("frontend/dist")

val frontendInstall = tasks.register<NpmTask>(name = "frontendInstall") {
  description = "Install frontend npm dependencies"
  group = "frontend"
  args.set(listOf("install"))
  inputs.file(file("frontend/package.json"))
  outputs.dir(file("frontend/node_modules"))
}

val frontendBuild = tasks.register<NpmTask>(name = "frontendBuild") {
  description = "Build the frontend (Vite + React)"
  group = "frontend"
  dependsOn(frontendInstall)
  args.set(listOf("run", "build"))
  inputs.dir(file("frontend/src"))
  inputs.file(file("frontend/index.html"))
  inputs.file(file("frontend/vite.config.ts"))
  inputs.file(file("frontend/tsconfig.json"))
  inputs.file(file("frontend/tailwind.config.js"))
  inputs.file(file("frontend/postcss.config.js"))
  outputs.dir(frontendDist)
}

val copyFrontend = tasks.register<Copy>(name = "copyFrontend") {
  description = "Copy built frontend into Spring Boot static resources"
  group = "frontend"
  dependsOn(frontendBuild)
  from(frontendDist)
  into(layout.buildDirectory.dir("resources/main/static"))
}

tasks.named("processResources") {
  dependsOn(copyFrontend)
}

val frontendClean = tasks.register<Delete>(name = "frontendClean") {
  description = "Clean frontend build output"
  group = "frontend"
  delete(frontendDist)
}

tasks.named("clean") {
  dependsOn(frontendClean)
}

jib {
  from {
    image = "eclipse-temurin:25-jre"
  }

  to {
    image = "docker.io/projectcontinuum/${project.name.lowercase()}:${project.version}"
    auth {
      username = System.getenv("DOCKER_REPO_USERNAME") ?: ""
      password = System.getenv("DOCKER_REPO_PASSWORD") ?: ""
    }
  }
}
