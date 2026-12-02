package org.projectcontinuum.core.worker.starter.activity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
 * Where one run's node files live: everything is keyed by the workflow id, the layout is a pure function of the
 * workflow, node and port ids, a workflow id that could leave the cache folder is refused, and a node id must follow
 * the platform's node id rule.
 */
class NodeRunStorageLayoutTest {

  @TempDir
  lateinit var cacheRoot: Path

  private val workflowId = "6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10"

  private fun layout(workflowId: String = this.workflowId, nodeId: String = "n1") =
    NodeRunStorageLayout.forWorkflow(workflowId = workflowId, nodeId = nodeId, cacheStoragePath = cacheRoot)

  @Test
  fun `the node scratch folder is the cache root, the workflow id and the node id`() {
    assertEquals(cacheRoot.resolve(workflowId).resolve("n1"), layout().nodeCacheFolder(nodeId = "n1"))
  }

  @Test
  fun `an input file is named after its port inside the node folder`() {
    assertEquals(
      cacheRoot.resolve(workflowId).resolve("n1").resolve("input.data.parquet"),
      layout().inputFile(nodeId = "n1", portId = "data")
    )
  }

  @Test
  fun `the output key and the returned reference start with the workflow id`() {
    // When the key of output port "data" of node n1 is built
    val key = layout().outputFileKey(nodeId = "n1", portId = "data")

    // Then the key is relative (the bucket base path is added on upload) and the reference marks it remote
    assertEquals("$workflowId/n1/output.data.parquet", key)
    assertEquals("{remote}$workflowId/n1/output.data.parquet", layout().remoteReference(relativeKey = key))
  }

  @Test
  fun `the same ids always give the same key, so a retried attempt overwrites its own file`() {
    // Given two layouts built for two attempts of the same node
    val firstAttempt = layout().outputFileKey(nodeId = "n1", portId = "data")
    val retriedAttempt = layout().outputFileKey(nodeId = "n1", portId = "data")

    // Then both write to the same key
    assertEquals(firstAttempt, retriedAttempt)
  }

  @Test
  fun `a scheduled run's workflow id with colons is accepted and kept as is`() {
    // Given the id shape Temporal gives a run started by a schedule
    val scheduledWorkflowId = "1d0f3c52-7a3b-4c8e-9d4f-2b6a8e1f0c3d-2026-11-22T01:00:00Z"

    // When the layout is built, then nothing is refused and the folder is that id under the root
    val scheduledLayout = assertDoesNotThrow { layout(workflowId = scheduledWorkflowId) }
    assertEquals(cacheRoot.resolve(scheduledWorkflowId).resolve("n1"), scheduledLayout.nodeCacheFolder(nodeId = "n1"))
    assertEquals("$scheduledWorkflowId/n1/output.data.parquet", scheduledLayout.outputFileKey(nodeId = "n1", portId = "data"))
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
      "a\u0000b", "\u0000", "a\tb", "a\nb"
    ]
  )
  fun `an unsafe node id is refused as non-retriable when the layout is built`(unsafeNodeId: String) {
    // When the layout is built for a node whose key could leave the run folder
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

    // When a path is asked for another node whose key could leave the run folder, then each one is refused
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

    // Then its folder and key carry the node id unchanged
    assertEquals(cacheRoot.resolve(workflowId).resolve(nodeId), nodeLayout.nodeCacheFolder(nodeId = nodeId))
    assertEquals("$workflowId/$nodeId/output.data.parquet", nodeLayout.outputFileKey(nodeId = nodeId, portId = "data"))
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
}
