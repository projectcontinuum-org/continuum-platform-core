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
import org.projectcontinuum.core.api.server.model.CellDto
import org.projectcontinuum.core.api.server.model.NodeOutputPage
import org.projectcontinuum.core.api.server.model.Page
import org.projectcontinuum.core.api.server.repository.NodeOutputRepository
import org.projectcontinuum.core.api.server.service.NodeOutputService
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/data", produces = ["application/json"])
@Tag(name = ApiTags.NODE_OUTPUTS)
@SecurityRequirement(name = OpenApiConfig.USER_ID_SECURITY_SCHEME)
class NodeOutputController(
  val nodeOutputService: NodeOutputService,
) {

  companion object {
    /** Rule text of the node and output ids, which never contain `:`. */
    private const val ID_RULE = "Must match `^[A-Za-z0-9._-]{1,255}\$`, must not be `.` and must not contain `..`."

    /**
     * Rule text of the workflow id. It also allows `:`, because a run started by a schedule has a Temporal
     * workflow id that ends in an RFC 3339 time.
     */
    private const val WORKFLOW_ID_RULE = "Must match `^[A-Za-z0-9._:-]{1,255}\$`, must not be `.` and must not " +
      "contain `..`. The `:` is allowed because runs started by a schedule have ids that end in a time " +
      "(`<scheduleId>-2026-11-22T01:00:00Z`)."
  }

  /**
   * Serves one page of a node output. `workflowId` is the id of the run record; the output is located through the
   * reference the run record stores for that node and port. A partial run may reference an output produced by a
   * different run, which is followed only after checking that the caller owns both runs.
   */
  @GetMapping("{workflowId}/nodes/{nodeId}/outputs/{outputId}")
  @Operation(
    operationId = "getNodeOutputPage",
    summary = "Read one page of a node output table",
    description = """
Returns one page of rows of a table a node produced, for previews in the workbench. The ids come from the output's
location in the run (`{remote}<producerWorkflowId>/<nodeId>/<executionFolder>/output.<outputId>.parquet`, see
`data.nodeToOutputMap` of `GET /api/v1/workflow-runs/{workflowId}`). `workflowId` is the id of the run record being read.
For an `IPartialWorkflow` run, a reused output may name a different producer workflow id; the server follows that
reference only after confirming the caller owns the producing run. The execution folder is not part of the URL: the
server reads it from the stored location.

The caller must own the run. On first access the Parquet file is downloaded from object storage into the server's
cache; the page is then read from it. Read-only.""",
  )
  @ApiResponse(
    responseCode = "200",
    description = "One page of rows.",
    content = [
      Content(
        mediaType = "application/json",
        schema = Schema(implementation = NodeOutputPage::class),
        examples = [ExampleObject(value = """{"data":[[{"name":"clean_name","value":"YWxpY2U=","contentType":"text/plain"}],[{"name":"clean_name","value":"Ym9i","contentType":"text/plain"}]],"currentPage":0,"currentPageSize":10,"totalPages":1,"totalElements":2,"hasNext":false,"hasPrevious":false}""")],
      ),
    ],
  )
  @ApiResponse(
    responseCode = "400",
    description = "An id is not allowed, `page` is negative or `pageSize` is outside 1..1000.",
    content = [
      Content(
        mediaType = OpenApiConfig.PROBLEM_JSON,
        schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA),
        examples = [ExampleObject(value = """{"type":"about:blank","title":"Bad Request","status":400,"detail":"Invalid pageSize: must be between 1 and 1000","instance":"/api/v1/data/${ApiExamples.WORKFLOW_ID}/nodes/normalize/outputs/data"}""")],
      ),
    ],
  )
  @ApiResponse(
    responseCode = "404",
    description = "The requested run is unknown or not owned by the caller, or has no stored output for this node and port. " +
      "For a partial run, a missing or unowned producing run is indistinguishable from a missing output.",
    content = [
      Content(
        mediaType = OpenApiConfig.PROBLEM_JSON,
        schema = Schema(ref = OpenApiConfig.PROBLEM_DETAIL_SCHEMA),
        examples = [ExampleObject(value = """{"type":"about:blank","title":"Not Found","status":404,"detail":"Workflow run not found","instance":"/api/v1/data/${ApiExamples.WORKFLOW_ID}/nodes/normalize/outputs/data"}""")],
      ),
    ],
  )
  @Suppress("LongParameterList")
  fun getData(
    @Parameter(hidden = true)
    @RequestHeader("x-continuum-user-id", required = false, defaultValue = "anonymous") ownedBy: String,
    @Parameter(
      description = "Workflow id of the run (returned by `POST /api/v1/workflow`, also `workflowId` of " +
        "`GET /api/v1/workflow-runs/{workflowId}`). A partial run may reference an output whose first location segment " +
        "is a different, same-owner producing run. $WORKFLOW_ID_RULE",
      example = ApiExamples.WORKFLOW_ID,
    )
    @PathVariable
    workflowId: String,
    @Parameter(description = "Id of the node in the workflow. $ID_RULE", example = "normalize")
    @PathVariable
    nodeId: String,
    @Parameter(description = "Output port id of the node. $ID_RULE", example = "data")
    @PathVariable
    outputId: String,
    @Parameter(description = "Zero-based page number.", example = "0", schema = Schema(type = "integer", format = "int32", minimum = "0", defaultValue = "0"))
    @RequestParam(defaultValue = "0")
    page: Int,
    @Parameter(
      description = "Rows per page.",
      example = "10",
      schema = Schema(type = "integer", format = "int32", minimum = "1", maximum = "${NodeOutputRepository.MAX_PAGE_SIZE}", defaultValue = "10"),
    )
    @RequestParam(defaultValue = "10")
    pageSize: Int,
  ): Page<List<CellDto>> = nodeOutputService.getOutput(
    ownedBy = ownedBy,
    workflowId = workflowId,
    nodeId = nodeId,
    outputId = outputId,
    page = page,
    pageSize = pageSize,
  )
}
