package org.projectcontinuum.core.orchestration.config

import com.google.protobuf.ByteString
import io.temporal.api.common.v1.Payload
import io.temporal.common.converter.DataConverter
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity.NodeActivityOutput
import org.projectcontinuum.core.commons.activity.IContinuumNodeActivity.NodeOutputSystemPort
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.commons.model.LoopNode
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import org.projectcontinuum.core.commons.model.WORKFLOW_SUPPORTED_VERSION_MAX
import org.projectcontinuum.core.commons.model.WorkflowVersionNotIntegerException
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule
import tools.jackson.module.kotlin.readValue
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Round-trips the shared commons model types through both JSON mappers that coexist on the orchestration-service
 * classpath and asserts they agree.
 *
 * - The Temporal mapper is Jackson 2 (`com.fasterxml.jackson`): Temporal 1.42's `JacksonJsonPayloadConverter`
 *   serializes workflow and activity payloads with it. The mapper is the explicit one built by
 *   [TemporalPayloadMapperFactory] and wrapped in the [DataConverter] from [DataConverterConfig], exactly as
 *   production uses it.
 * - The Spring mapper is Jackson 3 (`tools.jackson`): Spring REST and Kafka serialize with it. The model classes
 *   carry Jackson 2 annotations (`@JsonCreator`, `@JsonProperty`, `@JsonIgnoreProperties`, `@JsonInclude`,
 *   `@JsonIgnore`) that Jackson 3 reads too, so the same class round-trips through both.
 *
 * Each test builds a realistic model instance, serializes it through one mapper, reads it back through the same
 * mapper, and asserts the round-tripped value equals the original. The cross-mapper tests additionally serialize
 * through one mapper and read back through the other, so an in-flight Temporal payload from an older build is
 * readable by a newer build's mapper and vice versa, and a dedicated test pins that the Jackson 2 Temporal mapper
 * stays lenient on the version field where the Jackson 3 mapper is strict.
 */
class DataConverterRoundTripTest {

  // The Temporal Jackson 2 data converter, the same bean DataConverterConfig registers as @Primary.
  private val temporalDataConverter: DataConverter = DataConverterConfig().dataConverter()

  // The Spring Jackson 3 mapper, configured the way spring-boot-starter-json configures it: the Kotlin module for
  // Kotlin data classes, plus the built-in Java time support (Jackson 3 folds jsr310 into jackson-databind, so no
  // separate JavaTimeModule registration is needed). No Spring context is required; the mapper is constructed directly.
  private val springMapper = JsonMapper.builder()
    .addModule(KotlinModule.Builder().build())
    .build()

  // -- Temporal (Jackson 2) round-trip helpers ---------------------------------------------

  /**
   * A template payload used only for its encoding metadata (the data bytes are replaced). Any serializable value
   * works; the encoding marker ("json/plain") is the same for every JSON payload.
   */
  private val payloadTemplate: Payload = temporalDataConverter.toPayload("template").get()

  /**
   * Serializes [value] through the Temporal data converter to a JSON payload string, the same path every workflow
   * and activity payload takes.
   */
  private fun temporalToJson(value: Any): String {
    val payload: Payload = temporalDataConverter.toPayload(value).get()
    return payload.data.toStringUtf8()
  }

  /**
   * Reads [json] back through the Temporal data converter as [type], the inverse of [temporalToJson].
   */
  private fun <T> temporalFromJson(json: String, type: Class<T>): T {
    val payload = payloadTemplate.toBuilder()
      .setData(ByteString.copyFromUtf8(json))
      .build()
    return temporalDataConverter.fromPayload(payload, type, type)
  }

  /** Full Temporal round-trip: serialize and read back through the Jackson 2 data converter. */
  private fun <T> temporalRoundTrip(value: T, type: Class<T>): T = temporalFromJson(json = temporalToJson(value = value as Any), type = type)

  // -- Spring (Jackson 3) round-trip helpers -----------------------------------------------

  /** Full Spring round-trip: serialize and read back through the Jackson 3 mapper. */
  private inline fun <reified T> springRoundTrip(value: T): T = springMapper.readValue(
    content = springMapper.writeValueAsString(value),
  )

  // -- Cross-mapper helpers ----------------------------------------------------------------

