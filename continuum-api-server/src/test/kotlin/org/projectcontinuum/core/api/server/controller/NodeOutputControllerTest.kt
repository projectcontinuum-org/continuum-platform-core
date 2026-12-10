package org.projectcontinuum.core.api.server.controller

import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.projectcontinuum.core.api.server.exception.InvalidRequestException
import org.projectcontinuum.core.api.server.exception.ResourceNotFoundException
import org.projectcontinuum.core.api.server.service.NodeOutputService
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestConstructor.AutowireMode
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

@WebMvcTest(NodeOutputController::class)
@TestConstructor(autowireMode = AutowireMode.ALL)
class NodeOutputControllerTest(
  private val mockMvc: MockMvc,
  @MockitoBean private val nodeOutputService: NodeOutputService,
) {

  @Test
  fun `InvalidRequestException from validation maps to 400 problem detail`() {
    // Spring strips ";..." matrix content from path segments, so match any id here; the repository tests cover
    // the validation of each hostile value.
    whenever(nodeOutputService.getOutput(ownedBy = any(), workflowId = any(), nodeId = any(), outputId = any(), page = any(), pageSize = any()))
      .thenThrow(InvalidRequestException(message = "Invalid workflowId"))

    mockMvc.perform(get("/api/v1/data/{workflowId}/nodes/{nodeId}/outputs/{outputId}", "x'); SELECT 1; --", "1", "output"))
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.status").value(400))
      .andExpect(jsonPath("$.detail").value("Invalid workflowId"))
  }

  @Test
  fun `the user header is passed to the service as the owner`() {
    whenever(nodeOutputService.getOutput(ownedBy = any(), workflowId = any(), nodeId = any(), outputId = any(), page = any(), pageSize = any()))
      .thenThrow(ResourceNotFoundException(message = "Workflow run not found"))

    mockMvc.perform(
      get("/api/v1/data/wf-1/nodes/node-1/outputs/output").header("x-continuum-user-id", "alice"),
    )

    verify(nodeOutputService).getOutput(
      ownedBy = eq(value = "alice"),
      workflowId = eq(value = "wf-1"),
      nodeId = eq(value = "node-1"),
      outputId = eq(value = "output"),
      page = eq(value = 0),
      pageSize = eq(value = 10),
    )
  }

  @Test
  fun `missing user header falls back to anonymous`() {
    whenever(nodeOutputService.getOutput(ownedBy = any(), workflowId = any(), nodeId = any(), outputId = any(), page = any(), pageSize = any()))
      .thenThrow(ResourceNotFoundException(message = "Workflow run not found"))

    mockMvc.perform(get("/api/v1/data/wf-1/nodes/node-1/outputs/output"))

    verify(nodeOutputService).getOutput(
      ownedBy = eq(value = "anonymous"),
      workflowId = eq(value = "wf-1"),
      nodeId = eq(value = "node-1"),
      outputId = eq(value = "output"),
      page = eq(value = 0),
      pageSize = eq(value = 10),
    )
  }

  @Test
  fun `a run the caller does not own is a 404 problem detail that does not reveal why`() {
    whenever(nodeOutputService.getOutput(ownedBy = any(), workflowId = any(), nodeId = any(), outputId = any(), page = any(), pageSize = any()))
      .thenThrow(ResourceNotFoundException(message = "Workflow run not found"))

    mockMvc.perform(
      get("/api/v1/data/wf-1/nodes/node-1/outputs/output").header("x-continuum-user-id", "mallory"),
    )
      .andExpect(status().isNotFound)
      .andExpect(jsonPath("$.status").value(404))
      .andExpect(jsonPath("$.detail").value("Workflow run not found"))
  }

  @Test
  fun `a scheduled run's workflow id with colons reaches the service unchanged`() {
    // Given a service that answers 404 for anything
    whenever(nodeOutputService.getOutput(ownedBy = any(), workflowId = any(), nodeId = any(), outputId = any(), page = any(), pageSize = any()))
      .thenThrow(ResourceNotFoundException(message = "Workflow run not found"))
    val scheduledWorkflowId = "1d0f3c52-7a3b-4c8e-9d4f-2b6a8e1f0c3d-2026-11-22T01:00:00Z"

    // When the output of a scheduled run is requested by its workflow id
    mockMvc.perform(get("/api/v1/data/{workflowId}/nodes/{nodeId}/outputs/{outputId}", scheduledWorkflowId, "node-1", "data"))
      .andExpect(status().isNotFound)

    // Then the id with its colons is what the service checks ownership for
    verify(nodeOutputService).getOutput(
      ownedBy = eq(value = "anonymous"),
      workflowId = eq(value = scheduledWorkflowId),
      nodeId = eq(value = "node-1"),
      outputId = eq(value = "data"),
      page = eq(value = 0),
      pageSize = eq(value = 10),
    )
  }
}
