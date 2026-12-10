package org.projectcontinuum.core.api.server

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.data.web.config.EnableSpringDataWebSupport

@EnableSpringDataWebSupport(pageSerializationMode = EnableSpringDataWebSupport.PageSerializationMode.VIA_DTO)
@SpringBootApplication
class App

fun main(args: Array<String>) {
  // The spread operator is the standard Spring Boot Kotlin entry point; runApplication takes varargs.
  @Suppress("SpreadOperator")
  runApplication<App>(*args)
}
