package org.projectcontinuum.core.api.server.service

import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.model.PortData
import org.projectcontinuum.core.commons.model.PortDataStatus
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Tests the tenant and shape check of cached outputs sent with a partial run request. */
class CachedOutputLocationCheckerTest {

  private val lookedUp = mutableListOf<Pair<String, String>>()

  /** The caller "alice" owns run `run-alice` only; every lookup is recorded. */
  private val checker = CachedOutputLocationChecker(
    runOwnership = RunOwnershipLookup { workflowId, ownedBy ->
      lookedUp += workflowId to ownedBy
      workflowId == "run-alice" && ownedBy == "alice"
    },
  )

  private val folder = "20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b"

  private fun table(location: Any, status: PortDataStatus = PortDataStatus.SUCCESS) = PortData(
    status = status,
    contentType = "application/parquet",
    tableSpec = emptyList(),
    data = location,
  )

  private fun variables() = PortData(
    status = PortDataStatus.SUCCESS,
    contentType = "application/json",
    tableSpec = emptyList(),
    data = mapOf("x" to 1),
  )

  private fun check(nodeId: String = "A", portId: String = "out", data: PortData, owner: String = "alice") = checker.check(nodeToOutputsMap = mapOf(nodeId to mapOf(portId to data)), ownedBy = owner)

  private fun location(workflowId: String = "run-alice", nodeId: String = "A", port: String = "out") = "{remote}$workflowId/$nodeId/$folder/output.$port.parquet"

  @Test
  fun `a table output of the caller's own run is accepted`() {
    // Given a well formed location under a run the caller owns, then there is no issue
    assertTrue(actual = check(data = table(location = location())).isEmpty())
  }

  @Test
  fun `an empty cache has nothing to check`() {
    assertTrue(actual = checker.check(nodeToOutputsMap = emptyMap(), ownedBy = "alice").isEmpty())
    assertTrue(actual = lookedUp.isEmpty())
  }

  @Test
  fun `another tenant's run and a nonexistent run give the identical message`() {
    // Given a location under a run of someone else, and one under a run that does not exist
    val foreign = check(data = table(location = location(workflowId = "run-bob")))
    val missing = check(data = table(location = location(workflowId = "run-nobody")))

    // Then both are rejected with exactly the same message, so ids cannot be probed
    assertEquals(expected = 1, actual = foreign.size)
    assertEquals(expected = foreign, actual = missing)
    assertEquals(expected = "A", actual = foreign.single().node)
    assertTrue(actual = "does not point to an output of one of your runs" in foreign.single().message)
    assertTrue(actual = "run-bob" !in foreign.single().message)
  }

  @Test
  fun `a location that does not start with the remote prefix is rejected`() {
    val issues = check(data = table(location = "s3://bucket/run-alice/A/$folder/output.out.parquet"))

    assertTrue(actual = "invalid location" in issues.single().message)
    assertTrue(actual = lookedUp.isEmpty())
  }

  @Test
  fun `a traversal segment is rejected without asking who owns the run`() {
    val inWorkflowId = check(data = table(location = "{remote}../A/$folder/output.out.parquet"))
    val inFolder = check(data = table(location = "{remote}run-alice/A/../output.out.parquet"))

    assertTrue(actual = "invalid location" in inWorkflowId.single().message)
    assertTrue(actual = "invalid location" in inFolder.single().message)
    assertTrue(actual = lookedUp.isEmpty())
  }

  @Test
  fun `a location with too few or too many segments is rejected`() {
    val few = check(data = table(location = "{remote}run-alice/A/output.out.parquet"))
    val many = check(data = table(location = "{remote}run-alice/A/$folder/extra/output.out.parquet"))
    val empty = check(data = table(location = "{remote}run-alice//$folder/output.out.parquet"))

    assertTrue(actual = "invalid location" in few.single().message)
    assertTrue(actual = "invalid location" in many.single().message)
    assertTrue(actual = "invalid location" in empty.single().message)
  }

  @Test
  fun `a location of another node or another port than the one it is sent for is rejected`() {
    val otherNode = check(nodeId = "A", data = table(location = location(nodeId = "B")))
    val otherPort = check(portId = "out", data = table(location = location(port = "other")))

    assertTrue(actual = "invalid location" in otherNode.single().message)
    assertTrue(actual = "invalid location" in otherPort.single().message)
  }

  @Test
  fun `a table output whose data is not a string is rejected`() {
    val issues = check(data = table(location = 42))

    assertTrue(actual = "neither a stored table location nor flow variables" in issues.single().message)
  }

  @Test
  fun `flow variables on the variable port are accepted and read nothing from storage`() {
    assertTrue(actual = check(portId = "\$variable", data = variables()).isEmpty())
    assertTrue(actual = lookedUp.isEmpty())
  }

  @Test
  fun `object data on any other port is rejected`() {
    val issues = check(portId = "out", data = variables())

    assertTrue(actual = "only the '\$variable' port may carry" in issues.single().message)
  }

  @Test
  fun `a failed result is rejected by status and by the error port`() {
    val byStatus = check(data = table(location = location(), status = PortDataStatus.FAILED))
    val byPort = check(
      portId = "\$error",
      data = PortData(status = PortDataStatus.SUCCESS, contentType = "text/plain", tableSpec = emptyList(), data = "boom"),
    )

    assertTrue(actual = "failed node" in byStatus.single().message)
    assertTrue(actual = "failed node" in byPort.single().message)
  }

  @Test
  fun `many outputs of one run cost a single ownership lookup`() {
    // Given three ports across two nodes, all under the same run
    val issues = checker.check(
      nodeToOutputsMap = mapOf(
        "A" to mapOf("out" to table(location = location()), "second" to table(location = location(port = "second"))),
        "B" to mapOf("out" to table(location = location(nodeId = "B"))),
      ),
      ownedBy = "alice",
    )

    // Then all pass and the run was looked up once, for the caller
    assertTrue(actual = issues.isEmpty())
    assertEquals(expected = listOf("run-alice" to "alice"), actual = lookedUp)
  }

  @Test
  fun `every rejected output is reported, naming its node and port`() {
    val issues = checker.check(
      nodeToOutputsMap = mapOf(
        "A" to mapOf("out" to table(location = location(workflowId = "run-bob"))),
        "B" to mapOf("out" to table(location = "nonsense")),
      ),
      ownedBy = "alice",
    )

    assertEquals(expected = listOf("A", "B"), actual = issues.map { it.node })
    assertTrue(actual = issues.all { "'out'" in it.message })
  }
}
