package org.projectcontinuum.core.worker.starter.registration.fixture.node

import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.node.ContinuumNodeModel

/** A node model in a package that ends in `.node`, like the nodes of a feature. */
class DocumentedSampleNodeModel : ContinuumNodeModel {
  override val documentationMarkdown: String? = "# Documented sample"
  override val categories: List<String> = listOf("Analytics", "Text")
  override val metadata: ContinuumWorkflowModel.NodeData = ContinuumWorkflowModel.NodeData(
    description = "A documented sample",
    title = "Documented Sample",
    nodeModel = DocumentedSampleNodeModel::class.java.name,
  )
}

/** A node model without documentation. */
class UndocumentedSampleNodeModel : ContinuumNodeModel {
  override val documentationMarkdown: String? = null
  override val categories: List<String> = listOf("Misc")
  override val metadata: ContinuumWorkflowModel.NodeData = ContinuumWorkflowModel.NodeData(
    description = "An undocumented sample",
    title = "Undocumented Sample",
    nodeModel = UndocumentedSampleNodeModel::class.java.name,
  )
}
