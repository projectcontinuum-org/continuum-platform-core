package org.projectcontinuum.core.worker.starter.activity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.projectcontinuum.core.commons.exception.NodeRuntimeException
import org.projectcontinuum.core.commons.validation.NodeIdRule
import java.nio.file.Files
import java.nio.file.Path

/**
 * Where one execution of a run's node keeps its files: the local scratch folder is flat
 * (`<cache>/<workflowId>-<nodeId>/<executionFolder>`), while the object-storage key stays nested
 * (`<workflowId>/<nodeId>/<executionFolder>/...`); a workflow id or combined folder name that could leave the cache
 * folder is refused, and a node id must follow the platform's node id rule.
 */
@Suppress("LargeClass") // many parameterized tests covering the storage layout's safety checks
class NodeRunStorageLayoutTest {

  @TempDir
  lateinit var cacheRoot: Path

  private val workflowId = "6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10"
  private val executionFolder = "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"

  private fun layout(
    workflowId: String = this.workflowId,
    nodeId: String = "n1",
    executionFolder: String = this.executionFolder,
  ) = NodeRunStorageLayout.forWorkflow(
    workflowId = workflowId,
    nodeId = nodeId,
    executionFolder = executionFolder,
    cacheStoragePath = cacheRoot,
  )

  @Test
  fun `the scratch folder is the cache root, the combined workflow-node id and the execution folder`() {
    // Given the flat local-cache shape: <cache>/<workflowId>-<nodeId>/<executionFolder>
    assertEquals(cacheRoot.resolve("$workflowId-n1").resolve(executionFolder), layout().nodeCacheFolder(nodeId = "n1"))
  }

  @Test
  fun `an input file is named after its port inside the execution folder`() {
    assertEquals(
      cacheRoot.resolve("$workflowId-n1").resolve(executionFolder).resolve("input.data.parquet"),
      layout().inputFile(nodeId = "n1", portId = "data"),
    )
  }

  @Test
  fun `the output key and the returned reference nest by workflow id and node id, unlike the local folder`() {
    // When the key of output port "data" of node n1 is built
    val key = layout().outputFileKey(nodeId = "n1", portId = "data")

    // Then the object-storage key nests by <workflowId>/<nodeId>/<executionFolder> (unchanged), even though the local
    // scratch folder is flat (<workflowId>-<nodeId>/<executionFolder>)
    assertEquals("$workflowId/n1/$executionFolder/output.data.parquet", key)
    assertEquals("{remote}$workflowId/n1/$executionFolder/output.data.parquet", layout().remoteReference(relativeKey = key))
  }

  @Test
  fun `the local scratch folder is flat while the object-storage key nests - the two shapes differ`() {
    // Given a layout built for node n1
    val flatLayout = layout()

    // Then the local scratch folder uses the flat combined name, and the object-storage key uses nested ids
    val localFolder = flatLayout.nodeCacheFolder(nodeId = "n1")
    val storageKey = flatLayout.outputFileKey(nodeId = "n1", portId = "data")
    // Local: <cache>/<workflowId>-<nodeId>/<executionFolder>  (flat, no shared workflow level)
    assertEquals(cacheRoot.resolve("$workflowId-n1").resolve(executionFolder), localFolder)
    // Object storage: <workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet  (nested, unchanged)
    assertEquals("$workflowId/n1/$executionFolder/output.data.parquet", storageKey)
  }