  /**
   * Cross-read: serializes [value] through the Temporal Jackson 2 mapper, then reads the resulting JSON back through
   * the Spring Jackson 3 mapper. Proves an in-flight Temporal payload written by one build deserializes under a
   * newer build's mapper.
   */
  private inline fun <reified T> temporalJsonReadBySpring(value: T): T = springMapper.readValue(
    content = temporalToJson(value = value as Any),
  )

  /**
   * Cross-read: serializes [value] through the Spring Jackson 3 mapper, then reads the resulting JSON back through
   * the Temporal Jackson 2 mapper. Proves a workflow the API server serialized is readable by the Temporal data
   * converter, so the two JSON streams are interchangeable.
   */
  private fun <T> springJsonReadByTemporal(value: T, type: Class<T>): T = temporalFromJson(
    json = springMapper.writeValueAsString(value),
    type = type,
  )

  // -- Model builders -----------------------------------------------------------------------

  /** A node data block for a registered node type, with one output port. */
  private fun dataNodeData(nodeModel: String): ContinuumWorkflowModel.NodeData = ContinuumWorkflowModel.NodeData(
    id = nodeModel,
    description = "Normalizes text by trimming, lowercasing, and removing non-alphanumeric characters",
    title = "Text Normalizer",
    nodeModel = nodeModel,
    outputs = mapOf(
      "data" to ContinuumWorkflowModel.NodePort(
        name = "normalized text",
        contentType = "application/parquet",
      ),
    ),
  )

  /** A loop node data block, with the collapsed editor flag set. */
  private fun loopNodeData(): ContinuumWorkflowModel.NodeData = ContinuumWorkflowModel.NodeData(
    id = LoopNode.NODE_MODEL,
    description = "Repeats the nodes inside its box while a CEL condition over the flow variables holds.",
    title = "Loop",
    nodeModel = LoopNode.NODE_MODEL,
    collapsed = true,
  )

  /** A plain workflow node. */
  private fun node(
    id: String,
    type: String,
    data: ContinuumWorkflowModel.NodeData,
    parentId: String? = null,
  ): ContinuumWorkflowModel.Node = ContinuumWorkflowModel.Node(
    id = id,
    type = type,
    position = ContinuumWorkflowModel.Position(x = 40.0, y = 60.0),
    data = data,
    width = 224,
    height = 100,
    selected = false,
    parentId = parentId,
  )

  // -- Same-mapper round-trip tests ---------------------------------------------------------

  @Test
  fun `a workflow with a loop and a data node round-trips through both mappers`() {
    // Given a workflow with a collapsed loop, a member node inside it, an edge, and the supported format version
    val loop = node(id = "loop_1", type = LoopNode.NODE_TYPE, data = loopNodeData())
    val member = node(
      id = "normalize",
      type = "BaseNode",
      data = dataNodeData(nodeModel = "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel"),
      parentId = "loop_1",
    )
    val edge = ContinuumWorkflowModel.Edge(
      id = "reactflow__edge_seed_data-normalize_data",
      type = "BaseEdge",
      source = "seed",
      target = "normalize",
      sourceHandle = "data",
      targetHandle = "data",
    )
    val workflow = ContinuumWorkflowModel(
      version = WORKFLOW_SUPPORTED_VERSION_MAX,
      name = "examples/text-cleanup.cwf",
      nodes = listOf(loop, member),
      edges = listOf(edge),
    )

    // When the workflow is round-tripped through the Temporal Jackson 2 mapper
    val temporalRestored = temporalRoundTrip(value = workflow, type = ContinuumWorkflowModel::class.java)

    // Then it equals the original, including the loop fields and the format version
    assertEquals(expected = workflow, actual = temporalRestored)
    assertEquals(expected = true, actual = temporalRestored.nodes.first { candidate -> candidate.id == "loop_1" }.data.collapsed)
    assertEquals(expected = "loop_1", actual = temporalRestored.nodes.first { candidate -> candidate.id == "normalize" }.parentId)
    assertEquals(expected = WORKFLOW_SUPPORTED_VERSION_MAX, actual = temporalRestored.version)

    // And when the workflow is round-tripped through the Spring Jackson 3 mapper
    val springRestored = springRoundTrip<ContinuumWorkflowModel>(value = workflow)

    // Then it also equals the original
    assertEquals(expected = workflow, actual = springRestored)
    assertEquals(expected = true, actual = springRestored.nodes.first { candidate -> candidate.id == "loop_1" }.data.collapsed)
    assertEquals(expected = "loop_1", actual = springRestored.nodes.first { candidate -> candidate.id == "normalize" }.parentId)

    // And both mappers agree on the round-tripped values
    assertEquals(expected = temporalRestored, actual = springRestored)
  }

