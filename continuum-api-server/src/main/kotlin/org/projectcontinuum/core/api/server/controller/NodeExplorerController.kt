package org.projectcontinuum.core.api.server.controller

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.media.ArraySchema
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.ExampleObject
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.projectcontinuum.core.api.server.config.ApiTags
import org.projectcontinuum.core.api.server.config.OpenApiConfig
import org.projectcontinuum.core.api.server.exception.ResourceNotFoundException
import org.projectcontinuum.core.api.server.model.NodeAvailabilityRequest
import org.projectcontinuum.core.api.server.model.NodeAvailabilityResponse
import org.projectcontinuum.core.api.server.model.NodeExplorerTreeItem
import org.projectcontinuum.core.api.server.service.NodeAvailabilityService
import org.projectcontinuum.core.api.server.service.NodeExplorerService
import org.projectcontinuum.core.commons.model.ContinuumWorkflowModel
import org.springframework.http.MediaType
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import io.swagger.v3.oas.annotations.parameters.RequestBody as OpenApiRequestBody

/** The node registry. Not user-scoped: every caller sees the same nodes, so no operation carries a security requirement. */
@RestController
@RequestMapping("/api/v1/node-explorer", produces = ["application/json"])
@Tag(name = ApiTags.NODE_EXPLORER)
class NodeExplorerController(
    private val nodeExplorerService: NodeExplorerService,
    private val nodeAvailabilityService: NodeAvailabilityService
) {

    companion object {
        private const val NOT_USER_SCOPED = "Not user-scoped: every caller sees the same registry."
        private const val DOCUMENTATION_NOT_FOUND =
            """{"type":"about:blank","title":"Not Found","status":404,"detail":"No documentation for this node","instance":"/api/v1/node-explorer/nodes/org.example.UnknownNodeModel/documentation"}"""
        private const val DOCUMENTATION_EXAMPLE = "# Text Normalizer\n\nTrims, lowercases and removes non-alphanumeric characters from `inputCol` into `outputCol`."
        private const val NODE_DEFINITION_EXAMPLE = """{
  "title": "Text Normalizer",
  "description": "Normalizes text by trimming, lowercasing, and removing non-alphanumeric characters",
  "nodeModel": "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel",
  "properties": {"inputCol": "name", "outputCol": "clean_name"},
  "propertiesSchema": {
    "type": "object",
    "properties": {
      "inputCol": {"type": "string", "default": "text"},
      "outputCol": {"type": "string", "default": "normalized"}
    }
  },
  "propertiesUISchema": {"type": "VerticalLayout", "elements": []},
  "inputs": {"input": {"name": "input table", "contentType": "application/parquet"}},
  "outputs": {"output": {"name": "output table", "contentType": "application/parquet"}}
}"""
        private const val NODE_AVAILABILITY_EXAMPLE = """{
  "nodes": [
    {"nodeId": "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel", "status": "LIVE"},
    {"nodeId": "org.example.StoppedWorkerNodeModel", "status": "EXPIRED"},
    {"nodeId": "org.example.UnknownNodeModel", "status": "UNKNOWN"}
  ]
}"""
        private const val NODE_DEFINITION_NOT_FOUND =
            """{"type":"about:blank","title":"Not Found","status":404,"detail":"No definition registered for this node","instance":"/api/v1/node-explorer/nodes/org.example.UnknownNodeModel"}"""

        /**
         * The availability endpoint has two kinds of 400 body. The limit, blank-id and over-long-id checks throw
         * `InvalidRequestException`, which is a plain problem without `errors` or `warnings`. A body that cannot be
         * read or that holds a NUL character is refused earlier, and that refusal always carries `errors` (one entry)
         * and an empty `warnings`. Every such body is also a valid `ProblemDetail`, which is why that is the
         * response schema and the extra fields are described here instead of declared.
         */
        private const val NODE_AVAILABILITY_BAD_REQUEST_DESCRIPTION =
            "The request is refused, with one of two body shapes. " +
                "A plain problem (`ProblemDetail`: title `Bad Request`, no `errors` or `warnings`; `detail` names the problem " +
                "and the index of the offending id) answers a list of more than 500 ids (counted before duplicates are " +
                "removed), a blank id, or an id longer than 500 characters. " +
                "A refused-body problem (the `WorkflowValidationProblem` shape: the same fields plus `errors` with one entry " +
                "holding the text of `detail`, and an empty `warnings`; it is the same on every api-server endpoint that takes " +
                "a body) answers a body that is not a JSON object with a `nodeIds` array of strings (title `Bad Request`, " +
                "detail `Failed to read request`), a node id that contains a NUL character (title `Invalid request body`, " +
                "`pointer` names the id, for example `/nodeIds/0`), and a body that cannot be decoded with the charset its " +
                "`Content-Type` declares or whose `Content-Type` names an unknown charset (title `Invalid request body`, " +
                "no `pointer`). Both shapes are valid `ProblemDetail` bodies, the schema documented here."
        private const val NODE_AVAILABILITY_BLANK_ID_PROBLEM =
            """{"type":"about:blank","title":"Bad Request","status":400,"detail":"Node id at index 1 must not be blank","instance":"/api/v1/node-explorer/nodes/availability"}"""
    }

    @GetMapping("/children")
    @Operation(
        operationId = "listNodeExplorerChildren",
        summary = "List one level of the node palette",
        description = """
Returns the categories and nodes directly under a category of the node palette: categories first (`type: CATEGORY`,
`id` = category path to pass as `parentId`), then nodes (`type: NODE`, `id` = node id, `nodeInfo` = the registered
definition). The workbench's node explorer loads the palette lazily with this. An unknown category is an empty list.
Only nodes that are currently alive are returned: a worker re-announces its nodes every interval, and a node whose
worker has not announced it within its time to live (3 minutes by default, set by the worker) is left out until the
worker registers it again. A category is returned only while at least one such node is somewhere below it, so a
category whose nodes have all expired is absent, and `parentId` of such a category gives an empty list. A node that is
left out is not deleted; it is still resolved by node id (see `resolveNodeTaskQueues` and `getNodeDocumentation`).
$NOT_USER_SCOPED Read-only."""
    )
    @ApiResponse(
        responseCode = "200",
        description = "Categories, then nodes.",
        content = [Content(mediaType = "application/json", array = ArraySchema(schema = Schema(implementation = NodeExplorerTreeItem::class)))]
    )
    fun getChildren(
        @Parameter(description = "Category path (`/`-separated, as returned in `id`); empty for the root.", example = "Table & Data Structures")
        @RequestParam(required = false, defaultValue = "")
        parentId: String
    ): List<NodeExplorerTreeItem> {
        return nodeExplorerService.getChildren(parentId)
    }

    @GetMapping("/search")
    @Operation(
        operationId = "searchNodes",
        summary = "Search registered nodes",
        description = """
Finds registered nodes whose name, description, documentation or node id contains `query` (case-insensitive), and
returns them inside their category path (each category has `children`). A blank query returns an empty list.
Like `listNodeExplorerChildren`, it returns only nodes that are currently alive (announced by their worker within its
time to live), and only the categories on their paths; a node whose worker has stopped is not found even when its name
matches, and is found again once the worker registers it again.
$NOT_USER_SCOPED Read-only."""
    )
    @ApiResponse(
        responseCode = "200",
        description = "Matches grouped under their categories.",
        content = [Content(mediaType = "application/json", array = ArraySchema(schema = Schema(implementation = NodeExplorerTreeItem::class)))]
    )
    fun search(
        @Parameter(
            description = "Text to look for. `%` and `_` match any characters (SQL LIKE wildcards).",
            example = "normalize",
            required = true
        )
        @RequestParam query: String
    ): List<NodeExplorerTreeItem> {
        return nodeExplorerService.search(query)
    }

    /**
     * Reads the exact registered definition instead of filtering the live palette, so a temporary worker outage does
     * not make an already-retained node definition unavailable to workflow editing.
     *
     * @param nodeId exact registered model id to retrieve.
     * @return the complete registered node definition.
     * @throws ResourceNotFoundException when no definition is registered for [nodeId].
     */
    @GetMapping("/nodes/{nodeId}")
    @Operation(
        operationId = "getNodeDefinition",
        summary = "Get a registered node definition",
        description = """
Returns the complete definition registered for the exact node id, including its property defaults, JSON Schema,
JSONForms UI schema, input and output ports, and display metadata. This lookup is not affected by palette expiry:
registrations remain available by exact id while their rows are retained, even when a worker is restarting and the
palette no longer lists its nodes. It is not user-scoped and has no side effects. A short registry cache may delay a
changed definition of an already-registered node from appearing; a node registered for the first time is found at once."""
    )
    @ApiResponse(
        responseCode = "200",
        description = "The registered node definition.",
        content = [Content(
            mediaType = "application/json",
            schema = Schema(implementation = ContinuumWorkflowModel.NodeData::class),
            examples = [ExampleObject(value = NODE_DEFINITION_EXAMPLE)]
        )]
    )
    @ApiResponse(
        responseCode = "404",
        description = "No node definition is registered for this exact id.",
        content = [Content(
            mediaType = OpenApiConfig.PROBLEM_JSON,
            schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA),
            examples = [ExampleObject(value = NODE_DEFINITION_NOT_FOUND)]
        )]
    )
    fun getNodeDefinition(
        @Parameter(
            description = "Exact registered node model id.",
            example = ApiExamples.TEXT_NORMALIZER_NODE
        )
        @PathVariable nodeId: String
    ): ContinuumWorkflowModel.NodeData {
        return nodeExplorerService.getNodeMetadata(nodeId = nodeId)
            ?: throw ResourceNotFoundException(message = "No definition registered for this node")
    }

    @GetMapping("/nodes/{nodeId}/documentation", produces = [MediaType.TEXT_MARKDOWN_VALUE])
    @Operation(
        operationId = "getNodeDocumentation",
        summary = "Get a node's documentation",
        description = """
Returns the Markdown documentation the node's worker registered. Also answers for a registered node that the palette
and search do not list at the moment (its worker has stopped or is restarting): expiry only hides a node from the
listings. Cached for a short time (30 s by default), so a re-registered node's documentation can lag that long.
$NOT_USER_SCOPED Read-only."""
    )
    @ApiResponse(
        responseCode = "200",
        description = "The documentation.",
        content = [Content(mediaType = MediaType.TEXT_MARKDOWN_VALUE, schema = Schema(type = "string"), examples = [ExampleObject(value = DOCUMENTATION_EXAMPLE)])]
    )
    @ApiResponse(
        responseCode = "404",
        description = "The node is not registered, or has no documentation.",
        content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA), examples = [ExampleObject(value = DOCUMENTATION_NOT_FOUND)])]
    )
    fun getDocumentation(
        @Parameter(description = "Node id (fully qualified class name of the node model).", example = ApiExamples.TEXT_NORMALIZER_NODE)
        @PathVariable nodeId: String
    ): String {
        return nodeExplorerService.getDocumentation(nodeId)
            ?: throw ResourceNotFoundException("No documentation for this node")
    }

    /**
     * Reports, for many node ids at once, whether each registration is live, expired or unknown, so an editor can warn
     * about workflow nodes whose worker has stopped without one request per node.
     *
     * @param request the node ids to check; at most 500, duplicates answered once.
     * @return one status per distinct id, in first-requested order.
     */
    @PostMapping("/nodes/availability", consumes = ["application/json"])
    @Operation(
        operationId = "getNodeAvailability",
        summary = "Check whether registered nodes are live",
        description = """
Returns the availability of each requested node id in one call: `LIVE` when a registration exists and has not expired
(the same rule that decides whether the node palette lists a node, judged by the database clock), `EXPIRED` when a
registration exists but has expired or never reported an expiry (its worker has stopped or is restarting; the node is
still resolved by id), and `UNKNOWN` when no registration exists for the id. Duplicate ids are answered once, in the
order they first appear. At most 500 ids per request, each non-blank and at most 500 characters. $NOT_USER_SCOPED
Read-only and idempotent; not cached, so a re-registered node is `LIVE` on the next call."""
    )
    @OpenApiRequestBody(
        description = "Node ids to check.",
        required = true,
        content = [Content(mediaType = "application/json", schema = Schema(implementation = NodeAvailabilityRequest::class))]
    )
    @ApiResponse(
        responseCode = "200",
        description = "One status per distinct requested id.",
        content = [Content(
            mediaType = "application/json",
            schema = Schema(implementation = NodeAvailabilityResponse::class),
            examples = [ExampleObject(value = NODE_AVAILABILITY_EXAMPLE)]
        )]
    )
    @ApiResponse(
        responseCode = "400",
        description = NODE_AVAILABILITY_BAD_REQUEST_DESCRIPTION,
        content = [Content(
            mediaType = OpenApiConfig.PROBLEM_JSON,
            schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA),
            examples = [ExampleObject(
                name = "blankNodeId",
                summary = "A node id in the list is blank",
                value = NODE_AVAILABILITY_BLANK_ID_PROBLEM
            )]
        )]
    )
    fun getNodeAvailability(
        @RequestBody request: NodeAvailabilityRequest
    ): NodeAvailabilityResponse {
        return nodeAvailabilityService.getAvailability(nodeIds = request.nodeIds)
    }

    @PostMapping("/nodes/task-queues", consumes = ["application/json"])
    @Operation(
        operationId = "resolveNodeTaskQueues",
        summary = "Resolve node ids to the task queues of their workers",
        description = """
Maps each node id to the Temporal task queue of the feature worker that registered it. The orchestration service calls
this before dispatching a run's nodes; a node id that is not registered is absent from the result (the orchestrator
retries until its worker registers). Also answers for a registered node that the palette and search do not list at the
moment (its worker has stopped or is restarting): expiry only hides a node from the listings, it never removes the
registration. $NOT_USER_SCOPED Read-only and idempotent."""
    )
    @OpenApiRequestBody(
        description = "Node ids to resolve.",
        required = true,
        content = [
            Content(
                mediaType = "application/json",
                array = ArraySchema(schema = Schema(type = "string")),
                examples = [ExampleObject(value = """["${ApiExamples.CREATE_TABLE_NODE}", "${ApiExamples.TEXT_NORMALIZER_NODE}"]""")]
            )
        ]
    )
    @ApiResponse(
        responseCode = "200",
        description = "Node id → task queue, for the registered ids only.",
        content = [
            Content(
                mediaType = "application/json",
                schema = Schema(type = "object", additionalPropertiesSchema = String::class),
                examples = [ExampleObject(value = """{"${ApiExamples.CREATE_TABLE_NODE}": "continuum-feature-base", "${ApiExamples.TEXT_NORMALIZER_NODE}": "continuum-feature-base"}""")]
            )
        ]
    )
    @ApiResponse(
        responseCode = "400",
        description = "The body is not a JSON array of strings (title `Bad Request`, detail `Failed to read request`), contains a NUL character in a node id (title `Invalid request body`, `pointer` names the index, for example `/1`), or cannot be decoded with the charset its `Content-Type` declares, or its `Content-Type` names an unknown charset (title `Invalid request body`, no `pointer`). The refused-body problem has the same shape on every api-server endpoint: `errors` holds one entry with the text of `detail`, and `warnings` is empty.",
        content = [Content(mediaType = OpenApiConfig.PROBLEM_JSON, schema = Schema(ref = OpenApiConfig.WORKFLOW_VALIDATION_PROBLEM_SCHEMA), examples = [ExampleObject(name = "nulCharacter", summary = "A node id in the list contains NUL", value = ApiExamples.NUL_IN_TASK_QUEUES_BODY_PROBLEM)])]
    )
    fun getTaskQueues(
        @RequestBody nodeIds: List<String>
    ): Map<String, String> {
        return nodeExplorerService.getTaskQueues(nodeIds)
    }
}
