package org.projectcontinuum.core.orchestration.workflow.fixtures

import com.fasterxml.jackson.databind.ObjectMapper
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.projectcontinuum.core.orchestration.config.TemporalPayloadMapperFactory

object WorkflowFixtures {

  // The Temporal payload mapper (Jackson 2) is configured explicitly so the fixture reads workflow JSON the same
  // way the live service serializes and deserializes Temporal payloads.
  val objectMapper: ObjectMapper = TemporalPayloadMapperFactory.createPayloadMapper()

  fun loadWorkflow(classpathResource: String): ContinuumWorkflowModel {
    val stream = WorkflowFixtures::class.java.getResourceAsStream(classpathResource)
      ?: error("Fixture not found on classpath: $classpathResource")
    return stream.use { objectMapper.readValue(it, ContinuumWorkflowModel::class.java) }
  }
}