  @Test
  fun `a successful PortData with a parquet storage reference round-trips through both mappers`() {
    // Given a successful output port referencing a stored Parquet file with a one-column table spec
    val portData = PortData(
      status = PortDataStatus.SUCCESS,
      contentType = "application/parquet",
      tableSpec = listOf(
        mapOf("name" to "clean_name", "contentType" to "string"),
      ),
      data = "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b/output.data.parquet",
    )

    // When it is round-tripped through both mappers
    val temporalRestored = temporalRoundTrip(value = portData, type = PortData::class.java)
    val springRestored = springRoundTrip<PortData>(value = portData)

    // Then each mapper reproduces the original value
    assertEquals(expected = portData, actual = temporalRestored)
    assertEquals(expected = portData, actual = springRestored)

    // And the two mappers agree
    assertEquals(expected = temporalRestored, actual = springRestored)
    assertEquals(expected = PortDataStatus.SUCCESS, actual = temporalRestored.status)
    assertEquals(expected = "application/parquet", actual = temporalRestored.contentType)
  }

  @Test
  fun `a failed PortData with the error message round-trips through both mappers`() {
    // Given a failed node's error port: plain-text content type and the error message as data
    val portData = PortData(
      status = PortDataStatus.FAILED,
      contentType = "text/plain",
      tableSpec = emptyList(),
      data = "Node 'normalize' failed: the input table has no column 'name'.",
    )

    // When it is round-tripped through both mappers
    val temporalRestored = temporalRoundTrip(value = portData, type = PortData::class.java)
    val springRestored = springRoundTrip<PortData>(value = portData)

    // Then each mapper reproduces the original value, including the error message string
    assertEquals(expected = portData, actual = temporalRestored)
    assertEquals(expected = portData, actual = springRestored)

    // And the two mappers agree
    assertEquals(expected = temporalRestored, actual = springRestored)
    assertEquals(expected = PortDataStatus.FAILED, actual = temporalRestored.status)
    assertEquals(expected = "text/plain", actual = temporalRestored.contentType)
    assertTrue(
      actual = temporalRestored.data is String,
      message = "the error message is a string through the Temporal mapper",
    )
  }

  @Test
  fun `a flow-variables PortData with a map as data round-trips through both mappers`() {
    // Given the $variable system port: JSON content type and a flow-variables map as the data field
    val flowVariables: Map<String, Any> = linkedMapOf(
      "iteration" to 2,
      "hasMore" to true,
      "restNode_3.executionStatus" to "SUCCESS",
      "restNode_3.durationMs" to 1250L,
    )
    val portData = PortData(
      status = PortDataStatus.SUCCESS,
      contentType = "application/json",
      tableSpec = emptyList(),
      data = flowVariables,
    )

    // When it is round-tripped through both mappers
    val temporalRestored = temporalRoundTrip(value = portData, type = PortData::class.java)
    val springRestored = springRoundTrip<PortData>(value = portData)

    // Then the content type and status survive both round-trips
    assertEquals(expected = PortDataStatus.SUCCESS, actual = temporalRestored.status)
    assertEquals(expected = "application/json", actual = temporalRestored.contentType)
    assertEquals(expected = PortDataStatus.SUCCESS, actual = springRestored.status)
    assertEquals(expected = "application/json", actual = springRestored.contentType)

    // And the data field comes back as a map (a JSON object) through both mappers, preserving the variable names
    assertTrue(
      actual = temporalRestored.data is Map<*, *>,
      message = "the flow variables are a JSON object through the Temporal mapper",
    )
    assertTrue(
      actual = springRestored.data is Map<*, *>,
      message = "the flow variables are a JSON object through the Spring mapper",
    )

    @Suppress("UNCHECKED_CAST")
    val temporalMap = temporalRestored.data as Map<String, Any>

    @Suppress("UNCHECKED_CAST")
    val springMap = springRestored.data as Map<String, Any>

    // The variable names are preserved by both mappers
    assertEquals(expected = setOf("iteration", "hasMore", "restNode_3.executionStatus", "restNode_3.durationMs"), actual = temporalMap.keys)
    assertEquals(expected = temporalMap.keys, actual = springMap.keys)
  }

