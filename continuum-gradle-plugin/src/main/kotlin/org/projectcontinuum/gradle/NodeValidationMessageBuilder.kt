package org.projectcontinuum.gradle

/**
 * Builds the human-readable Gradle failure message shown when the node-annotation validation
 * task finds classes implementing `ContinuumNodeModel` without the `@ContinuumNode` annotation.
 *
 * Extracted from the task so the task action stays short and focused on the validation logic;
 * the message format is a concern of presentation, not of scanning the classpath.
 */
object NodeValidationMessageBuilder {

  /**
   * Assembles a multi-line failure message from the list of violating class names.
   *
   * The message names the failing classes, explains what is wrong, and shows the fix (the import
   * and annotation to add) using the first violation as a concrete example.
   *
   * @param violations fully-qualified names of classes that implement `ContinuumNodeModel`
   *   without `@ContinuumNode`; must be non-empty.
   * @return the complete failure string, suitable for throwing as a `GradleException` message.
   */
  fun build(violations: List<String>): String = buildString {
    appendLine()
    appendLine("Continuum Node Annotation Validation Failed")
    appendLine("============================================")
    appendLine()
    appendLine("The following classes implement ContinuumNodeModel but are missing the @ContinuumNode annotation:")
    appendLine()
    violations.forEach { className ->
      appendLine("  - $className")
    }
    appendLine()
    appendLine("Fix: Add @ContinuumNode to each class:")
    appendLine()
    appendLine("  import org.projectcontinuum.core.commons.annotation.ContinuumNode")
    appendLine()
    appendLine("  @ContinuumNode")
    appendLine("  class ${violations.first().substringAfterLast('.')} : ProcessNodeModel() { ... }")
    appendLine()
  }
}
