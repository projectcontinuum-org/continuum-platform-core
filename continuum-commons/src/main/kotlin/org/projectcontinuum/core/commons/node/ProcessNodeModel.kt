package org.projectcontinuum.core.commons.node

import jakarta.annotation.PostConstruct
import org.projectcontinuum.core.commons.context.ExecutionContext
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.protocol.progress.NodeProgress
import org.projectcontinuum.core.commons.protocol.progress.NodeProgressCallback
import org.projectcontinuum.core.commons.utils.NodeInputReader
import org.projectcontinuum.core.commons.utils.NodeOutputWriter

abstract class ProcessNodeModel : ContinuumNodeModel {
  /**
   * Optional markdown documentation describing the node's functionality, inputs, outputs, and examples.
   * Should include usage examples and detailed explanations of behavior.
   * Automatically loaded from resources/com/continuum/base/node/[ClassName].md
   */
  override var documentationMarkdown: String? = null

  @PostConstruct
  fun loadDocumentationFromResources() {
    if (documentationMarkdown == null) {
      val resourcePath = this::class.java.`package`.name.replace(".", "/") + "/${this::class.java.simpleName}.doc.md"
      documentationMarkdown = this::class.java.classLoader
        .getResource(resourcePath)
        ?.readText(Charsets.UTF_8)
        ?: "Documentation not found for ${this::class.java.simpleName}"
    }
  }

  abstract val inputPorts: Map<String, ContinuumWorkflowModel.NodePort>
  abstract val outputPorts: Map<String, ContinuumWorkflowModel.NodePort>

  open fun run(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, NodeInputReader>,
    nodeOutputWriter: NodeOutputWriter,
    nodeProgressCallback: NodeProgressCallback,
  ) {
    run(node, inputs, nodeOutputWriter, nodeProgressCallback, ExecutionContext.EMPTY)
  }

  /**
   * Runs the node with an [ExecutionContext] containing resolved credentials and owner info.
   *
   * Called by the worker framework. Validates properties, then delegates to the
   * [execute] overload that accepts [ExecutionContext].
   *
   * @throws org.projectcontinuum.core.commons.exception.NodeRuntimeException non-retriable, when the properties
   *   do not match `propertiesSchema`; [execute] is not called.
   */
  open fun run(
    node: ContinuumWorkflowModel.Node,
    inputs: Map<String, NodeInputReader>,
    nodeOutputWriter: NodeOutputWriter,
    nodeProgressCallback: NodeProgressCallback,
    executionContext: ExecutionContext,
  ) {
    validatePropertiesOrFail(node)

    execute(
      node.data.properties,
      inputs,
      nodeOutputWriter,
      nodeProgressCallback,
      executionContext,
    )
  }

  open fun execute(
    properties: Map<String, Any>?,
    inputs: Map<String, NodeInputReader>,
    nodeOutputWriter: NodeOutputWriter,
    nodeProgressCallback: NodeProgressCallback = object : NodeProgressCallback {
      override fun report(nodeProgress: NodeProgress) {
        // No-op default: nodes that do not report progress use this callback.
      }

      override fun report(progressPercentage: Int) {
        // No-op default: nodes that do not report progress use this callback.
      }
    },
  ) {
    // Default implementation does nothing. Override this method for nodes that don't need credentials.
  }

  /**
   * Overload of [execute] that provides an [ExecutionContext] with resolved credentials
   * and owner information. Override this method instead of the base [execute] when your
   * node needs access to credentials or owner identity.
   *
   * The default implementation delegates to the base [execute], so existing nodes
   * that don't need credentials continue to work unchanged.
   *
   * ## Example
   * ```kotlin
   * override fun execute(
   *     properties: Map<String, Any>?,
   *     inputs: Map<String, NodeInputReader>,
   *     nodeOutputWriter: NodeOutputWriter,
   *     nodeProgressCallback: NodeProgressCallback,
   *     executionContext: ExecutionContext
   * ) {
   *     val creds = executionContext.getCredential<Map<String, Any>>("AWS Credentials")
   *     // use creds... (throws CredentialsNotFoundException if not found)
   * }
   * ```
   */
  open fun execute(
    properties: Map<String, Any>?,
    inputs: Map<String, NodeInputReader>,
    nodeOutputWriter: NodeOutputWriter,
    nodeProgressCallback: NodeProgressCallback = object : NodeProgressCallback {
      override fun report(nodeProgress: NodeProgress) {
        // No-op default: nodes that do not report progress use this callback.
      }

      override fun report(progressPercentage: Int) {
        // No-op default: nodes that do not report progress use this callback.
      }
    },
    executionContext: ExecutionContext,
  ) {
    // Default: delegate to the base execute() for backward compatibility
    execute(properties, inputs, nodeOutputWriter, nodeProgressCallback)
  }
}
