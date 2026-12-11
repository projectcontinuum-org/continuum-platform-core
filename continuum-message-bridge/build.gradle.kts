plugins {
  kotlin("jvm")
  kotlin("plugin.spring")
  id("org.springframework.boot") version "4.2.0"
  id("io.spring.dependency-management") version "1.1.7"
  id("com.google.cloud.tools.jib") version "3.5.5"
}

group = "org.projectcontinuum.core"
description = "Continuum Message Bridge — Kafka consumer to MQTT publisher bridge for real-time browser updates"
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
  // Springboot dependencies
  implementation("org.springframework.boot:spring-boot-starter")
  implementation("org.springframework.boot:spring-boot-starter-web")
  implementation("org.springframework.boot:spring-boot-starter-actuator")

  // Kotlin dependencies
  implementation("org.jetbrains.kotlin:kotlin-reflect")

  // Spring Cloud stream dependencies
  implementation("io.confluent:kafka-avro-serializer:8.2.1")
  implementation("io.confluent:kafka-schema-registry-client:8.2.1")
  implementation("org.springframework.cloud:spring-cloud-starter-stream-kafka")

  // Project dependencies
  implementation(project(":continuum-commons"))

  // Database dependencies
  implementation("org.springframework.boot:spring-boot-starter-data-jdbc")
  runtimeOnly("org.postgresql:postgresql")

  // Avro schemas
  implementation(project(":continuum-avro-schemas"))

  // Jackson dependencies
  implementation("org.springframework.boot:spring-boot-starter-json")
  implementation("tools.jackson.module:jackson-module-kotlin")

  // MQTT dependencies
  implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")

  // Test dependencies
  testImplementation("org.springframework.boot:spring-boot-starter-test")
  testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
  testImplementation("io.temporal:temporal-testing")
  testImplementation("org.mockito.kotlin:mockito-kotlin:5.3.1")
  testImplementation("org.springframework.cloud:spring-cloud-stream-test-support")
  testImplementation("org.springframework.cloud:spring-cloud-stream-test-binder")
  testImplementation("org.testcontainers:junit-jupiter:1.21.3")
  testImplementation("org.testcontainers:postgresql:1.21.3")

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
    mavenBom("software.amazon.awssdk:bom:2.30.7")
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
