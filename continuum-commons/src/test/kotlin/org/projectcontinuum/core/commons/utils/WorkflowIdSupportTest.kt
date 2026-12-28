package org.projectcontinuum.core.commons.utils

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.projectcontinuum.core.commons.exception.NodeRuntimeException
import java.nio.file.Files
import java.nio.file.Path

class WorkflowIdSupportTest {

  @TempDir
  lateinit var tempDir: Path

  @Test
  fun `returns a present id unchanged`() {
    assertEquals("wf-1", requireWorkflowId(workflowId = "wf-1", nodeId = "n1", purpose = "storage"))
  }

  @Test
  fun `null id fails non-retriable naming the node and purpose, and writes nothing`() {
    val exception = assertThrows<NodeRuntimeException> {
      writeUnder(workflowId = null)
    }

    assertFalse(exception.isRetriable)
    assertEquals("n1", exception.nodeId)
    assertTrue(exception.message.contains("no workflow id"))
    assertTrue(exception.message.contains("storage"))
    assertTrue(Files.list(tempDir).use { it.count() } == 0L)
  }

  @Test
  fun `empty and blank ids fail like a null id`() {
    listOf("", "  ").forEach { id ->
      assertThrows<NodeRuntimeException> { requireWorkflowId(workflowId = id, nodeId = "n1", purpose = "storage") }
    }
  }

  @Test
  fun `activity overload outside an activity fails with Temporal's IllegalStateException`() {
    assertThrows<IllegalStateException> { requireWorkflowId(nodeId = "n1", purpose = "storage") }
  }

  private fun writeUnder(workflowId: String?) {
    val id = requireWorkflowId(workflowId = workflowId, nodeId = "n1", purpose = "storage")
    Files.createDirectories(tempDir.resolve(id))
  }
}
