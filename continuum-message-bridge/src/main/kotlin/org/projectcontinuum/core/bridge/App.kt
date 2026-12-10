package org.projectcontinuum.core.bridge

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication

@SpringBootApplication
class App

// The spread operator is the only way to pass the command-line arguments (Array<String>) to runApplication in
// Kotlin; the array is always small (a handful of JVM flags and Spring args), so the copy is negligible.
@Suppress("SpreadOperator")
fun main(args: Array<String>) {
  runApplication<App>(*args)
}
