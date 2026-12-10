package org.projectcontinuum.core.commons.workflow.flowvariable

import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity.NodeOutputSystemPort
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.utils.FlowVariables
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The provenance-preserving twin of [FlowVariableMerger]'s plain API, used by the api-server's flow-variable preview
 * endpoint to tell the caller which node ultimately set each value. The plain `collectInputVariables` is re-tested
 * separately (moved verbatim from the orchestration service); this class checks only what the detailed API adds.
 */
class FlowVariableMergerDetailedTest {

  private val textPort = ContinuumWorkflowModel.NodePort(name = "table", contentType = "text/plain")
  private val dataPort = PortData(status = PortDataStatus.SUCCESS, contentType = "text/plain", tableSpec = emptyList(), data = "x")

  private fun graphNode(id: String, inputPortIds: List<String> = emptyList()) = ContinuumWorkflowModel.Node(
    id = id,
    type = "BaseNode",
    position = ContinuumWorkflowModel.Position(x = 0.0, y = 0.0),
    data = ContinuumWorkflowModel.NodeData(
      description = id,
      title = id,
      nodeModel = "test.node.$id",
      inputs = inputPortIds.associateWith { textPort }.ifEmpty { null },
      outputs = mapOf("out" to textPort),
    ),
    width = 1,
    height = 1,
    selected = false,
  )

  private fun graphEdge(source: String, target: String, targetHandle: String = "in") = ContinuumWorkflowModel.Edge(
    id = "$source-$target-$targetHandle",
    source = source,
    target = target,
    sourceHandle = "out",
    targetHandle = targetHandle,
  )

  private fun completed(ownVariables: Map<String, Any> = emptyMap()): Map<String, PortData> {
    if (ownVariables.isEmpty()) return mapOf("out" to dataPort)
    return mapOf("out" to dataPort, NodeOutputSystemPort.VARIABLE.key to FlowVariables.toPortData(variables = ownVariables))
  }

  /** A -> B -> C, a simple chain so a grandparent's value must pass through an uncached parent. */
  private val chain = ContinuumWorkflowModel(
    version = WORKFLOW_SUPPORTED_VERSION_MAX,
    name = "chain",
    nodes = listOf(graphNode(id = "A"), graphNode(id = "B", inputPortIds = listOf("in")), graphNode(id = "C", inputPortIds = listOf("in"))),
    edges = listOf(graphEdge(source = "A", target = "B"), graphEdge(source = "B", target = "C")),
  )

  @Test
  fun `a value is attributed to the ancestor that actually set it, not the nearer one that only passed it through`() {
    // Given: A sets "x"; B produces no outputs at all (never ran), so C only ever sees A's output.
    val outputs = mapOf("A" to completed(mapOf("x" to 1)))

    // When: collecting C's detailed inherited variables.
    val result = FlowVariableMerger.collectInputVariablesDetailed(
      continuumWorkflow = chain,
      node = chain.nodes.single { node -> node.id == "C" },
      nodeToOutputsMap = outputs,
    )

    // Then: the value's provenance names A (the ultimate origin), with the ancestor scope.
    val sourced = result.variables.getValue("x")
    assertEquals(1, sourced.value)
    assertEquals("A", sourced.sourceId)
    assertEquals(FlowVariableMerger.VariableOrigin.ANCESTOR, sourced.origin)
  }

  @Test
  fun `conflicts still name the immediate parent, not the value's ultimate origin`() {
    // Given: A sets "k"; B passes it through unchanged (own empty); a direct edge also lets C read a different "k"
    // through a second node D that overrides it. The conflict must still report B and D as the two parents of C, not A.
    val diamond = ContinuumWorkflowModel(
      version = WORKFLOW_SUPPORTED_VERSION_MAX,
      name = "diamond",
      nodes = listOf(
        graphNode(id = "A"),
        graphNode(id = "B", inputPortIds = listOf("in")),
        graphNode(id = "D"),
        graphNode(id = "C", inputPortIds = listOf("first", "second")),
      ),
      edges = listOf(
        graphEdge(source = "A", target = "B"),
        graphEdge(source = "B", target = "C", targetHandle = "first"),
        graphEdge(source = "D", target = "C", targetHandle = "second"),
      ),
    )
    val outputs = mapOf("A" to completed(mapOf("k" to "from-A")), "B" to completed(), "D" to completed(mapOf("k" to "from-D")))

    val result = FlowVariableMerger.collectInputVariablesDetailed(
      continuumWorkflow = diamond,
      node = diamond.nodes.single { node -> node.id == "C" },
      nodeToOutputsMap = outputs,
    )

    assertEquals(
      listOf(FlowVariableMerger.Conflict(key = "k", targetNodeId = "C", keptFromNodeId = "B", ignoredFromNodeId = "D")),
      result.conflicts,
    )
    // The kept value's provenance still points past B to A, the node that actually set it.
    assertEquals("A", result.variables.getValue("k").sourceId)
  }

  @Test
  fun `collectInputVariables still returns exactly the plain values of the detailed result`() {
    val outputs = mapOf("A" to completed(mapOf("x" to 1)))

    val plain = FlowVariableMerger.collectInputVariables(
      continuumWorkflow = chain,
      node = chain.nodes.single { node -> node.id == "C" },
      nodeToOutputsMap = outputs,
    )
    val detailed = FlowVariableMerger.collectInputVariablesDetailed(
      continuumWorkflow = chain,
      node = chain.nodes.single { node -> node.id == "C" },
      nodeToOutputsMap = outputs,
    )

    assertEquals(plain.variables, detailed.variables.mapValues { (_, sourced) -> sourced.value })
    assertEquals(plain.conflicts, detailed.conflicts)
  }

  @Test
  fun `a cyclic graph does not recurse forever and simply contributes nothing from the cycle`() {
    // Given: a graph the validator would never allow (A -> B -> A), which the preview endpoint may still be asked
    // about while a workflow is mid-edit.
    val cyclic = ContinuumWorkflowModel(
      version = WORKFLOW_SUPPORTED_VERSION_MAX,
      name = "cyclic",
      nodes = listOf(graphNode(id = "A", inputPortIds = listOf("in")), graphNode(id = "B", inputPortIds = listOf("in"))),
      edges = listOf(graphEdge(source = "A", target = "B"), graphEdge(source = "B", target = "A")),
    )

    // When/Then: resolving either node terminates (no StackOverflowError) and yields no variables, since each node's
    // ancestor is itself still being resolved.
    val result = FlowVariableMerger.collectInputVariablesDetailed(
      continuumWorkflow = cyclic,
      node = cyclic.nodes.single { node -> node.id == "A" },
      nodeToOutputsMap = emptyMap(),
    )
    assertTrue(result.variables.isEmpty())
  }
}