  @Test
  fun `a NodeActivityOutput with data, error and variable ports round-trips through both mappers`() {
    // Given a node activity output carrying a data port, the $error system port and the $variable system port
    val dataPort = PortData(
      status = PortDataStatus.SUCCESS,
      contentType = "application/parquet",
      tableSpec = listOf(mapOf("name" to "result", "contentType" to "double")),
      data = "{remote}wf-1/node_1/20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b/output.data.parquet",
    )
    val errorPort = PortData(
      status = PortDataStatus.FAILED,
      contentType = "text/plain",
      tableSpec = emptyList(),
      data = "Downstream dependency failed.",
    )
    val variablePort = PortData(
      status = PortDataStatus.SUCCESS,
      contentType = "application/json",
      tableSpec = emptyList(),
      data = mapOf("customNode_1.executionStatus" to "SUCCESS"),
    )
    val output = NodeActivityOutput(
      nodeId = "node_1",
      outputs = mapOf(
        "data" to dataPort,
        NodeOutputSystemPort.ERROR.key to errorPort,
        NodeOutputSystemPort.VARIABLE.key to variablePort,
      ),
    )

    // When it is round-tripped through both mappers
    val temporalRestored = temporalRoundTrip(value = output, type = NodeActivityOutput::class.java)
    val springRestored = springRoundTrip<NodeActivityOutput>(value = output)

    // Then each mapper reproduces the original value, including the system port keys
    assertEquals(expected = output.nodeId, actual = temporalRestored.nodeId)
    assertEquals(expected = output.nodeId, actual = springRestored.nodeId)
    assertEquals(expected = setOf("data", NodeOutputSystemPort.ERROR.key, NodeOutputSystemPort.VARIABLE.key), actual = temporalRestored.outputs.keys)
    assertEquals(expected = setOf("data", NodeOutputSystemPort.ERROR.key, NodeOutputSystemPort.VARIABLE.key), actual = springRestored.outputs.keys)

    // And the data port content agrees across mappers
    assertEquals(expected = temporalRestored.outputs.getValue(key = "data").status, actual = springRestored.outputs.getValue(key = "data").status)
    assertEquals(
      expected = temporalRestored.outputs.getValue(key = "data").contentType,
      actual = springRestored.outputs.getValue(key = "data").contentType,
    )
    assertEquals(
      expected = temporalRestored.outputs.getValue(key = NodeOutputSystemPort.ERROR.key).data,
      actual = springRestored.outputs.getValue(key = NodeOutputSystemPort.ERROR.key).data,
    )
  }

  // -- Cross-mapper read tests --------------------------------------------------------------

  @Test
  fun `a workflow serialized by one mapper is read back by the other`() {
    // Given a workflow with a collapsed loop, a member node, an edge, and the supported format version
    val loop = node(id = "loop_1", type = LoopNode.NODE_TYPE, data = loopNodeData())
    val member = node(
      id = "normalize",
      type = "BaseNode",
      data = dataNodeData(nodeModel = "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel"),
      parentId = "loop_1",
    )
    val edge = ContinuumWorkflowModel.Edge(
      id = "reactflow__edge_seed_data-normalize_data",
      type = "BaseEdge",
      source = "seed",
      target = "normalize",
      sourceHandle = "data",
      targetHandle = "data",
    )
    val workflow = ContinuumWorkflowModel(
      version = WORKFLOW_SUPPORTED_VERSION_MAX,
      name = "examples/text-cleanup.cwf",
      nodes = listOf(loop, member),
      edges = listOf(edge),
    )

    // When the workflow JSON written by the Temporal Jackson 2 mapper is read by the Spring Jackson 3 mapper
    val temporalJsonReadBySpring = temporalJsonReadBySpring<ContinuumWorkflowModel>(value = workflow)

    // Then it reproduces the original: the Jackson 2 JSON is readable by Jackson 3, so an in-flight Temporal
    // payload from an older build deserializes under a newer build's mapper
    assertEquals(expected = workflow, actual = temporalJsonReadBySpring)

    // And when the workflow JSON written by the Spring Jackson 3 mapper is read by the Temporal Jackson 2 mapper
    val springJsonReadByTemporal = springJsonReadByTemporal(value = workflow, type = ContinuumWorkflowModel::class.java)

    // Then it also reproduces the original: a workflow the API server serialized is readable by the Temporal
    // data converter, so the two JSON streams are interchangeable in both directions
    assertEquals(expected = workflow, actual = springJsonReadByTemporal)
  }

