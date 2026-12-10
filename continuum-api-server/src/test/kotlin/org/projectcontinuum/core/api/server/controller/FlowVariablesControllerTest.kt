package org.projectcontinuum.core.api.server.controller

import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.hasSize
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.api.server.exception.ApiExceptionHandler
import org.projectcontinuum.core.api.server.service.FlowVariablesService
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.TestConstructor
import org.springframework.test.context.TestConstructor.AutowireMode
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/**
 * `POST /api/v1/workflow/flow-variables` through the real [FlowVariablesService] and [ApiExceptionHandler]. Unlike
 * the start/partial endpoints this never touches Temporal, the database or the node registry, so nothing needs
 * mocking: the whole answer comes from the request body alone.
 */
@WebMvcTest(FlowVariablesController::class)
@Import(FlowVariablesService::class, ApiExceptionHandler::class)
@TestConstructor(autowireMode = AutowireMode.ALL)
class FlowVariablesControllerTest(
  private val mockMvc: MockMvc,
) {

  private fun node(id: String) = """
    {"id": "$id", "type": "default", "position": {"x": 0, "y": 0}, "width": 1, "height": 1, "selected": false,
     "data": {"title": "$id", "description": "", "nodeModel": "org.test.Step"}}
  """.trimIndent()

  private fun edge(source: String, sourceHandle: String = "out", target: String, targetHandle: String = "in") = """
    {"id": "$source-$target", "source": "$source", "sourceHandle": "$sourceHandle", "target": "$target", "targetHandle": "$targetHandle"}
  """.trimIndent()

  private fun loopNode(id: String) = """
    {"id": "$id", "type": "Loop", "position": {"x": 0, "y": 0}, "width": 520, "height": 320, "selected": false,
     "data": {"title": "Loop", "description": "", "nodeModel": "org.projectcontinuum.core.builtin.Loop", "collapsed": false,
              "properties": {"condition": "vars[\"iteration\"] < 5", "maxIterations": 50, "onLimit": "fail",
                             "onNonBooleanResult": "fail", "check": "after"}}}
  """.trimIndent()

  private fun memberNode(id: String, parent: String) = """
    {"id": "$id", "type": "BaseNode", "parentId": "$parent", "extent": "parent", "position": {"x": 40, "y": 60},
     "width": 1, "height": 1, "selected": false,
     "data": {"title": "t", "description": "", "nodeModel": "org.test.Step"}}
  """.trimIndent()

  /** Own flow-variable output of a node, in the shape the request's `nodeToOutputsMap` carries per node. */
  private fun ownVariables(vararg entries: Pair<String, String>) = """{"${'$'}variable": {"status": "SUCCESS", "contentType": "application/json", "tableSpec": [], "data": {${entries.joinToString(",") { (name, literal) -> "\"$name\": $literal" }}}}}"""

  private fun post(workflowJson: String, target: String, cachedJson: String = "{}") = mockMvc.perform(
    post("/api/v1/workflow/flow-variables").contentType(MediaType.APPLICATION_JSON)
      .content("""{"workflow": $workflowJson, "targetNodeId": "$target", "nodeToOutputsMap": $cachedJson}"""),
  )

  @Test
  fun `a variable an ancestor set is inherited, with its origin node and no own override`() {
    // Given: A -> B, A already ran and set "total"; B has never run.
    val workflow = """{"version": 1, "name": "/systest/wf.cwf", "nodes": [${node(id = "A")}, ${node(id = "B")}], "edges": [${edge(source = "A", target = "B")}]}"""
    val cached = """{"A": ${ownVariables("total" to "5")}}"""

    // When asking what B (the CEL-picker use case: B has not run) can read,
    post(workflowJson = workflow, target = "B", cachedJson = cached)
      // Then "total" comes back attributed to A, upstream, inherited (B never set anything of its own).
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.variables", hasSize<Any>(1)))
      .andExpect(jsonPath("$.variables[0].name").value("total"))
      .andExpect(jsonPath("$.variables[0].value").value(5))
      .andExpect(jsonPath("$.variables[0].sourceNodeId").value("A"))
      .andExpect(jsonPath("$.variables[0].scope").value("upstream"))
      .andExpect(jsonPath("$.variables[0].origin").value("inherited"))
      .andExpect(jsonPath("$.conflicts", hasSize<Any>(0)))
      .andExpect(jsonPath("$.onlyBuiltIn").value(false))
  }

  @Test
  fun `a node that overrides an inherited value reports both, for the Node Outputs tab`() {
    // Given: A -> B, A set "total" to 5, and B (already run) set its own "total" to 9.
    val workflow = """{"version": 1, "name": "/systest/wf.cwf", "nodes": [${node(id = "A")}, ${node(id = "B")}], "edges": [${edge(source = "A", target = "B")}]}"""
    val cached = """{"A": ${ownVariables("total" to "5")}, "B": ${ownVariables("total" to "9")}}"""

    // When asking what B has (the Node Outputs tab use case: B has already run),
    post(workflowJson = workflow, target = "B", cachedJson = cached)
      // Then the displayed value is B's own 9, labelled overridden, with the replaced value kept for a tooltip.
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.variables", hasSize<Any>(1)))
      .andExpect(jsonPath("$.variables[0].value").value(9))
      .andExpect(jsonPath("$.variables[0].sourceNodeId").value("B"))
      .andExpect(jsonPath("$.variables[0].scope").value("own"))
      .andExpect(jsonPath("$.variables[0].origin").value("overridden"))
      .andExpect(jsonPath("$.variables[0].inheritedValue").value(5))
  }

  @Test
  fun `a diamond conflict is reported separately from the silently-kept value`() {
    // Given: A feeds both B and C; D reads B on its first port and C on its second; both set "k" differently.
    val nodes = listOf(node(id = "A"), node(id = "B"), node(id = "C"), node(id = "D"))
    val edges = listOf(
      edge(source = "A", target = "B"),
      edge(source = "A", target = "C"),
      edge(source = "B", target = "D", targetHandle = "first"),
      edge(source = "C", target = "D", targetHandle = "second"),
    )
    val workflow = """{"version": 1, "name": "/systest/wf.cwf", "nodes": [${nodes.joinToString(",")}], "edges": [${edges.joinToString(",")}]}"""
    val cached = """{"B": ${ownVariables("k" to "1")}, "C": ${ownVariables("k" to "2")}}"""

    // When asking what D can read,
    post(workflowJson = workflow, target = "D", cachedJson = cached)
      // Then the value fanned in from the lower port (B) is kept, and the conflict with C is also reported.
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.variables[0].value").value(1))
      .andExpect(jsonPath("$.variables[0].sourceNodeId").value("B"))
      .andExpect(jsonPath("$.conflicts", hasSize<Any>(1)))
      .andExpect(jsonPath("$.conflicts[0].name").value("k"))
      .andExpect(jsonPath("$.conflicts[0].keptFromNodeId").value("B"))
      .andExpect(jsonPath("$.conflicts[0].ignoredFromNodeId").value("C"))
  }

  @Test
  fun `a loop member sees the built-in iteration counter and a top-level node never does`() {
    // Given: s -> X1 inside loop L.
    val workflow = """{"version": 1, "name": "/systest/wf.cwf",
      "nodes": [${node(id = "s")}, ${loopNode(id = "L")}, ${memberNode(id = "X1", parent = "L")}],
      "edges": [${edge(source = "s", target = "X1")}]}"""

    // When asking what X1 (inside the loop) can read,
    post(workflowJson = workflow, target = "X1")
      // Then "iteration" is offered, built in, with a representative placeholder since the loop never ran.
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.variables[0].name").value("iteration"))
      .andExpect(jsonPath("$.variables[0].scope").value("builtin"))
      .andExpect(jsonPath("$.variables[0].value").value(1))

    // When asking what s (outside any loop) can read,
    post(workflowJson = workflow, target = "s")
      // Then nothing is offered at all: no ancestors, no enclosing loop, so only the built-in-only hint fires.
      .andExpect(status().isOk)
      .andExpect(jsonPath("$.variables", hasSize<Any>(0)))
      .andExpect(jsonPath("$.onlyBuiltIn").value(true))
  }

  @Test
  fun `an unknown target is 400 with the same wording the partial-run endpoint uses`() {
    val workflow = """{"version": 1, "name": "/systest/wf.cwf", "nodes": [${node(id = "A")}], "edges": []}"""

    post(workflowJson = workflow, target = "ghost")
      .andExpect(status().isBadRequest)
      .andExpect(jsonPath("$.detail").value(containsString("Target 'ghost' is not a node of the workflow")))
  }
}
