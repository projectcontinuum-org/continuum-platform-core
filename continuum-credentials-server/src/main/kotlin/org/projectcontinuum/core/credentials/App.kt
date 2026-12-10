package org.projectcontinuum.core.credentials

import org.projectcontinuum.core.credentials.config.CredentialsProperties
import org.projectcontinuum.core.credentials.config.EncryptionProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication

@SpringBootApplication
@EnableConfigurationProperties(CredentialsProperties::class, EncryptionProperties::class)
class App

// The spread operator is unavoidable: runApplication takes a vararg Array<out String>,
// and args is an Array<String> that must be passed as-is to Spring Boot's entry point.
@Suppress("SpreadOperator")
fun main(args: Array<String>) {
  runApplication<App>(*args)
}