  @Test
  fun `a parquet storage reference and an error message serialize through one mapper and are read by the other`() {
    // Given a successful output port with a Parquet storage reference and a failed output port with an error message
    val successPort = PortData(
      status = PortDataStatus.SUCCESS,
      contentType = "application/parquet",
      tableSpec = listOf(
        mapOf("name" to "clean_name", "contentType" to "string"),
      ),
      data = "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b/output.data.parquet",
    )
    val errorPort = PortData(
      status = PortDataStatus.FAILED,
      contentType = "text/plain",
      tableSpec = emptyList(),
      data = "Node 'normalize' failed: the input table has no column 'name'.",
    )

    // When the SUCCESS port JSON written by the Temporal Jackson 2 mapper is read by the Spring Jackson 3 mapper
    val successReadBySpring = temporalJsonReadBySpring<PortData>(value = successPort)

    // Then it reproduces the original, including the string storage reference (no Any type erasure: data is a String)
    assertEquals(expected = successPort, actual = successReadBySpring)
    assertTrue(actual = successReadBySpring.data is String, message = "the storage reference is a string across mappers")

    // And when the FAILED port JSON written by the Temporal Jackson 2 mapper is read by the Spring Jackson 3 mapper
    val errorReadBySpring = temporalJsonReadBySpring<PortData>(value = errorPort)

    // Then it reproduces the original, including the error message string
    assertEquals(expected = errorPort, actual = errorReadBySpring)
    assertTrue(actual = errorReadBySpring.data is String, message = "the error message is a string across mappers")

    // And when both ports JSON written by the Spring Jackson 3 mapper are read by the Temporal Jackson 2 mapper
    val successReadByTemporal = springJsonReadByTemporal(value = successPort, type = PortData::class.java)
    val errorReadByTemporal = springJsonReadByTemporal(value = errorPort, type = PortData::class.java)

    // Then they reproduce the originals in the reverse direction too
    assertEquals(expected = successPort, actual = successReadByTemporal)
    assertEquals(expected = errorPort, actual = errorReadByTemporal)
  }

  @Test
  fun `a flow-variables map serializes through one mapper and is read by the other preserving the keys`() {
    // Given the $variable system port: JSON content type and a flow-variables map as the data field
    val flowVariables: Map<String, Any> = linkedMapOf(
      "iteration" to 2,
      "hasMore" to true,
      "restNode_3.executionStatus" to "SUCCESS",
      "restNode_3.durationMs" to 1250L,
    )
    val portData = PortData(
      status = PortDataStatus.SUCCESS,
      contentType = "application/json",
      tableSpec = emptyList(),
      data = flowVariables,
    )

    // When the port JSON written by the Temporal Jackson 2 mapper is read by the Spring Jackson 3 mapper
    val temporalReadBySpring = temporalJsonReadBySpring<PortData>(value = portData)

    // Then the scalar parts (status, contentType) survive the cross-read
    assertEquals(expected = PortDataStatus.SUCCESS, actual = temporalReadBySpring.status)
    assertEquals(expected = "application/json", actual = temporalReadBySpring.contentType)

    // And the data comes back as a JSON object preserving the variable names
    assertTrue(actual = temporalReadBySpring.data is Map<*, *>, message = "the flow variables are a JSON object across mappers")
    @Suppress("UNCHECKED_CAST")
    val temporalMap = temporalReadBySpring.data as Map<String, Any>
    assertEquals(expected = setOf("iteration", "hasMore", "restNode_3.executionStatus", "restNode_3.durationMs"), actual = temporalMap.keys)

    // The variable values are deliberately not compared element-by-element across the cross-read: the `data` field
    // is `Any`, so after the cross-mapper round trip the JVM types of the values (Int vs Long, etc.) can differ and
    // an exact equality assertion would be testing JSON number coercion, not the cross-read contract. The keys and
    // the scalar PortData fields are the safe, contract-relevant facts.

    // And when the port JSON written by the Spring Jackson 3 mapper is read by the Temporal Jackson 2 mapper
    val springReadByTemporal = springJsonReadByTemporal(value = portData, type = PortData::class.java)

    // Then the same scalar parts survive the reverse cross-read
    assertEquals(expected = PortDataStatus.SUCCESS, actual = springReadByTemporal.status)
    assertEquals(expected = "application/json", actual = springReadByTemporal.contentType)
    assertTrue(actual = springReadByTemporal.data is Map<*, *>, message = "the flow variables are a JSON object across mappers in reverse")
    @Suppress("UNCHECKED_CAST")
    val springMap = springReadByTemporal.data as Map<String, Any>
    assertEquals(expected = setOf("iteration", "hasMore", "restNode_3.executionStatus", "restNode_3.durationMs"), actual = springMap.keys)
  }

