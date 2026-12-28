plugins {
  kotlin("jvm")
  kotlin("plugin.spring")
  id("org.springframework.boot") version "4.2.0"
  id("io.spring.dependency-management") version "1.1.6"
  id("com.google.cloud.tools.jib") version "3.5.5"
}

group = "org.projectcontinuum.core"
description = "Continuum Orchestration Service — standalone workflow orchestration engine for DAG execution"
version = property("platformVersion").toString()

java {
  toolchain {
    languageVersion = JavaLanguageVersion.of(25)
  }
}

repositories {
  mavenCentral()
  maven("https://packages.confluent.io/maven/")
}

dependencies {
  // Spring Boot dependencies
  implementation("org.springframework.boot:spring-boot-starter")
  implementation("org.springframework.boot:spring-boot-starter-web")
  implementation("org.springframework.boot:spring-boot-starter-actuator")

  // Kotlin dependencies
  implementation("org.jetbrains.kotlin:kotlin-reflect")

  // Spring Cloud Stream dependencies
  implementation("io.confluent:kafka-avro-serializer:7.6.1")
  implementation("io.confluent:kafka-schema-registry-client:7.6.1")
  implementation("org.springframework.cloud:spring-cloud-starter-stream-kafka")

  // Project dependencies
  implementation(project(":continuum-commons"))
  implementation(project(":continuum-avro-schemas"))

  // Jackson dependencies
  implementation("org.springframework.boot:spring-boot-starter-json")
  implementation("tools.jackson.module:jackson-module-kotlin")
  // Temporal's JacksonJsonPayloadConverter uses Jackson 2 (com.fasterxml.jackson), distinct from Spring's Jackson 3
  // (tools.jackson). The explicit payload mapper built in TemporalPayloadMapperFactory registers this Jackson 2
  // Kotlin module directly, so it must be declared here as a compile-scope dependency. Remove this line once Temporal
  // ships a Jackson 3 payload converter, collapsing the dual tools.jackson + com.fasterxml.jackson declaration.
  implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
  implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
  implementation("com.fasterxml.jackson.datatype:jackson-datatype-jdk8")

  // Temporal dependencies
  implementation("io.temporal:temporal-sdk")
  implementation("io.temporal:temporal-kotlin")
  implementation("io.temporal:temporal-spring-boot-starter")

  // Loop conditions: the cel-java validator and evaluator behind the continuum-commons interfaces. This
  // module and continuum-api-server are the only ones that get cel-java (and with it guava 33.x).
  implementation(project(":continuum-loop-condition"))

  // Test dependencies
  // Shared test builders from continuum-commons' tests (LoopWorkflowBuilder)
  testImplementation(project(path = ":continuum-commons", configuration = "testClassesElements"))
  testImplementation("org.springframework.boot:spring-boot-starter-test")
  testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
  testImplementation("io.temporal:temporal-testing")
  testImplementation("org.mockito.kotlin:mockito-kotlin:5.3.1")
  testImplementation("org.springframework.cloud:spring-cloud-stream-test-support")
  testImplementation("org.springframework.cloud:spring-cloud-stream-test-binder")
  // spike.CelInWorkflowSpikeTest calls cel-java directly (in-workflow evaluation + replay regression test)
  testImplementation(libs.cel)

  // ---------------------------------------------------------------------------------------------------------------
  // Security (CVE) fixes. ALL direct dependencies added only to lift a vulnerable transitive dependency to a fixed
  // version go in this section, and only here, each with its advisory id and the first fixed version. Remove an
  // entry once the upstream dependency ships the fix.
  // ---------------------------------------------------------------------------------------------------------------
  // kafka-clients 4.4.0 declares lz4-java 1.11.2: GHSA-mcr4-qmvw-px4g (high) and two more, fixed in 1.11.4
  implementation(libs.lz4.java)
}

dependencyManagement {
  imports {
    mavenBom("org.springframework.cloud:spring-cloud-dependencies:2026.0.0")
    mavenBom("io.temporal:temporal-bom:1.42.0")
  }
}

kotlin {
  compilerOptions {
    freeCompilerArgs.addAll("-Xjsr305=strict")
  }
}

tasks.withType<Test> {
  useJUnitPlatform()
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
