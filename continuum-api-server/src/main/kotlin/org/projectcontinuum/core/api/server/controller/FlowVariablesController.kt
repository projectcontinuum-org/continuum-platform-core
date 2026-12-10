package org.projectcontinuum.core.api.server.controller

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.security.SecurityRequirement
import io.swagger.v3.oas.annotations.tags.Tag
import org.projectcontinuum.core.api.server.config.ApiTags
import org.projectcontinuum.core.api.server.config.OpenApiConfig
import org.projectcontinuum.core.api.server.model.FlowVariablesRequest
import org.projectcontinuum.core.api.server.model.FlowVariablesResponse
import org.projectcontinuum.core.api.server.service.FlowVariablesService
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

/**
 * `POST /api/v1/workflow/flow-variables`: tells the workbench which flow variables a node has, and where each comes
 * from. Serves two different views so neither keeps its own copy of the merge rule: the CEL condition/property
 * picker (what a node could read before it has run) and the Node Outputs dialog's Flow Variables tab (what a node
 * has after it has run: its own values plus what it inherited, told apart). Kept apart from [WorkflowController] and
 * [PartialWorkflowController] (same base path) so none of the three grows with the others' documentation.
 */
@RestController
@RequestMapping("/api/v1/workflow", produces = ["application/json"])
@Tag(name = ApiTags.WORKFLOWS)
@SecurityRequirement(name = OpenApiConfig.USER_ID_SECURITY_SCHEME)
class FlowVariablesController(
  private val flowVariablesService: FlowVariablesService,
) {

  @PostMapping("/flow-variables", consumes = ["application/json"])
  @Operation(
    operationId = "getFlowVariables",
    summary = "Get the flow variables a node has, and where each comes from",
    description = """
Computes the flow variables `targetNodeId` has, using the same fan-in and loop-carry rule a real run applies
(`FlowVariableMerger`/`LoopCarriedVariables`): a node's own variables plus everything its ancestors set,
nearest-declared-input-port wins on a name clash, and a loop's entry members see what the loop's members carried out
of an earlier iteration instead of what is fanned in from outside.

Two different workbench views call this, which is why the response tells `origin` and `scope` apart for every
variable:
- the CEL condition/property picker asks before a node has run, so it only cares what the node could read as input
  (every variable comes back `origin: inherited`, since the target itself has not set anything yet); it is meant to
  offer autocompletion and explain where a name comes from while the user is still writing an expression.
- the Node Outputs dialog's Flow Variables tab asks after a node has run: the same inherited set, folded with
  whatever the node's own cached output (`nodeToOutputsMap[targetNodeId]`) shows it set itself, labelling each
  variable `set` (only the node set it), `inherited` (only inherited) or `overridden` (the node replaced what it
  would otherwise have inherited; `inheritedValue` keeps the replaced value for a tooltip like the tab used to render
  on its own).

Nothing is fetched from storage and no run is required: `nodeToOutputsMap` carries whichever node outputs the editor
already has cached (the same shape as `POST /api/v1/workflow/partial`'s request, or a finished run's
`nodeToOutputMap`), and a node missing from it simply contributes no variables of its own; `someAncestorNotRun` says
whether that happened anywhere upstream of the target, so a picker can warn its list may be incomplete, and
`onlyBuiltIn` says whether nothing but the built-in `iteration` counter is known at all. `conflicts` lists every name
that reached the target through two parents with different values, so a UI can explain a choice the same way the Node
Outputs tab used to (an info note next to the value that was kept).

The workflow itself is **not** validated against the live node registry (only its graph shape is used), so this also
works while the workflow is still invalid or mid-edit; a cyclic graph (never produced by a saved workflow, but
possible mid-edit) answers as if the nodes on the cycle had produced nothing, rather than failing.

`targetNodeId` may be a loop node itself, answering from the loop's own condition's point of view (its
end-of-iteration variables) rather than a regular node's inherited ones, since a loop box has no input ports in the
workflow model. A loop's carried variables prefer ground truth: when `nodeToOutputsMap` already holds the loop node's
own output (a finished run stores the loop's real carried set there, for display), that is used as is; only when it
is missing is the carried set approximated from the single cached snapshot, as if it were the result of exactly one
iteration starting with nothing carried (accurate for zero or one iterations, a reasonable preview beyond that, but
not a replay of a many-iteration run). The built-in `iteration` counter is always offered (its real, already-run
value when the target's own cached output has one, otherwise a representative `1`) whenever the target is a loop node
or sits inside one, and never otherwise.

Read-only and idempotent: nothing is stored, started or changed.""",
  )
  @OpenApiRequestBody(
    description = "The workflow, the target node and whichever node outputs are already cached.",
    required = true,
    content = [Content(mediaType = "application/json", schema = Schema(implementation = FlowVariablesRequest::class), examples = [ExampleObject(name = "upstreamVariable", summary = "What Text Normalizer can read after Create Table set one variable", value = ApiExamples.FLOW_VARIABLES_REQUEST)])],
  )
  @ApiResponse(
    responseCode = "200",
    description = "The variables readable at the target node.",
    content = [Content(mediaType = "application/json", schema = Schema(implementation = FlowVariablesResponse::class), examples = [ExampleObject(value = ApiExamples.FLOW_VARIABLES_RESPONSE)])],
  )
  @ApiResponse(
    responseCode = "400",
    description = "`targetNodeId` is not a node of the workflow (same wording as `POST /api/v1/workflow/partial`'s unknown-target error), the body is malformed, or it contains a NUL character.",
    content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.WORKFLOW_VALIDATION_PROBLEM_SCHEMA), examples = [ExampleObject(name = "unknownTarget", summary = "The target is not a node of the workflow", value = ApiExamples.FLOW_VARIABLES_UNKNOWN_TARGET_PROBLEM), ExampleObject(name = "nulCharacter", summary = "A string or key in the body contains NUL", value = ApiExamples.NUL_IN_BODY_PROBLEM), ExampleObject(name = "undecodableBody", summary = "The body is not valid text in its declared charset", value = ApiExamples.UNDECODABLE_BODY_PROBLEM)])],
  )
  fun getFlowVariables(
    @Parameter(hidden = true)
    // The caller is accepted but unused today (no stored data is read or written); kept on the signature so every
    // workflow endpoint has it, matching the convention the validate endpoint already follows.
    @Suppress("UNUSED_PARAMETER")
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @RequestBody
    request: FlowVariablesRequest,
  ): FlowVariablesResponse = flowVariablesService.availableVariables(request = request)
}
