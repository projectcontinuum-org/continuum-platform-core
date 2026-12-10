package org.projectcontinuum.core.api.server.controller

/**
 * Request and response examples shared by the controllers' OpenAPI annotations. The workflow uses two real nodes of
 * `continuum-feature-base` (Create Table → Text Normalizer) connected by one edge, so it validates against a platform
 * with that worker registered.
 */
// LargeClass: shared OpenAPI example constants for every controller; a single object keeps the examples consistent.
@Suppress("LargeClass")
object ApiExamples {

  const val WORKFLOW_ID = "6b1f0e4e-8f4a-4d8c-9d61-3c2b7f1a9e10"
  const val SCHEDULE_ID = "1d0f3c52-7a3b-4c8e-9d4f-2b6a8e1f0c3d"
  const val CREATE_TABLE_NODE = "org.projectcontinuum.feature.base.analytics.node.CreateTableNodeModel"
  const val TEXT_NORMALIZER_NODE = "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel"

  const val TWO_NODE_WORKFLOW = """{
  "version": 1,
  "name": "examples/text-cleanup.cwf",
  "active": false,
  "nodes": [
    {
      "id": "create",
      "type": "BaseNode",
      "position": { "x": 0, "y": 0 },
      "width": 250,
      "height": 120,
      "selected": false,
      "data": {
        "id": "org.projectcontinuum.feature.base.analytics.node.CreateTableNodeModel",
        "title": "Create Table",
        "description": "Creates a structured table from FreeMarker template configuration",
        "nodeModel": "org.projectcontinuum.feature.base.analytics.node.CreateTableNodeModel",
        "outputs": { "data": { "name": "output table", "contentType": "text/plain" } },
        "properties": { "jsonArrayString": "[{\"name\": \"  Alice \"}, {\"name\": \"BOB!\"}]" }
      }
    },
    {
      "id": "normalize",
      "type": "BaseNode",
      "position": { "x": 330, "y": 0 },
      "width": 250,
      "height": 120,
      "selected": false,
      "data": {
        "id": "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel",
        "title": "Text Normalizer",
        "description": "Normalizes text by trimming, lowercasing, and removing non-alphanumeric characters",
        "nodeModel": "org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel",
        "inputs": { "data": { "name": "input table", "contentType": "text/plain" } },
        "outputs": { "data": { "name": "output table", "contentType": "text/plain" } },
        "properties": { "inputCol": "name", "outputCol": "clean_name" }
      }
    }
  ],
  "edges": [
    {
      "id": "reactflow__edge-createdata-normalizedata",
      "type": "BaseEdge",
      "source": "create",
      "sourceHandle": "data",
      "target": "normalize",
      "targetHandle": "data"
    }
  ]
}"""

  const val CREATE_SCHEDULE_REQUEST = """{
  "name": "nightly",
  "cronExpression": "0 2 * * *",
  "timeZone": "Europe/Berlin",
  "continuumWorkflowModel": $TWO_NODE_WORKFLOW
}"""

  const val START_RESPONSE = """{ "workflowId": "$WORKFLOW_ID", "warnings": [] }"""

