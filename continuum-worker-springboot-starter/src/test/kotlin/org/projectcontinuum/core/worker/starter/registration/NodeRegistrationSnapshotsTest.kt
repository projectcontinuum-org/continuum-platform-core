package org.projectcontinuum.core.worker.starter.registration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Answers
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.commons.node.ContinuumNodeModel
import org.projectcontinuum.core.worker.starter.registration.fixture.node.DocumentedSampleNodeModel
import org.projectcontinuum.core.worker.starter.registration.fixture.node.UndocumentedSampleNodeModel
import org.projectcontinuum.core.worker.starter.registration.fixture.plain.BrokenNodeModel
import org.projectcontinuum.core.worker.starter.registration.fixture.plain.PlainPackageNodeModel
import org.springframework.beans.factory.ObjectProvider
import java.util.stream.Stream

class NodeRegistrationSnapshotsTest {

  private var providerReads = 0

  private fun providerOf(vararg nodes: ContinuumNodeModel): ObjectProvider<ContinuumNodeModel> {
    // Iterating a provider creates a fresh instance of every prototype node; count how often that happens.
    val provider = mock<ObjectProvider<ContinuumNodeModel>>(defaultAnswer = Answers.CALLS_REAL_METHODS)
    doAnswer {
      providerReads++
      Stream.of(*nodes)
    }.whenever(mock = provider).stream()
    return provider
  }

  @Test
  fun `captures id, feature, documentation, categories and manifest of a node`() {
    // Given a provider with one documented node in a ".node" package; when the nodes are captured; then the snapshot
    // holds its class name, feature id (package without ".node"), documentation, categories, title and manifest.
    val snapshots = NodeRegistrationSnapshots(nodeModels = providerOf(DocumentedSampleNodeModel()))

    val snapshot = snapshots.capture().single()

    assertEquals(DocumentedSampleNodeModel::class.java.name, snapshot.nodeId)
    assertEquals("org.projectcontinuum.core.worker.starter.registration.fixture", snapshot.featureId)
    assertEquals("# Documented sample", snapshot.documentationMarkdown)
    assertEquals(listOf("Analytics", "Text"), snapshot.categories)
    assertEquals("Documented Sample", snapshot.title)
    assertTrue(snapshot.nodeManifestJson.contains(other = "\"title\":\"Documented Sample\""), snapshot.nodeManifestJson)
  }

  @Test
  fun `a node without documentation gets the placeholder text`() {
    // Given a node that has no documentation; when it is captured; then its documentation is the placeholder text.
    val snapshots = NodeRegistrationSnapshots(nodeModels = providerOf(UndocumentedSampleNodeModel()))

    assertEquals("No documentation available", snapshots.capture().single().documentationMarkdown)
  }

  @Test
  fun `a package that does not end in node is the feature id as it is`() {
    // Given a node whose package does not end in ".node"; when it is captured; then the feature id is the package
    // name unchanged.
    val snapshots = NodeRegistrationSnapshots(nodeModels = providerOf(PlainPackageNodeModel()))

    assertEquals(
      "org.projectcontinuum.core.worker.starter.registration.fixture.plain",
      snapshots.capture().single().featureId,
    )
  }

  @Test
  fun `the node models are read exactly once per capture`() {
    // Given a provider with two nodes that counts its reads; when the nodes are captured once; then both nodes are
    // returned and the provider was read exactly once.
    val snapshots = NodeRegistrationSnapshots(
      nodeModels = providerOf(DocumentedSampleNodeModel(), UndocumentedSampleNodeModel()),
    )

    val captured = snapshots.capture()

    assertEquals(2, captured.size)
    assertEquals(1, providerReads)
  }

  @Test
  fun `a node that cannot be read is left out and the others are still captured`() {
    // Given a node whose metadata throws and a healthy node; when the nodes are captured; then only the healthy
    // node is in the result.
    val snapshots = NodeRegistrationSnapshots(
      nodeModels = providerOf(BrokenNodeModel(), DocumentedSampleNodeModel()),
    )

    val captured = snapshots.capture()

    assertEquals(listOf(DocumentedSampleNodeModel::class.java.name), captured.map { it.nodeId })
  }
}