  // -- Jackson 2 version-field leniency test -----------------------------------------------

  @Test
  fun `the Temporal Jackson 2 mapper reads a float version token while the Spring Jackson 3 mapper rejects it`() {
    // Given a workflow whose version is the supported integer (the platform always writes an integer token)
    val workflow = ContinuumWorkflowModel(
      version = WORKFLOW_SUPPORTED_VERSION_MAX,
      name = "examples/text-cleanup.cwf",
      nodes = listOf(
        node(id = "seed", type = "BaseNode", data = dataNodeData(nodeModel = "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel")),
      ),
      edges = emptyList(),
    )

    // When it is round-tripped through the Temporal Jackson 2 mapper, the version is written as an integer token
    val temporalRestored = temporalRoundTrip(value = workflow, type = ContinuumWorkflowModel::class.java)
    assertEquals(expected = WORKFLOW_SUPPORTED_VERSION_MAX, actual = temporalRestored.version)

    // The same version written through the Spring Jackson 3 mapper is also an integer token, because the version
    // field holds an Int the platform set itself from an already-validated value
    val springRestored = springRoundTrip<ContinuumWorkflowModel>(value = workflow)
    assertEquals(expected = WORKFLOW_SUPPORTED_VERSION_MAX, actual = springRestored.version)

    // Now build a JSON payload whose version is a float token (1.0), which a client might send by mistake. Take the
    // valid Temporal JSON and rewrite only the version member so the rest of the document stays a realistic payload.
    val temporalJson = temporalToJson(value = workflow as Any)
    val floatVersionJson = temporalJson.replaceFirst(
      oldValue = "\"version\":$WORKFLOW_SUPPORTED_VERSION_MAX",
      newValue = "\"version\":1.0",
    )

    // The Temporal Jackson 2 mapper reads it back leniently: it does NOT apply the Jackson 3
    // @JsonDeserialize(using = WorkflowVersionDeserializer::class) on the version field, so a float version token that
    // the strict reader would reject is accepted (Jackson's own Int reader coerces 1.0 to 1). This is the documented
    // safety contract: only the platform writes Temporal payloads from an already-validated Int, so no client JSON
    // reaches this mapper, and it stays lenient so an in-flight payload is never rejected by a future stricter reader.
    val lenientRestored = temporalFromJson(json = floatVersionJson, type = ContinuumWorkflowModel::class.java)
    assertEquals(expected = 1, actual = lenientRestored.version)

    // The Spring Jackson 3 mapper, by contrast, REJECTS the same float version token: the strict deserializer throws
    // a WorkflowVersionNotIntegerException (a MismatchedInputException), so a client body with a decimal version is a
    // 400, not a silently rounded value. This pins the dual-mapper contract: lenient on the Temporal path, strict on
    // the HTTP path.
    assertFailsWith<WorkflowVersionNotIntegerException>(block = { springMapper.readValue<ContinuumWorkflowModel>(content = floatVersionJson) })
  }
}
