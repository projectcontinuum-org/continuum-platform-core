pluginManagement {
  repositories {
    gradlePluginPortal()
    mavenCentral()
  }
  plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    kotlin("plugin.jpa") version "2.4.21"
  }
}

rootProject.name = "continuum-platform-core"

include(":continuum-commons")
include(":continuum-message-bridge")
include(":continuum-avro-schemas")
include(":continuum-worker-springboot-starter")
include(":continuum-api-server")
include(":continuum-orchestration-service")
include(":continuum-loop-condition")
include(":continuum-gradle-plugin")
include(":continuum-cluster-manager")
include(":continuum-credentials-server")
