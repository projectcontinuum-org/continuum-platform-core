package org.projectcontinuum.core.orchestration

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class App

fun main(args: Array<String>) {
  // The spread operator is required by Spring Boot's vararg runApplication entry point; there is no array-based overload.
  @Suppress("SpreadOperator")
  runApplication<App>(*args)
}
