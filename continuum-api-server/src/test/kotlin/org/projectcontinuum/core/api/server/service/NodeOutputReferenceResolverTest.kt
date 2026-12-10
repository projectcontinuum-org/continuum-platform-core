package org.projectcontinuum.core.api.server.service

import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * A node output is found through the reference the worker stored in the run record. The record comes from worker
 * events, so only a reference that names exactly the requested run, node and port, in the known shape with an
 * execution folder, is used; everything else counts as "no output".
 */
class NodeOutputReferenceResolverTest {

  private val workflowId = "6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10"
  private val executionFolder = "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"

  /** A run record's output map holding [reference] as the `data` of [nodeId] / [outputId]. */
  private fun outputsWith(reference: Any?, nodeId: String = "normalize", outputId: String = "data"): Map<String, Any> = mapOf(nodeId to mapOf(outputId to mapOf("status" to "SUCCESS", "data" to reference)))

  /** Resolves the output `normalize` / `data` of the test run against [nodeToOutputMap]. */
  private fun resolve(
    nodeToOutputMap: Map<String, Any>,
    requestedWorkflowId: String = workflowId,
    nodeId: String = "normalize",
    outputId: String = "data",
    allowCrossRunReference: Boolean = false,
  ) = NodeOutputReferenceResolver.resolve(
    workflowId = requestedWorkflowId,
    nodeId = nodeId,
    outputId = outputId,
    fileExtension = "parquet",
    nodeToOutputMap = nodeToOutputMap,
    allowCrossRunReference = allowCrossRunReference,
  )

  @Test
  fun `a reference with an execution folder gives that folder`() {
    // Given a reference written by a current worker
    val outputs = outputsWith(reference = "{remote}$workflowId/normalize/$executionFolder/output.data.parquet")

    // Then the output is located in that execution folder
    assertEquals(
      expected = StoredOutputLocation(producerWorkflowId = workflowId, executionFolder = executionFolder),
      actual = resolve(nodeToOutputMap = outputs),
    )
  }

  @Test
  fun `a scheduled run's workflow id with colons is matched as the first segment`() {
    // Given a run id the way Temporal names a scheduled run
    val scheduledWorkflowId = "1d0f3c52-7a3b-4c8e-9d4f-2b6a8e1f0c3d-2026-11-22T01:00:00Z"
    val outputs = outputsWith(reference = "{remote}$scheduledWorkflowId/normalize/$executionFolder/output.data.parquet")

    // Then the reference is accepted for that run
    assertEquals(
      expected = StoredOutputLocation(producerWorkflowId = scheduledWorkflowId, executionFolder = executionFolder),
      actual = resolve(nodeToOutputMap = outputs, requestedWorkflowId = scheduledWorkflowId),
    )
  }

  @Test
  fun `a port id with dots is matched against the whole file name`() {
    // Given a port id that contains dots
    val outputs = outputsWith(
      reference = "{remote}$workflowId/normalize/$executionFolder/output.result.v2.parquet",
      outputId = "result.v2",
    )

    // Then the file name output.<port>.<ext> still matches
    assertEquals(
      expected = StoredOutputLocation(producerWorkflowId = workflowId, executionFolder = executionFolder),
      actual = resolve(nodeToOutputMap = outputs, outputId = "result.v2"),
    )
  }

  @Test
  fun `a partial run can resolve a different producer workflow id`() {
    val producerWorkflowId = "run-that-produced-the-output"
    val outputs = outputsWith(
      reference = "{remote}$producerWorkflowId/normalize/$executionFolder/output.data.parquet",
    )

    assertEquals(
      expected = StoredOutputLocation(producerWorkflowId = producerWorkflowId, executionFolder = executionFolder),
      actual = resolve(nodeToOutputMap = outputs, allowCrossRunReference = true),
    )
  }

  @Test
  fun `no reference for the node or the port is no output`() {
    // Given a record with an output for another node and another port only
    val outputs = outputsWith(reference = "{remote}$workflowId/normalize/$executionFolder/output.data.parquet")

    // Then asking for a different node or port finds nothing
    assertNull(resolve(nodeToOutputMap = outputs, nodeId = "other"))
    assertNull(resolve(nodeToOutputMap = outputs, outputId = "other"))
    assertNull(resolve(nodeToOutputMap = emptyMap()))
    assertNull(resolve(nodeToOutputMap = outputs, allowCrossRunReference = true, nodeId = "other"))
  }

  @Test
  fun `data that is not a string is no output`() {
    // Given port data the worker stores for flow variables and errors: maps, not file references
    val variables = outputsWith(reference = mapOf("count" to 3))
    val missing = outputsWith(reference = null)
    val nodeIsNotAMap = mapOf<String, Any>("normalize" to "not-a-map")

    // Then none of them is used as a path
    assertNull(resolve(nodeToOutputMap = variables))
    assertNull(resolve(nodeToOutputMap = missing))
    assertNull(resolve(nodeToOutputMap = nodeIsNotAMap))
  }

  @ParameterizedTest
  @ValueSource(
    strings = [
      // error text instead of a reference
      "Node failed: division by zero",
      // no {remote} prefix
      "6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/output.data.parquet",
      // another run's output
      "{remote}other-run/normalize/output.data.parquet",
      // another node's output
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/other/output.data.parquet",
      // another port's file
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/output.other.parquet",
      // another extension
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/output.data.csv",
      // a reference without an execution folder (only 3 segments)
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/output.data.parquet",
      // two segments
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/output.data.parquet",
      // five segments
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/a/b/output.data.parquet",
      // an execution folder that would leave the node folder
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/../output.data.parquet",
      // an empty execution folder
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize//output.data.parquet",
      // the current folder
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/./output.data.parquet",
      // a quote in the execution folder
      "{remote}6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10/normalize/a'b/output.data.parquet",
    ],
  )
  fun `a reference that does not name exactly the requested output is no output`(reference: String) {
    // Given a stored reference that is malformed or names something else
    val outputs = outputsWith(reference = reference)

    // Then it is never turned into a location
    assertNull(resolve(nodeToOutputMap = outputs))
  }
}