  const val INVALID_WORKFLOW_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid workflow",
  "status": 400,
  "detail": "Invalid workflow: 1 error(s). Node 'normalize' (org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel): property 'outputCol' is required.",
  "instance": "/api/v1/workflow",
  "errors": [
    {
      "message": "Node 'normalize' (org.projectcontinuum.feature.base.analytics.node.TextNormalizerNodeModel): property 'outputCol' is required.",
      "node": "normalize",
      "property": "outputCol"
    }
  ],
  "warnings": []
}"""

  /** A start or schedule rejected because a node key is not a valid node id (letters, digits, `_`, 1 to 64). */
  const val INVALID_NODE_ID_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid workflow",
  "status": 400,
  "detail": "Invalid workflow: 1 error(s). Node key '../escape' is not a valid node id: a node id must be 1 to 64 letters (A-Z, a-z), digits or underscores (pattern ^[A-Za-z0-9_]{1,64}${'$'}). Rename the node and update the edges that use it.",
  "instance": "/api/v1/workflow",
  "errors": [
    {
      "message": "Node key '../escape' is not a valid node id: a node id must be 1 to 64 letters (A-Z, a-z), digits or underscores (pattern ^[A-Za-z0-9_]{1,64}${'$'}). Rename the node and update the edges that use it.",
      "node": "../escape"
    }
  ],
  "warnings": []
}"""

  /** A start rejected because the workflow's format `version` is outside the range this server accepts. */
  const val UNSUPPORTED_VERSION_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid workflow",
  "status": 400,
  "detail": "Invalid workflow: 1 error(s). The workflow format version 2 is not supported. This server accepts version 1: set \"version\" to a supported value in the workflow.",
  "instance": "/api/v1/workflow",
  "errors": [
    {
      "message": "The workflow format version 2 is not supported. This server accepts version 1: set \"version\" to a supported value in the workflow."
    }
  ],
  "warnings": []
}"""

  /**
   * The same rejection when creating a schedule: identical to [UNSUPPORTED_VERSION_PROBLEM] except that `instance`
   * is the schedule endpoint's path, which is what a client really receives there.
   */
  const val UNSUPPORTED_VERSION_SCHEDULE_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid workflow",
  "status": 400,
  "detail": "Invalid workflow: 1 error(s). The workflow format version 2 is not supported. This server accepts version 1: set \"version\" to a supported value in the workflow.",
  "instance": "/api/v1/workflow/schedule",
  "errors": [
    {
      "message": "The workflow format version 2 is not supported. This server accepts version 1: set \"version\" to a supported value in the workflow."
    }
  ],
  "warnings": []
}"""

  /**
   * A start rejected because the workflow's `version` is not a JSON integer (here the string "1"). It is a malformed
   * body, not an invalid workflow: title `Bad Request`, and the detail names `version` and the rule. The detail is a
   * fixed text that repeats nothing the client sent.
   */
  const val VERSION_NOT_INTEGER_PROBLEM = """{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "The workflow \"version\" must be a JSON integer (a whole number such as 1 that fits in 32 bits). A decimal number (even 1.0 or 1e0), a string, a boolean, null, an array or an object is refused.",
  "instance": "/api/v1/workflow",
  "errors": [
    {
      "message": "The workflow \"version\" must be a JSON integer (a whole number such as 1 that fits in 32 bits). A decimal number (even 1.0 or 1e0), a string, a boolean, null, an array or an object is refused."
    }
  ],
  "warnings": []
}"""

  /**
   * The same refusal when validating a workflow: the fixed detail is unchanged, while `instance` names the validate
   * endpoint so a client can use the example as a faithful response.
   */
  const val VERSION_NOT_INTEGER_VALIDATE_PROBLEM = """{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "The workflow \"version\" must be a JSON integer (a whole number such as 1 that fits in 32 bits). A decimal number (even 1.0 or 1e0), a string, a boolean, null, an array or an object is refused.",
  "instance": "/api/v1/workflow/validate",
  "errors": [
    {
      "message": "The workflow \"version\" must be a JSON integer (a whole number such as 1 that fits in 32 bits). A decimal number (even 1.0 or 1e0), a string, a boolean, null, an array or an object is refused."
    }
  ],
  "warnings": []
}"""

  /**
   * The same refusal when creating a schedule: identical to [VERSION_NOT_INTEGER_PROBLEM] except that `instance` is
   * the schedule endpoint's path, which is what a client really receives there.
   */
  const val VERSION_NOT_INTEGER_SCHEDULE_PROBLEM = """{
  "type": "about:blank",
  "title": "Bad Request",
  "status": 400,
  "detail": "The workflow \"version\" must be a JSON integer (a whole number such as 1 that fits in 32 bits). A decimal number (even 1.0 or 1e0), a string, a boolean, null, an array or an object is refused.",
  "instance": "/api/v1/workflow/schedule",
  "errors": [
    {
      "message": "The workflow \"version\" must be a JSON integer (a whole number such as 1 that fits in 32 bits). A decimal number (even 1.0 or 1e0), a string, a boolean, null, an array or an object is refused."
    }
  ],
  "warnings": []
}"""

  /** A body refused because a string or key holds a NUL character, which PostgreSQL cannot store. */
  const val NUL_IN_BODY_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid request body",
  "status": 400,
  "detail": "The request body contains a NUL character (\\u0000) at '/nodes/1/data/properties/text'. NUL cannot be stored; remove it from every string value and object key.",
  "instance": "/api/v1/workflow",
  "pointer": "/nodes/1/data/properties/text",
  "errors": [
    {
      "message": "The request body contains a NUL character (\\u0000) at '/nodes/1/data/properties/text'. NUL cannot be stored; remove it from every string value and object key."
    }
  ],
  "warnings": []
}"""

  /** A body refused because its declared charset cannot decode it, so the NUL check cannot read it. */
  const val UNDECODABLE_BODY_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid request body",
  "status": 400,
  "detail": "The request body is not valid text in its declared charset 'windows-1252'. Send the body in the charset named in Content-Type, preferably UTF-8.",
  "instance": "/api/v1/workflow",
  "errors": [
    {
      "message": "The request body is not valid text in its declared charset 'windows-1252'. Send the body in the charset named in Content-Type, preferably UTF-8."
    }
  ],
  "warnings": []
}"""

  /** The task-queues body is a list of node ids, so a NUL is named by its index in that list. */
  const val NUL_IN_TASK_QUEUES_BODY_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid request body",
  "status": 400,
  "detail": "The request body contains a NUL character (\\u0000) at '/1'. NUL cannot be stored; remove it from every string value and object key.",
  "instance": "/api/v1/node-explorer/nodes/task-queues",
  "pointer": "/1",
  "errors": [
    {
      "message": "The request body contains a NUL character (\\u0000) at '/1'. NUL cannot be stored; remove it from every string value and object key."
    }
  ],
  "warnings": []
}"""

  const val VALIDATION_RESPONSE_INVALID = """{
  "valid": false,
  "nodeCount": 2,
  "edgeCount": 1,
  "errors": [
    {
      "message": "Edge 'reactflow__edge-createdata-normalizedata' targets unknown input port 'table' of node 'normalize'.",
      "edge": "reactflow__edge-createdata-normalizedata"
    }
  ],
  "warnings": [ { "message": "Node 'normalize' has an input port 'data' with no incoming edge.", "node": "normalize" } ]
}"""

  const val WORKFLOW_NOT_FOUND_PROBLEM =
    """{"type":"about:blank","title":"Not Found","status":404,"detail":"Workflow not found","instance":"/api/v1/workflow/$WORKFLOW_ID/cancel"}"""

  const val SCHEDULE_NOT_FOUND_PROBLEM =
    """{"type":"about:blank","title":"Not Found","status":404,"detail":"Schedule not found","instance":"/api/v1/workflow/schedule/$SCHEDULE_ID"}"""

  /** Run only `normalize`, reusing the stored output of `create` from an earlier run of the caller. */
  const val PARTIAL_START_REQUEST = """{
  "workflow": $TWO_NODE_WORKFLOW,
  "targetNodeId": "normalize",
  "nodeToOutputsMap": {
    "create": {
      "data": {
        "status": "SUCCESS",
        "contentType": "application/parquet",
        "tableSpec": [{ "name": "name", "contentType": "string" }],
        "data": "{remote}$WORKFLOW_ID/create/20261203T142501123Z-6f1c2a3b-4d5e-4f60-8a7b-9c0d1e2f3a4b/output.data.parquet"
      }
    }
  }
}"""

  /** A partial start rejected by the shared partial rules: the target already has an output. */
  const val PARTIAL_RULE_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid workflow",
  "status": 400,
  "detail": "Invalid workflow: 1 error(s). Target 'normalize' cannot run: it already has an output",
  "instance": "/api/v1/workflow/partial",
  "errors": [
    { "message": "Target 'normalize' cannot run: it already has an output" }
  ],
  "warnings": []
}"""

  /** A partial start rejected because a cached location is not one of the caller's runs (or does not exist). */
  const val PARTIAL_LOCATION_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid workflow",
  "status": 400,
  "detail": "Invalid workflow: 1 error(s). Cached output 'data' of node 'create' does not point to an output of one of your runs.",
  "instance": "/api/v1/workflow/partial",
  "errors": [
    {
      "message": "Cached output 'data' of node 'create' does not point to an output of one of your runs.",
      "node": "create"
    }
  ],
  "warnings": []
}"""

  /** Ask what "normalize" can read, with "create"'s own cached flow variable already produced. */
  const val FLOW_VARIABLES_REQUEST = """{
  "workflow": $TWO_NODE_WORKFLOW,
  "targetNodeId": "normalize",
  "nodeToOutputsMap": {
    "create": {
      "${'$'}variable": {
        "status": "SUCCESS",
        "contentType": "application/json",
        "data": { "rowCount": 2 }
      }
    }
  }
}"""

  const val FLOW_VARIABLES_RESPONSE = """{
  "variables": [
    { "name": "rowCount", "value": 2, "type": "number", "sourceNodeId": "create", "scope": "upstream", "origin": "inherited" }
  ],
  "conflicts": [],
  "onlyBuiltIn": false,
  "someAncestorNotRun": false
}"""

  /** A flow-variables request naming a target that is not in the workflow. */
  const val FLOW_VARIABLES_UNKNOWN_TARGET_PROBLEM = """{
  "type": "about:blank",
  "title": "Invalid workflow",
  "status": 400,
  "detail": "Invalid workflow: 1 error(s). Target 'nope' is not a node of the workflow",
  "instance": "/api/v1/workflow/flow-variables",
  "errors": [
    { "message": "Target 'nope' is not a node of the workflow" }
  ],
  "warnings": []
}"""
}