  @Test
  fun `two execution folders give two keys, so no attempt overwrites another`() {
    // Given layouts built for two attempts of the same node, each with its own execution folder
    val firstAttempt = layout().outputFileKey(nodeId = "n1", portId = "data")
    val retriedAttempt = layout(executionFolder = "20261203T142502456Z-0a1b2c3d-4e5f-4a6b-9c7d-8e9f0a1b2c3d")
      .outputFileKey(nodeId = "n1", portId = "data")

    // Then they write to different keys
    assertNotEquals(firstAttempt, retriedAttempt)
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "", ".", "..", "a/b", "../escape", "a\\b", "a\u0000b",
      "20261203T142501123Z-6F1C2A3B-4D5E-4F60-8A7B-9C0D1E2F3A4B",
      "20261203T142501123Z", "6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b",
      "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b/..",
    ],
  )
  fun `an unsafe or malformed execution folder is refused as non-retriable`(unsafeFolder: String) {
    // When the layout is built for an execution folder that is not a generated name or could leave the node folder
    val failure = assertThrows<NodeRuntimeException> { layout(executionFolder = unsafeFolder) }

    // Then the error is final, names the workflow and node, and says it is the execution folder that is refused
    assertFalse(failure.isRetriable)
    assertEquals(workflowId, failure.workflowId)
    assertEquals("n1", failure.nodeId)
    assertTrue(failure.message.startsWith(prefix = "Execution folder '"), failure.message)
    // and nothing was created under the cache root
    assertEquals(0L, Files.list(cacheRoot).use { entries -> entries.count() })
  }

  @Test
  fun `a scheduled run's workflow id with colons is accepted and kept as is`() {
    // Given the id shape Temporal gives a run started by a schedule
    val scheduledWorkflowId = "1d0f3c52-7a3b-4c8e-9d4f-2b6a8e1f0c3d-2026-11-22T01:00:00Z"

    // When the layout is built, then nothing is refused and the flat local folder carries the combined name
    val scheduledLayout = assertDoesNotThrow { layout(workflowId = scheduledWorkflowId) }
    assertEquals(
      cacheRoot.resolve("$scheduledWorkflowId-n1").resolve(executionFolder),
      scheduledLayout.nodeCacheFolder(nodeId = "n1"),
    )
    // and the object-storage key nests by workflow id (unchanged), keeping the colons
    assertEquals(
      "$scheduledWorkflowId/n1/$executionFolder/output.data.parquet",
      scheduledLayout.outputFileKey(nodeId = "n1", portId = "data"),
    )
  }

  @ParameterizedTest
  @ValueSource(strings = ["", ".", "..", "a/b", "../escape", "a\\b", "/abs", "a\u0000b"])
  fun `an unsafe workflow id is refused as non-retriable`(unsafeWorkflowId: String) {
    // When the layout is built for an id that could leave the cache folder
    val failure = assertThrows<NodeRuntimeException> { layout(workflowId = unsafeWorkflowId) }

    // Then the error is final and names the workflow and node
    assertFalse(failure.isRetriable)
    assertEquals(unsafeWorkflowId, failure.workflowId)
    assertEquals("n1", failure.nodeId)
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      "", ".", "..", "a/b", "../escape", "../../escape", "a\\b", "..\\escape", "/abs",
      "a\u0000b", "\u0000", "a\tb", "a\nb",
    ],
  )
  fun `an unsafe node id is refused as non-retriable when the layout is built`(unsafeNodeId: String) {
    // When the layout is built for a node whose key could leave the cache folder
    val failure = assertThrows<NodeRuntimeException> { layout(nodeId = unsafeNodeId) }

    // Then the error is final, names the workflow and node, and says it is the node id that is refused
    assertFalse(failure.isRetriable)
    assertEquals(workflowId, failure.workflowId)
    assertEquals(unsafeNodeId, failure.nodeId)
    assertTrue(failure.message.startsWith(prefix = "Node id '"), failure.message)
    assertTrue(failure.message.contains(other = NodeIdRule.PATTERN_TEXT), failure.message)
  }

  @ParameterizedTest
  @ValueSource(strings = ["..", "../escape", "a\\b", "a\u0000b"])
  fun `every per-node path refuses an unsafe node id, not only the one the layout was built for`(unsafeNodeId: String) {
    // Given a layout built for a safe node
    val safeLayout = layout()

    // When a path is asked for another node whose key breaks the node id rule, then each one is refused
    assertThrows<NodeRuntimeException> { safeLayout.nodeCacheFolder(nodeId = unsafeNodeId) }
    assertThrows<NodeRuntimeException> { safeLayout.inputFile(nodeId = unsafeNodeId, portId = "data") }
    assertThrows<NodeRuntimeException> { safeLayout.outputFileKey(nodeId = unsafeNodeId, portId = "data") }
  }

  @ParameterizedTest
  @ValueSource(strings = ["../x", "a/b", "a\\b", "a\u0000b", "a\rb"])
  fun `an input port id with a path separator or a control character is refused`(unsafePortId: String) {
    // When the input file is asked for a port whose id could leave the node folder
    val failure = assertThrows<NodeRuntimeException> { layout().inputFile(nodeId = "n1", portId = unsafePortId) }

    // Then the error is final and names the port
    assertFalse(failure.isRetriable)
    assertTrue(failure.message.contains("Input port id '$unsafePortId'"), failure.message)
  }

  @ParameterizedTest
  @ValueSource(strings = ["1", "42", "n1", "Node_3", "_", "create_table", "A1b2C3"])
  fun `a node id that follows the node id rule is accepted and kept as is`(nodeId: String) {
    // When the layout is built for a node key the workbench (numeric ids) or a hand-written workflow could use
    val nodeLayout = assertDoesNotThrow { layout(nodeId = nodeId) }

    // Then its flat local folder and its nested object-storage key both carry the node id unchanged
    assertEquals(cacheRoot.resolve("$workflowId-$nodeId").resolve(executionFolder), nodeLayout.nodeCacheFolder(nodeId = nodeId))
    assertEquals("$workflowId/$nodeId/$executionFolder/output.data.parquet", nodeLayout.outputFileKey(nodeId = nodeId, portId = "data"))
  }

  @Test
  fun `a node id of exactly the maximum length is accepted`() {
    // Given a node id of 64 letters, the longest the rule allows
    val longestNodeId = "a".repeat(n = NodeIdRule.MAX_LENGTH)

    // When the layout is built, then nothing is refused
    assertDoesNotThrow { layout(nodeId = longestNodeId).nodeCacheFolder(nodeId = longestNodeId) }
  }

  @ParameterizedTest
  @ValueSource(strings = ["node-2", "a.b", "...", "trigger:1", "5f2c9a1e-0d4b-4a7e-9c3f-1b2a3c4d5e6f", "a b", "ä", "x\$"])
  fun `a node id outside the node id rule is refused even when it would be a harmless folder name`(nodeId: String) {
    // Given a node key with a hyphen, dot, colon, space or non-ASCII letter: a safe folder name, but not a valid node id
    // When the layout is built for it
    val failure = assertThrows<NodeRuntimeException> { layout(nodeId = nodeId) }

    // Then the worker refuses it as final, with the same rule the api-server applies at start
    assertFalse(failure.isRetriable)
    assertEquals(nodeId, failure.nodeId)
    assertTrue(failure.message.contains(other = NodeIdRule.RULE_DESCRIPTION), failure.message)
  }

  @Test
  fun `a node id longer than the maximum length is refused`() {
    // Given a node id one character longer than the rule allows
    val tooLongNodeId = "a".repeat(n = NodeIdRule.MAX_LENGTH + 1)

    // When the layout is built, then it is refused as final
    val failure = assertThrows<NodeRuntimeException> { layout(nodeId = tooLongNodeId) }
    assertFalse(failure.isRetriable)
  }

  @Test
  fun `a node id with a NUL character is refused as final instead of failing with a retryable path error`() {
    // Given a hand-written workflow whose node key contains a NUL character, which Java cannot put into a file path
    val nulNodeId = "node\u0000one"

    // When the layout is built for that node
    val failure = assertThrows<NodeRuntimeException> { layout(nodeId = nulNodeId) }

    // Then the guard refuses it with its own final error, so the worker fails the node once instead of retrying
    assertFalse(failure.isRetriable)
    assertEquals(nulNodeId, failure.nodeId)
    assertTrue(failure.message.startsWith(prefix = "Node id '"), failure.message)
    // And nothing was created under the cache root
    assertEquals(0L, Files.list(cacheRoot).use { entries -> entries.count() })
  }

  @Test
  fun `an unsafe workflow id is still rejected by the folder-escape check after flattening`() {
    // Given a workflow id with a path separator, which could leave the cache root even with the flat combined name
    val unsafeWorkflowId = "../escape"

    // When the layout is built for it
    val failure = assertThrows<NodeRuntimeException> { layout(workflowId = unsafeWorkflowId) }

    // Then it is refused as non-retriable with the workflow-id message, before any folder is created
    assertFalse(failure.isRetriable)
    assertEquals(unsafeWorkflowId, failure.workflowId)
    assertTrue(failure.message.contains("Workflow id '$unsafeWorkflowId' cannot be used"), failure.message)
    assertEquals(0L, Files.list(cacheRoot).use { entries -> entries.count() })
  }

  @Test
  fun `a workflow id with a control character is rejected before any folder is created`() {
    // Given a workflow id with a control character, which no folder name needs
    val unsafeWorkflowId = "wf\u0000id"

    // When the layout is built for it
    val failure = assertThrows<NodeRuntimeException> { layout(workflowId = unsafeWorkflowId) }

    // Then it is refused as non-retriable
    assertFalse(failure.isRetriable)
    assertEquals(unsafeWorkflowId, failure.workflowId)
    assertEquals(0L, Files.list(cacheRoot).use { entries -> entries.count() })
  }

  @Test
  fun `a workflow id with a hyphen does not collide with a node id separator`() {
    // Given a workflow id that contains a hyphen (common: UUIDs, scheduled ids) and a valid node id
    val hyphenatedWorkflowId = "6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10"
    val nodeId = "n1"

    // When the layout is built, then the flat folder name is the concatenation and it resolves inside the cache root
    val safeLayout = assertDoesNotThrow { layout(workflowId = hyphenatedWorkflowId, nodeId = nodeId) }
    assertEquals(
      cacheRoot.resolve("$hyphenatedWorkflowId-$nodeId").resolve(executionFolder),
      safeLayout.nodeCacheFolder(nodeId = nodeId),
    )
  }
}
