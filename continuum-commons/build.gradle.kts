plugins {
    kotlin("jvm")
    `java-library`
    id("io.spring.dependency-management") version "1.1.7"
    `maven-publish`
    id("org.jreleaser")
}

group = "org.projectcontinuum.core"
description = "Continuum Commons — shared base classes, data types, and Parquet/S3 utilities"
version = property("platformVersion").toString()

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
    withJavadocJar()
    withSourcesJar()
}

repositories {
    mavenCentral()
}

dependencies {
    // Jakarta annotations
    implementation("jakarta.annotation:jakarta.annotation-api:2.1.1")

    // Jackson dependencies
    implementation("tools.jackson.module:jackson-module-kotlin")

    // Parquet writer — exposed via NodeOutputWriter/NodeInputReader public API
    implementation("org.apache.avro:avro:1.12.1")
    implementation("org.apache.parquet:parquet-avro:1.17.0")
    implementation("org.apache.hadoop:hadoop-common:3.4.3") {
        exclude(group = "org.slf4j", module = "slf4j-reload4j")
        exclude(group = "org.slf4j", module = "slf4j-log4j12")
        exclude(group = "log4j", module = "log4j")
        exclude(group = "ch.qos.reload4j", module = "reload4j")
        exclude(group = "com.sun.xml.bind", module = "jaxb-impl")
    }
    implementation("org.apache.hadoop:hadoop-mapreduce-client-core:3.4.3") {
        exclude(group = "org.slf4j", module = "slf4j-reload4j")
        exclude(group = "org.slf4j", module = "slf4j-log4j12")
        exclude(group = "log4j", module = "log4j")
        exclude(group = "ch.qos.reload4j", module = "reload4j")
        exclude(group = "com.sun.xml.bind", module = "jaxb-impl")
    }

    // Project dependencies
    implementation(project(":continuum-avro-schemas"))

    // Temporal dependencies
    implementation("io.temporal:temporal-sdk")
    implementation("io.temporal:temporal-kotlin")

    // Freemarker dependencies
    implementation("org.freemarker:freemarker:2.3.34")

    // JSON schema validation
    implementation("com.networknt:json-schema-validator:3.0.0")

    // OpenAPI schema annotations on the API-facing models (ContinuumWorkflowModel, PortData, ...). compileOnly:
    // annotations missing at runtime are ignored, so consumers of this library do not get swagger on their classpath.
    compileOnly(libs.swagger.annotations)

    // Spring dependencies — provided by the consuming application
    compileOnly("org.springframework:spring-context")
    compileOnly("org.springframework:spring-beans")

    // Test dependencies
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// Test-only builders (e.g. LoopWorkflowBuilder) are shared with other modules' tests through this jar. It is a
// plain consumable configuration, so it is NOT part of the published library.
val testClassesJar by tasks.registering(Jar::class) {
    archiveClassifier.set("test-classes")
    from(sourceSets.test.get().output)
}
val testClassesElements by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}
artifacts {
    add("testClassesElements", testClassesJar)
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.boot:spring-boot-dependencies:4.0.6")
        mavenBom("org.springframework.cloud:spring-cloud-dependencies:2025.0.0")
        mavenBom("io.temporal:temporal-bom:1.28.0")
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
