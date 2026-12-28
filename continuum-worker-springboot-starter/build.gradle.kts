plugins {
  kotlin("jvm")
  kotlin("plugin.spring")
  `java-library`
  id("io.spring.dependency-management") version "1.1.7"
  `maven-publish`
  id("org.jreleaser")
}

group = "org.projectcontinuum.core"
description = "Continuum Worker Spring Boot Starter — auto-registers nodes with Temporal and handles execution lifecycle"
version = property("platformVersion").toString()

java {
  toolchain {
    languageVersion = JavaLanguageVersion.of(25)
  }
  withJavadocJar()
  withSourcesJar()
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
  implementation("io.confluent:kafka-avro-serializer:7.6.1")
  implementation("io.confluent:kafka-schema-registry-client:7.6.1")
  implementation("org.springframework.cloud:spring-cloud-starter-stream-kafka")

  // Project dependencies
  implementation(project(":continuum-commons"))
  implementation(project(":continuum-avro-schemas"))

  // Jackson dependencies (Jackson 3.x for Spring Boot 4.x)
  implementation("tools.jackson.module:jackson-module-kotlin")
  // Jackson 2.x module needed by Temporal SDK (which still uses Jackson 2.x internally). The explicit payload
  // mapper built in TemporalPayloadMapperFactory registers these Jackson 2 modules directly, so they must be
  // compile-scope (Temporal declares them as implementation, which hides them from this module's compile classpath).
  implementation("com.fasterxml.jackson.module:jackson-module-kotlin:2.21.2")
  implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.21.2")
  implementation("com.fasterxml.jackson.datatype:jackson-datatype-jdk8:2.21.2")

  // Temporal dependency
  implementation("io.temporal:temporal-sdk")
  implementation("io.temporal:temporal-kotlin")
  implementation("io.temporal:temporal-spring-boot-starter")

  // AWS dependencies
  implementation("software.amazon.awssdk:s3")
  implementation("software.amazon.awssdk:sts")
  implementation("software.amazon.awssdk:sso")
  implementation("software.amazon.awssdk:ssooidc")
  implementation("software.amazon.awssdk.crt:aws-crt:0.33.10")
  implementation("software.amazon.awssdk:s3-transfer-manager")

  // Test dependencies
  testImplementation("org.springframework.boot:spring-boot-starter-test")
  testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
  testImplementation("io.temporal:temporal-testing")
  testImplementation("org.mockito.kotlin:mockito-kotlin:5.3.1")
  testImplementation("org.springframework.cloud:spring-cloud-stream-test-support")
  testImplementation("org.springframework.cloud:spring-cloud-stream-test-binder")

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
    mavenBom("org.springframework.boot:spring-boot-dependencies:4.2.0")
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

publishing {
  val repoName = System.getenv("GITHUB_REPOSITORY") ?: property("repoName").toString()
  publications {
    create<MavenPublication>("mavenJava") {
      from(components["java"])
      group = project.group
      description = project.description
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
    maven {
      name = "localStaging"
      url = uri(layout.buildDirectory.dir("staging-deploy"))
    }
    if (version.toString().endsWith("-SNAPSHOT")) {
      maven {
        name = "SonatypeSnapshots"
        url = uri("https://central.sonatype.com/repository/maven-snapshots/")
        credentials {
          username = System.getenv("MAVEN_REPO_USERNAME") ?: ""
          password = System.getenv("MAVEN_REPO_PASSWORD") ?: ""
        }
      }
    }
  }
}

jreleaser {
  signing {
    active.set(org.jreleaser.model.Active.ALWAYS)
    pgp {
      armored.set(true)
    }
  }
  deploy {
    maven {
      mavenCentral {
        create("sonatype") {
          active.set(org.jreleaser.model.Active.ALWAYS)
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
