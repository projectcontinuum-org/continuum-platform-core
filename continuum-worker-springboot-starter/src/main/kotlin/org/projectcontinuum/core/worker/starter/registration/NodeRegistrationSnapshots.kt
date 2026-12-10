package org.projectcontinuum.core.worker.starter.registration

import com.fasterxml.jackson.databind.ObjectMapper
import org.projectcontinuum.core.commons.node.ContinuumNodeModel
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Component

/**
 * Everything the node registry needs to know about one node of this worker, taken once from the node model so the
 * periodic announcement does not have to create the node (they are prototype beans) every time.
 *
 * @property nodeId fully qualified class name of the node model; the registry's node id.
 * @property featureId the feature this node belongs to (see [NodeRegistrationSnapshots.deriveFeatureId]).
 * @property nodeManifestJson the node's metadata serialized as JSON.
 * @property documentationMarkdown the node's documentation, or a placeholder text when it has none.
 * @property categories the palette categories of the node.
 * @property title the node's display title, used in log messages only.
 */
data class NodeRegistrationSnapshot(
  val nodeId: String,
  val featureId: String,
  val nodeManifestJson: String,
  val documentationMarkdown: String,
  val categories: List<String>,
  val title: String,
)

/**
 * Reads the registration data of every [ContinuumNodeModel] of the worker.
 *
 * The node models are prototype beans: asking the provider creates a new instance each time. [capture] is therefore
 * called once at start-up and the result is announced again and again, instead of building every node once a minute.
 * A node whose data cannot be read is logged and left out; the others are still captured.
 */
@Component
class NodeRegistrationSnapshots(
  private val nodeModels: ObjectProvider<ContinuumNodeModel>,
) {

  /**
   * Reads the registration data of every node the provider offers.
   *
   * @return one snapshot per readable node; a node that throws while being read is logged and left out.
   */
  @Suppress("TooGenericExceptionCaught") // one broken node must not stop the others; any runtime error is logged
  fun capture(): List<NodeRegistrationSnapshot> {
    val snapshots = mutableListOf<NodeRegistrationSnapshot>()
    // Iterating the provider creates one instance of each prototype node bean, once per capture.
    nodeModels.forEach { nodeModel ->
      try {
        snapshots.add(element = snapshotOf(nodeModel = nodeModel))
      } catch (e: RuntimeException) {
        // One broken node must not keep the rest of the worker's nodes out of the palette.
        logger.error("Could not read the registration data of node: ${nodeModel.javaClass.name}", e)
      }
    }
    return snapshots
  }

  /** Extracts the fields the registry needs from one node model. */
  private fun snapshotOf(nodeModel: ContinuumNodeModel): NodeRegistrationSnapshot = NodeRegistrationSnapshot(
    nodeId = nodeModel.javaClass.name,
    featureId = deriveFeatureId(nodeModel = nodeModel),
    nodeManifestJson = manifestMapper.writeValueAsString(nodeModel.metadata),
    // A node without documentation still needs a non-empty text: the message field is always present.
    documentationMarkdown = nodeModel.documentationMarkdown ?: NO_DOCUMENTATION,
    categories = nodeModel.categories,
    title = nodeModel.metadata.title,
  )

  /**
   * Derives the feature ID from the node's package name by stripping the trailing ".node" segment.
   *
   * Examples:
   * - `org.projectcontinuum.feature.analytics.node.CreateTableNodeModel` → `org.projectcontinuum.feature.analytics`
   * - `org.projectcontinuum.feature.ai.node.UnslothTrainerNodeModel` → `org.projectcontinuum.feature.ai`
   * - `org.projectcontinuum.feature.template.node.ColumnJoinerNodeModel` → `org.projectcontinuum.feature.template`
   */
  private fun deriveFeatureId(nodeModel: ContinuumNodeModel): String {
    val packageName = nodeModel.javaClass.`package`.name
    // Nodes live in a "<feature>.node" package; a node elsewhere keeps its package name as the feature id.
    return if (packageName.endsWith(".node")) {
      packageName.substringBeforeLast(".node")
    } else {
      packageName
    }
  }

  companion object {
    /** Text announced for a node that has no documentation of its own. */
    const val NO_DOCUMENTATION = "No documentation available"
    private val logger = LoggerFactory.getLogger(NodeRegistrationSnapshots::class.java)

    /** Serializes the node metadata exactly as the registry's `nodeManifest` field expects it. */
    private val manifestMapper = ObjectMapper()
  }
}
