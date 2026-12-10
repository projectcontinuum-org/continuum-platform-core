package org.projectcontinuum.core.worker.starter.registration.fixture.plain

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.node.ContinuumNodeModel

/** A node model in a package that does not end in `.node`. */
class PlainPackageNodeModel : ContinuumNodeModel {
  override val documentationMarkdown: String? = "plain"
  override val categories: List<String> = emptyList()
  override val metadata: ContinuumWorkflowModel.NodeData = ContinuumWorkflowModel.NodeData(
    description = "Plain package",
    title = "Plain",
    nodeModel = PlainPackageNodeModel::class.java.name,
  )
}

/** A node model whose metadata cannot be read, to prove one broken node does not hide the others. */
class BrokenNodeModel : ContinuumNodeModel {
  override val documentationMarkdown: String? = null
  override val categories: List<String> = emptyList()
  override val metadata: ContinuumWorkflowModel.NodeData
    get() = throw IllegalStateException("metadata is not available")
}
