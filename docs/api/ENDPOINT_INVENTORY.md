# Continuum platform HTTP endpoint inventory

Source of truth for the OpenAPI annotations of every platform HTTP service. Each section was written from the
controller, service, validators, exception handlers and models it touches, plus the callers found in the sibling repos
(continuum-workbench, continuum-feature-knime scheduler, continuum-orchestration-service, worker starter,
continuum-system-tests). Behavior that could not be determined from the code is marked **TODO**.

Conventions for the spec itself are in [CONVENTIONS.md](CONVENTIONS.md).

## Cross-cutting facts

- **Identity.** Continuum has no built-in authentication. `x-continuum-user-id` (owner) and `x-continuum-user-groups`
  (comma-separated groups, admin endpoints only) are set by the user-supplied reverse proxy from the authenticated
  identity; the proxy must strip client-sent values. When `x-continuum-user-id` is missing the caller is `anonymous`
  (local docker-compose). The workbench and both embedded UIs never send it themselves; server-side callers (KNIME
  scheduler, worker starter) and the system tests do.
- **How clients reach the services.** The workbench uses the prefixes `/api-server` and `/credentials-manager`
  (Traefik `stripPrefix` in Kubernetes, nginx in docker setups; `ApiConfig.ts`). Embedded UIs derive their base from
  whatever precedes `/ui`.
- **Error bodies before this change.**
  - api-server: `ProblemDetail` (`application/problem+json`) for `InvalidRequestException` (400),
    `WorkflowValidationException` (400, with `errors`/`warnings`) and `ResourceNotFoundException` (404). Other 404/400
    responses built with `ResponseEntity.notFound()/badRequest()` had **empty bodies**. Spring MVC errors used Boot's
    default `/error` JSON.
  - credentials-server and cluster-manager: `{"error": "<message>"}` maps. Clients read `.error`.
- **Error bodies now.** Every error of all three services is a `ProblemDetail`, including the ones Spring raises before
  a controller method is chosen: 404 for an unknown path, 405, 406 (unsupported `Accept`; every operation declares the
  media type it produces) and 415. For that the `@RestControllerAdvice` of each service is not scoped by
  `basePackages`: Spring only applies a scoped advice when a handler method was resolved.
- **Run status.** `workflow_runs.status` is a free string: `PENDING` (inserted by the api-server at start), then the
  value the orchestration service publishes and the message-bridge upserts: `STARTED`, `RUNNING`, `FINISHED`, `FAILED`,
  `CANCELLED`, `TERMINATED` (`ContinuumWorkflow.kt`, `WorkflowStatusReporter.publishUpdate`). The api-server also
  writes `TERMINATED` (and `updated_at`) itself after Temporal has terminated a run (see the terminate section). A
  run that executed to its end is `FINISHED` when no node or loop failed and `FAILED` when one did (Temporal fails
  such a run too); a workflow-level error (for example task-queue resolution) is also `FAILED`.
- **Node status** (`ContinuumWorkflowModel.NodeStatus`): ACTIVE, CONFIGURED, SCHEDULED, BUSY, SUCCESS, FAILED,
  CANCELLED, WARNING, PRE_PROCESSING, POST_PROCESSING, SKIPPED, NOT_REQUESTED (not part of a partial run; never scheduled). **Edge status**: DELIVERED, BROKEN (null = source not
  finished). **Port data status**: SUCCESS, FAILED, WARNING.
- **Workflow nodes and loops** (`WorkflowNode`, `NodeData`). `type` is the React Flow node type: `BaseNode` for
  registered nodes, `Loop` for a loop box, whose `data.nodeModel` is `org.projectcontinuum.core.builtin.Loop`. A node
  inside a loop has optional `parentId` = id of its innermost loop, and its `position` is relative to that loop. The
  loop's `data.collapsed` (optional boolean) is editor state. Both fields are omitted when unset, so loop-free
  workflows are unchanged. Unknown properties of a node or its `data` (editor-only React Flow fields such as `extent`,
  `style`, `zIndex`) are ignored, not rejected. The api-server stores and returns these fields as sent (start body,
  `data.workflowSnapshot`, schedules). Start, validate and schedule creation check the loop structure and the loop's
  CEL condition (see the start section). At run time the orchestration service repeats the loop's members while the
  condition holds; a run's snapshot shows the loop's `data.status` (`BUSY`, then `SUCCESS`, `WARNING`, `FAILED` or
  `SKIPPED`), `data.nodeProgress.message` (`Iteration k of max`, then the final message), the loop's display-only
  `$variable` output and, when it failed, its `$error` text. The Loop's registry entry (`getContinuumNodeMetadata`,
  search, the node tree under `Flow Control`, documentation) exists once the orchestration service has registered it
  at start-up (retried for about two minutes when Kafka or the schema registry is not reachable yet).
- **Node outputs.** A node's outputs are `Map<portId, PortData>`. A produced port is
  `{status: SUCCESS, contentType: "application/parquet", tableSpec: [{name, contentType}...], data: "{remote}<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet"}`, under the run's workflow id; `<executionFolder>` (`<yyyyMMdd>T<HHmmssSSS>Z-<uuid v4>`, UTC) is new for every worker attempt (retry, loop iteration).
  A non-retriable node failure is the port `$error`: `{status: FAILED, contentType: "text/plain", tableSpec: [], data: "<message>"}`.
  Every finished node (failed ones too) also has the system key `$variable`: `{status: SUCCESS, contentType: "application/json", tableSpec: [], data: {<name>: <value>, ...}}`,
  holding the variables that node set (not the inherited ones) plus the worker's defaults
  `<nodeType>_<nodeId>.executionStatus|errorMessage|startTimestamp|endTimestamp|durationMs|inputCount|outputCount`. Every key
  starting with `$` is a system key, not a port: clients listing ports must skip them. So `PortData.data` is a string
  (tables, `$error`) or an object (`$variable`); the spec types it `[string, object]`.
  Parquet lives in S3/MinIO at `<bucket-base-path>/<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet`; nothing deletes these objects, so every attempt's copy stays.
- **MQTT.** Every run update goes Kafka → message-bridge → MQTT topic `continuum/workflow/execution/{workflowId}/update`,
  and the same event is upserted into `workflow_runs` (status, progress, `data.workflowSnapshot`, `data.nodeToOutputMap`).

---

## continuum-api-server

Port 8080. Swagger UI `/swagger-ui/index.html` (`/` redirects there). MCP server (Spring AI, streamable HTTP) at `/mcp`
is not part of the OpenAPI spec.

- **NUL in a JSON body (since 0.0.23).** Every JSON `@RequestBody` is scanned before it is bound
  (`controller.NulCharacterRequestBodyAdvice`, `util.JsonNulCharacterScanner`). A NUL character (`\u0000`) in any string
  value or object key, at any depth, is a **400** `application/problem+json`: title "Invalid request body", `detail`
  "The request body contains a NUL character (\u0000) at '<JSON pointer>'. NUL cannot be stored; remove it from every
  string value and object key.", `pointer` (RFC 6901, control characters in keys escaped as `\uXXXX`, never the raw
  NUL), `errors` (one issue with that message) and empty `warnings`, so it fits the `WorkflowValidationProblem` shape
  of the workflow endpoints. Nothing is bound, saved or sent to Temporal. Why: PostgreSQL `jsonb` (`workflow_runs.data`,
  `workflow_schedules.workflow`) rejects `\u0000` (SQLState 22P05), which used to surface as a 500. Bodies affected:
  `POST /api/v1/workflow`, `/workflow/validate`, `/workflow/partial`, `/workflow/schedule` and
  `POST /api/v1/node-explorer/nodes/task-queues` (not stored, refused for consistency). Other control characters (tab,
  line breaks) are accepted. Query parameters (e.g. the cancel/terminate `reason`) are not stored and are not checked.
  The MCP tools at `/mcp` do not use `@RequestBody` and store nothing.
- **Body charset.** The check reads the body the way Spring's Jackson converter binds it (`util.JsonBodyCharsets`):
  without a `charset` parameter, or with UTF-8/16/32 or US-ASCII, from the raw bytes; with any other declared charset
  (e.g. `ISO-8859-1`), decoded with that charset first, so a Latin-1 body cannot carry a NUL past the check. A body
  the declared charset cannot decode (strict decoding, e.g. byte `0x81` as `windows-1252`) and a `charset` parameter
  that names no known charset on a JSON media type (Spring's 415 "Could not parse Content-Type" is turned into this
  400) get the same 400 "Invalid request body" with one `errors` entry, empty `warnings` and no `pointer`. Neither
  echoes body content nor the client's charset name. A non-JSON media type with a bad charset (e.g.
  `text/plain;charset=klingon`) keeps its 415, like any media type the endpoint does not consume. Every endpoint that
  takes a JSON body documents this 400 with `WorkflowValidationProblem` (it declares `pointer`; `ProblemDetail` declares
  it too).
- **Malformed body.** A body Spring cannot read as the expected JSON (invalid JSON, wrong shape, missing body) keeps
  Spring's 400 (title "Bad Request", fixed detail "Failed to read request", never any body content) and gets one
  `errors` entry with that detail and an empty `warnings` (`ApiExceptionHandler.handleHttpMessageNotReadable`), so
  every refused body on an endpoint that takes a JSON body has the documented `WorkflowValidationProblem` shape. One
  malformed body gets a more specific detail: a workflow whose `version` is not a JSON integer (`1.9`, `1.0`, `1e0`,
  `"1"`, `true`, `null`, an array, an object, or an integer outside the 32-bit range). Its detail is the fixed text of
  `WorkflowVersionNotIntegerException` ("The workflow "version" must be a JSON integer ..."), which names `version`
  and repeats nothing the client sent; `errors` carries the same text. A missing `version` keeps the generic detail.

### POST /api/v1/workflow — start a workflow run

- **Purpose.** Starts one execution of a complete workflow (the `.cwf` content authored in the workbench).
- **Callers.** Workbench `WorkflowService.startWorkflow` (reads `workflowId`; on error reads `detail`, then `message`,
  then `error`), system tests.
- **Identity.** User-scoped: the run is owned by `x-continuum-user-id`.
- **Body.** `ContinuumWorkflowModel` (`version`, `name` required; `active`, `nodes`, `edges` default). `version` is the
  workflow file-format version and must be a JSON integer (read by `WorkflowVersionDeserializer`; a decimal such as
  `1.9` or `1.0`, a string, a boolean, `null`, an array, an object or a number beyond 32 bits is a 400 whose detail
  says the version must be an integer, never rounded or converted); any version from `WORKFLOW_SUPPORTED_VERSION_MIN`
  to `WORKFLOW_SUPPORTED_VERSION_MAX` (both included, currently 1 to 1) is accepted; a missing one is a 400 ("Failed to
  read request") and any other integer (below the minimum, above the maximum, zero or negative) is a 400 "Invalid
  workflow" naming the supported range. The model has no `id`. `name` becomes the
  run's `workflowUri` and the `Continuum:WorkflowFileName` search attribute, so it must be a valid URI
  (`URI.create`). Node `propertiesSchema`, `inputs`, `outputs` from the body are ignored for validation: the registry
  decides. Nodes may carry the optional loop fields `parentId` and `data.collapsed` (see "Workflow nodes and loops");
  unknown node fields are ignored.
- **Validation.** Shared `WorkflowValidator`, `RUN` mode: unique node ids, every `data.nodeModel` registered, edge
  endpoints and ports exist, no self or duplicate edges, one edge per input port, no cycles, properties valid against
  the registered schema. Node ids, edge `sourceHandle`/`targetHandle` and the ports of the submitted or registered
  node definition must not start with `$` (reserved for system keys such as `$error` and `$variable`). All errors are
  collected.
  - Node ids (since 0.0.23, shared rule `commons.validation.NodeIdRule`): every node id must match
    `^[A-Za-z0-9_]{1,64}$` (letters, digits, `_`; a leading digit is fine, so the workbench's numeric ids pass). Any
    other id (a hyphen, dot, colon, space, `/`, `\`, `..`, a control character such as NUL, more than 64 characters)
    is one error, `node` = the id as sent: "Node key '<id>' is not a valid node id: a node id must be 1 to 64 letters
    (A-Z, a-z), digits or underscores (pattern ^[A-Za-z0-9_]{1,64}$). Rename the node and update the edges that use
    it." Control characters are shown as `\uXXXX` in the message, and an id over 80 characters is cut. A `$` id gets
    only the reserved-prefix error. An edge naming such an id is not reported again; an edge naming a key that is not a
    node is "source/target node key '...' does not exist". A NUL in a node id is caught earlier by the body check
    above ("Invalid request body"). Before, a NUL in a node id was a 500 (PostgreSQL `jsonb`
    cannot store it) and other unsafe ids only failed on the worker; now all are a 400 and nothing is stored or
    started. The worker applies the same rule again.
  - Loops (each one error, client-visible texts): `type: "Loop"` without the loop `nodeModel` or the reverse ("Node 'k':
    type 'Loop' is only for the built-in loop ..." / "... needs type 'Loop', not '...'"); a `parentId` that is not a
    node ("... its parent 'p' is not a node of this workflow ...") or not a loop ("... is not a loop ..."); a parent chain
    that is a cycle ("Node 'k': its parent chain 'k' -> 'L' -> 'k' is a cycle ..."); an edge whose source or target is
    a loop ("Edge ...: 'L' is a loop. A loop has no ports; connect the nodes inside it instead.", `edge` set); a path
    that leaves a loop and comes back through an outside node ("The edges leave loop 'L' and come back into it through
    'Y'. ...", `node` = loop). Loop `properties` are checked against the registered Loop schema like any node
    (`maxIterations` 1..10,000, `onLimit` `fail`/`stop-with-warning`, `onNonBooleanResult` `fail`/`treat-as-false`,
    `check` `before`/`after`, `condition` 1..2,048 characters). A loop is never "not connected"; a loop without members
    is a warning.
  - Loop condition (one error per loop, `node` = loop, `property` = `condition`, only when the schema accepted the
    property): the condition is checked as full CEL over `vars` by the cel-java validator; the message is
    "Loop 'L': the condition <reason>: <CEL message> (column n)." with the reason of the first failing rule: `EMPTY`
    "is empty", `TOO_LONG` "is longer than 2048 characters", `TOO_DEEP` "nests brackets deeper than 32 levels",
    `SYNTAX` "is not a valid CEL expression", `CHECK_ERROR` "does not type-check" (unknown names or functions such as
    `now()`, no matching overload), `NOT_BOOLEAN` "does not return true or false" (type neither `bool` nor `dyn`),
    `INVALID_LITERAL` (bad regex, timestamp or duration literal), `REBOUND_NAME` (a macro or `cel.bind` re-binds an
    enclosing name or `vars`). Warnings (never block): "Loop 'L': the condition reads no flow variable, so it never
    changes; ..." (`property` = `condition`) and "Loop 'L': maxIterations N x M nodes inside may exceed the run history
    limit ..." (`property` = `maxIterations`).
- **200** `StartWorkflowResponse {workflowId, warnings[]}`. Warnings never block (nodes without edges, unconnected
  inputs, embedded definition differs from the registry).
- **400** `ProblemDetail` titled "Invalid workflow" with `errors[]` and `warnings[]` (`WorkflowIssue`:
  `message`, optional `node`, `edge`, `property`). Malformed JSON or missing required fields → 400.
- A `name` that is blank or not a valid URI path is one more validation error (400, and an error on validate).
- **500** Temporal unreachable.
- **Side effects.** Inserts a `workflow_runs` row (`PENDING`, `data.workflowSnapshot` = body) **after** validation,
  starts Temporal workflow `IContinuumWorkflow` on `WORKFLOW_TASK_QUEUE` with a random UUID workflow id and the owner in
  the Temporal header. Nothing else is written to the row (the message bridge stores every run event). A failed start deletes the row. Then Kafka/MQTT/S3 via the run itself.
- **Idempotency.** Not idempotent: every call starts a new run.

### POST /api/v1/workflow/partial — start a run of only what one node needs

- **Purpose.** Runs the target node and the ancestors it needs; every other node ends `NOT_REQUESTED`. An ancestor
  with a reusable cached result (carrying the source ports a running node reads) is reused; one without runs in the same
  run, in dependency order. An ancestor loop is reused as a whole when every node inside it is cached (an entry for the loop node itself is optional) and what it reads stays cached, otherwise it runs again as a whole. For the workbench editor's inline run.
- **Identity.** User-scoped (`x-continuum-user-id`): the caller owns the run, and cached output locations must belong to
  the caller's own runs.
- **Body.** `StartPartialWorkflowRequest {workflow, targetNodeId, nodeToOutputsMap?}`; `nodeToOutputsMap` is node id ->
  port id -> `PortData`. Empty or absent is accepted: all ancestors then run with the target. A cached node must have its own upstream providers cached too, and they must not run again (a required loop that cannot be reused whole, or a node re-run for a port a running node reads).
- **200** `StartWorkflowResponse {workflowId, warnings[]}`.
- **400** `WorkflowValidationProblem`, checked in this order, first failing stage wins: the workflow itself (as on start);
  the shared partial rules (unknown target or cached node, cached entry without a reusable result, target
  or downstream has an output, a cached node whose own upstream node is not cached with the port it reads or runs again
  in the same request, loop rules; uncached ancestors with nothing cached below them are not an error); the cached
  outputs (location not of the caller's runs, a nonexistent run gives the identical message, malformed location, failed result). Also a malformed
  body (missing `workflow` or `targetNodeId`), a NUL character, an undecodable body.
- **Side effects.** After all checks: inserts a `workflow_runs` row (`PENDING`, `workflowType` `IPartialWorkflow`,
  `data.nodeToOutputMap` = the cached outputs) and starts Temporal workflow `IPartialWorkflow`. A rejected request writes and
  starts nothing; a failed start deletes the row.
- **Reading outputs.** The output preview (`GET /api/v1/data/{workflowId}/nodes/{nodeId}/outputs/{outputId}`) follows a
  reused or unrelated cached output's stored producer reference for an `IPartialWorkflow` run, after checking that the
  caller owns both runs. Ordinary runs still accept only references under their own workflow id.
- **Idempotency.** Not idempotent: every call starts a new run.

### POST /api/v1/workflow/flow-variables — preview the flow variables a node has

- **Purpose.** Tells the workbench which flow variables a node has, and where each comes from, without a run: the
  loop condition/property picker (what a node could read as input, before it has run) and the Node Outputs dialog's
  Flow Variables tab (what a node has after it has run: its own values plus what it inherited, told apart) both call
  this one endpoint, so neither keeps its own copy of the merge rule. Computes the answer purely from the request's
  own workflow graph and cached outputs, using the same fan-in and loop-carry rule a real run applies.
- **Identity.** Header accepted but unused: nothing is stored, started, fetched from object storage, or scoped to a
  tenant. Everything the computation needs is in the request body.
- **Body.** `FlowVariablesRequest {workflow, targetNodeId, nodeToOutputsMap?}`; `nodeToOutputsMap` is the same shape
  as the partial-run request (node id -> port id -> `PortData`; only each entry's `$variable` port is read, everything
  else ignored). The workflow is **not** checked against the live node registry, only its graph shape is used, so this
  also answers for an invalid or mid-edit workflow. `targetNodeId` may be a loop node itself (answered from its own
  end-of-iteration condition's point of view, since a loop box has no input ports).
- **200** `FlowVariablesResponse {variables[], conflicts[], onlyBuiltIn, someAncestorNotRun}`. Each `FlowVariableInfo`
  has `name`, `value`, `type` (JSON Schema type name), `sourceNodeId` (id of the node, or loop, a value ultimately
  traces back to), `scope` (`upstream | loop-carried | builtin | own`) and `origin` (`set | inherited | overridden`,
  with `inheritedValue` for `overridden`). `conflicts[]` lists every name two parents offered with different values
  (`name`, `keptFromNodeId`, `ignoredFromNodeId`); `onlyBuiltIn` and `someAncestorNotRun` are hints a picker can show
  when the list might be incomplete (an ancestor with no entry in `nodeToOutputsMap` at all).
- **400** `WorkflowValidationProblem`: `targetNodeId` names no node of the workflow (same wording the partial-run
  endpoint uses for its own unknown target), a malformed body, a NUL character, an undecodable body.
- **Side effects.** None: read-only and idempotent, nothing is saved, started or changed.
- **Idempotency.** Idempotent: the same body always answers the same result.

### POST /api/v1/workflow/validate — validate a workflow without running it

- **Purpose.** Dry run of the start checks for the editor. No row, no Temporal call.
- **Callers.** None found yet (planned workbench use); intended for the workbench and AI agents.
- **Identity.** Header accepted and passed on, but not used yet (planned partial run). Treated as user-scoped.
- **Body.** Same as start (including the optional loop fields).
- **200** `WorkflowValidationResponse {valid, nodeCount, edgeCount, errors[], warnings[]}`. An invalid workflow is a
  200 with `valid: false`.
- **400** malformed body, a NUL character anywhere in the body, a body its declared charset cannot decode, or an
  unknown charset (same
  body check and problem as start, documented as `WorkflowValidationProblem`). An invalid workflow is a 200 with
  `valid: false`, never a 400.
  **Idempotent**, no side effects.

### Removed in platform 0.0.23 (no caller left in the workbench or the platform)

`GET /api/v1/workflow/active`, `/workflow/{workflowId}/status`, `/workflow/list`, `/workflow/count`, `/workflow/tree`,
`GET /api/v1/workflow-runs/count`, `GET /api/v1/workflow/schedule/filter` and
`GET /api/v1/node-explorer/nodes/documentation?nodeId=`. Run state comes from `GET /api/v1/workflow-runs` and
`/workflow-runs/{workflowId}`; schedules from `GET /api/v1/workflow/schedule` (optionally `?name=`) and
`/workflow/schedule/{scheduleId}`; node docs from the path form above.

### POST /api/v1/workflow/{workflowId}/cancel and /terminate — stop a run

- **Callers.** Workbench viewer and runs tree (`?reason=`, only checks `ok`), system tests.
- **Identity.** User-scoped; ownership is checked before any signal.
- **Query.** `reason` optional free text.
- **204** accepted. The service signals `notifyCancelling` / `notifyTerminating` immediately, then after a 5 s grace
  period calls Temporal `cancel()` / `terminate(reason ?: "Terminated via API")` from a timer thread
  (`WorkflowStopScheduler`).
- **Side effect of terminate.** Once Temporal's `terminate()` returns, `WorkflowService` sets the owner's row to
  `TERMINATED` with `updated_at` = now (`WorkflowRunRepository.markTerminated`: only `status` and `updated_at`, and
  only when the row is still `PENDING`, `STARTED` or `RUNNING`). The rule is **first final status wins**: a row that
  already has a final status (`FINISHED`, `FAILED`, `CANCELLED`, `TERMINATED`) keeps it. A run stuck retrying a
  workflow task never runs its signal handler, so without this write its record stayed `RUNNING`. A healthy run has
  normally already stored its own `TERMINATED` event, so the row is not written again: once a run has handled the
  `notifyTerminating` signal, every status it publishes is pinned to `TERMINATED`, even if its nodes would have finished
  within the 5 s grace period. A run that had already ended when the signal arrived keeps `FINISHED`, `FAILED` or
  `CANCELLED`, and if Temporal reports the run already
  ended, the row is not touched at all. **A run that was cancelled and is then terminated stays `CANCELLED`** in
  `workflow_runs`, with the data from the cancellation, even though Temporal shows it as terminated. The
  message-bridge follows the same rule: its upsert never changes a final status and accepts a later event only when
  it carries the same status, so the run's own later `TERMINATED` events still refresh its data and outputs. Cancel
  has no database write of its own: a run that cannot handle the cancellation stays `RUNNING` (Temporal keeps it
  open too).
- **404** unknown, unowned, or already finished (Temporal not-found on the signal).
- **Idempotency.** Repeating on a running workflow re-signals; on a finished one it is a 404. Final run status
  `CANCELLED` / `TERMINATED` arrives over MQTT and in `workflow_runs`. A terminate recorded by the api-server sends
  no MQTT event (the workbench viewer shows the status of the live update, and falls back to reading the run record
  with `GET /api/v1/workflow-runs/{workflowId}` until it has a final status; it never assumes one).
- **TODO:** a failure of the delayed hard stop is only logged; the caller already got 204.

### GET /api/v1/workflow-runs — page of run summaries from the database

- **Callers.** Workbench runs tree (`page`, `size`, `filter`; reads `content[]` with `workflowId`, `status`,
  `createdAt`, `updatedAt`, and a flat `totalPages`), system tests (`page.*`).
- **Identity.** User-scoped (`owned_by`).
- **Query.** `filter` RSQL over the summary fields (e.g. `workflowUri=="examples/demo.cwf";updatedAt>=2026-11-01T00:00:00Z`),
  `page` (default 0), `size` (default 20), `sort` (RSQL sort, e.g. `createdAt,desc`; the base order is `createdAt` desc).
  `scheduleId` (a UUID) filters: `scheduleId==<uuid>` runs of one schedule, `scheduleId=isnotnull=true` scheduled runs,
  `scheduleId=isnull=true` runs started directly **or whose schedule was deleted** (`workflow_runs.schedule_id` is
  `ON DELETE SET NULL`); `scheduleId==null` and `!=null` are a 400 (null is not a UUID).
- **200** Spring Data page (`VIA_DTO`): `{content: WorkflowRunSummary[], page: {size, number, totalElements, totalPages}}`.
  Summary = `workflowId, workflowType, ownedBy, workflowUri, scheduleId?, progressPercentage, status, createdAt,
  updatedAt` (no `data`).
- **400** `Invalid filter` for unparsable RSQL, an unknown field, or a value of the wrong type (same for `sort`).
- The workbench reads the nested `page` through `readRunsPage` (`continuum-workbench`, `src/common/RunsPage.ts`); it used
  to read a top-level `totalPages`, so "Load more" never appeared.

### GET /api/v1/workflow-runs/{workflowId} — one run with snapshot and outputs

- **Callers.** Workbench viewer (`data.workflowSnapshot`, `data.nodeToOutputMap`, `status`, `createdAt`), system tests.
- **Identity.** User-scoped. **404** unknown or unowned (empty body before this change).
- **200** run with `data: {workflowSnapshot: ContinuumWorkflowModel, nodeToOutputMap: {nodeId: {portId: PortData}}}`,
  plus the summary fields. `workflowSnapshot` has the live
  node/edge statuses from the last event. Loop nodes may also carry optional, nullable `NodeData.iterationCount` and
  `NodeData.maxIterations` integers: the first is the one-based current iteration (or most recently entered after the
  loop ends, with `0` when none began); the second is the effective maximum after validation and is absent when no
  valid limit was established. These are backend-owned runtime values, not the configured loop property; null values
  are omitted from the JSON.

### GET /api/v1/workflow-runs/distinct-workflows — workflow files the caller has run

- **Callers.** Workbench runs tree (`content` strings, `totalPages`), system tests.
- **Query.** `filter` RSQL (as above), `page` (0), `size` (50).
- **200** page of distinct `workflowUri` strings, sorted. With a filter the distinct set is computed in memory over all
  matching rows. **400** for a malformed filter (as above).

### POST /api/v1/workflow/schedule — create a cron schedule

- **Callers.** Workbench schedule dialog (response not read), KNIME scheduler (deserializes the full response), system tests.
- **Identity.** User-scoped.
- **Body.** `CreateWorkflowScheduleRequest {name, cronExpression, timeZone?, continuumWorkflowModel}`. The workbench
  sends a plain label as `name` (free text, unique per owner by convention, not enforced; it does not identify the
  workflow, which is `continuumWorkflowModel.name`). `cronExpression` is a Temporal cron string (5 fields, or `@daily`
  style); `timeZone` an IANA zone (default UTC). The workflow is validated exactly like a start
  (`WorkflowRunValidator`, shared with start and validate), including the workflow `name` check: a name that is not a
  valid URI path (e.g. a KNIME schedule name with spaces) is a 400, and the node id rule (`^[A-Za-z0-9_]{1,64}$`, see
  the start endpoint). The workflow `version` follows the same rules as on start: it must be a JSON integer within the
  supported range (a decimal or a string is a 400 whose detail says the version must be an integer). Before platform 0.0.23 schedule creation skipped
  that check, so runs of such schedules stored a `workflow_uri` `URI.create` rejects; `UriAttributeConverter` reads
  those rows percent-encoded instead of failing the caller's run listing with a 500.
- **201** `WorkflowScheduleResponse` (was 200 before platform 0.0.23; the KNIME scheduler accepts any 2xx).
- **400** invalid workflow (`ProblemDetail` with `errors`/`warnings`); Temporal rejecting the schedule (gRPC
  `INVALID_ARGUMENT`, e.g. bad cron or zone) was an **empty** 400, now `ProblemDetail`. Malformed body → 400.
- **500** any other Temporal failure (unreachable, timeout). The SDK wraps every schedule failure in
  `ScheduleException`; `ApiExceptionHandler` maps it by its gRPC cause, never as a whole to 400.
- **Side effects.** Creates Temporal schedule (id = new UUID) starting `IContinuumWorkflow` with workflow id = schedule
  id and the owner + schedule id in the header, then inserts `workflow_schedules`. Each fire creates runs whose
  `workflow_runs.schedule_id` is set. Not idempotent. The workflow is not revalidated when the schedule fires.

### GET /api/v1/workflow/schedule — list the caller's schedules

- **Query.** `name` optional exact match on the schedule label. There is no filter by workflow: a client finds a
  workflow's schedules by `continuumWorkflowModel.name` in the response.
- **200** `WorkflowScheduleResponse[]`; each entry calls Temporal `describe()` for `paused` and `nextRunTimes`.
  **500** a schedule row whose Temporal schedule is missing, or Temporal failing.
  **TODO:** one stale row fails the whole list; skipping or reporting it per entry is a product decision.

### GET /api/v1/workflow/schedule/{scheduleId} — get one schedule

- **Path.** UUID (non-UUID → 400). **200** response; **404** unknown or unowned (empty body before), or a row whose
  Temporal schedule no longer exists (gRPC `NOT_FOUND`).

The single-schedule operations below (pause, unpause, trigger, delete) map a missing Temporal schedule to the same 404,
and any other Temporal failure to 500. A delete that fails in Temporal keeps the row.

### POST /api/v1/workflow/schedule/{scheduleId}/pause | /unpause — pause or resume firing

- **Query.** `note` optional, stored by Temporal. **204**; **404** unknown/unowned. Idempotent.

### POST /api/v1/workflow/schedule/{scheduleId}/trigger — run now

- **204**: Temporal starts one run immediately, outside the cron. **404** unknown/unowned. Not idempotent.
  **TODO:** the workflow id equals the schedule id, so triggering while a previous fired run still runs may be
  rejected or skipped by Temporal's overlap policy (default `SKIP`); not handled.

### DELETE /api/v1/workflow/schedule/{scheduleId} — delete a schedule

- **204**: deletes the Temporal schedule, then the row (`workflow_runs.schedule_id` → NULL). Runs already started
  continue. **404** unknown/unowned; a second delete is 404.

### GET /api/v1/data/{workflowId}/nodes/{nodeId}/outputs/{outputId} — page of a node output table

- **Callers.** Workbench table view (`page`, `pageSize`; reads `data[]` cells and `totalElements`; 404 = "not
  available"), system tests.
- **Identity.** User-scoped by `workflow_runs.workflow_id` (the primary key) and `owned_by`, checked before anything is
  located or read. Unowned and unknown runs are the same 404 `ProblemDetail` ("Workflow run not found").
- **Location.** The output is located through the run record's stored reference (`data.nodeToOutputMap[nodeId][outputId].data`),
  not recomputed from the URL: a `{remote}` string of 4 segments
  (`<producerWorkflowId>/<nodeId>/<executionFolder>/output.<outputId>.parquet`) whose segments name the node and port
  and whose execution folder passes the node id rule below. For ordinary runs, the producer id must equal this run's id.
  An `IPartialWorkflow` run may follow a different producer id only after a same-owner lookup of that run. S3 key
  `<bucket-base-path>/<that path>`, cache file `<cache-directory>/<that path>`.
- **Path.** `workflowId` = the id of the run record being read; an `IPartialWorkflow` run may reference a different producer id
  in the first segment of `{remote}<producerWorkflowId>/...`. It must
  match `^[A-Za-z0-9._:-]{1,255}$`: the `:` is allowed because a scheduled run's id ends in an RFC 3339 time
  (`<scheduleId>-2026-11-22T01:00:00Z`). `nodeId` and `outputId` must match `^[A-Za-z0-9._-]{1,255}$`. None may be `.`
  or contain `..` (400). Outputs stored by a worker built before platform 0.0.23 (under the Temporal execution id) are not found (404).
- **Query.** `page` ≥ 0 (default 0), `pageSize` 1..1000 (default 10); violations 400.
- **200** `Page {data: Cell[][], currentPage, currentPageSize, totalPages, totalElements, hasNext, hasPrevious}`; each
  row is a list of `{name, contentType, value}` with `value` base64 of the raw cell bytes (`DataCell.value` bytes).
- **Side effects.** Downloads the Parquet file from S3 into the local cache directory on first access (never evicted
  here), then reads it with DuckDB. Read-only for clients.
- **404** "Node output not found" also when the run record has no usable reference for this node and port (missing, not
  a `{remote}` string, naming another node or port, or a malformed execution folder; no storage call is made), when a
  partial run's producer is missing or not owned by the caller (indistinguishable), or when the object is missing
  (`NoSuchKey` or an S3 404). Other storage failures stay 500. The requested-run ownership 404 is checked first, then
  the 400s for ids and paging.

### GET /api/v1/node-explorer/children — one level of the node palette

- **Callers.** Workbench node explorer, jsonforms playground, system tests; the MCP category-listing tool follows it.
- **Identity.** Not user-scoped: every caller sees the same registry.
- **Query.** `parentId` = category path (`Analytics/Text`), empty = root. Unknown path → empty list.
- **200** `NodeExplorerTreeItem[]`: categories (`type: CATEGORY`, `hasChildren: true`, `id` = path) first, then nodes
  (`type: NODE`, `id` = node id = fully qualified class name, `nodeInfo` = registered `NodeData`).
- **Visibility.** A node is listed only while its registration has not expired: `expires_at` is set and in the future
  (database clock). A worker re-announces its nodes every interval (default 60 s) with a time to live (default 180 s),
  so a node whose worker stopped disappears at most one time to live after its last announcement and returns when the
  worker announces it again. A category is listed only while a listed node sits at any depth below it; a category
  whose nodes have all expired is absent from its parent's list and its own path gives an empty list (not 404). A
  registration without a time to live (a worker on an older SDK) has no expiry and is not listed. No row is deleted.

### GET /api/v1/node-explorer/search — search registered nodes

- **Query.** `query` required (400 when missing; blank → `[]`). Case-insensitive substring of name, description,
  documentation or node id.
- **200** tree of matches with their category ancestors (`children` filled). Not user-scoped. Follows the same
  visibility rule as `children`: expired nodes and nodes without an expiry are not matched, and only the categories on
  the path of a matched node appear. The MCP search tool follows it.
- **TODO:** `%` and `_` in `query` act as SQL LIKE wildcards (bound parameter, so no injection).

### GET /api/v1/node-explorer/nodes/{nodeId}/documentation — node docs

- **Callers.** Workbench `NodeExplorerService` (node docs tab), system tests.
- **200** `text/markdown` documentation registered by the worker. **404** unknown node or no documentation (empty
  body before). Not user-scoped. Cached 30 s.
- **Visibility.** Not affected by expiry: answers for a registered node that the palette and search do not list at the
  moment.

### GET /api/v1/node-explorer/nodes/{nodeId} — registered node definition

- **Callers.** Workbench definition refresh for an exact node model id.
- **200** the complete registered `ContinuumWorkflowModel.NodeData`, including property defaults, `propertiesSchema`,
  `propertiesUISchema`, input/output ports and display metadata. Not user-scoped; read-only.
- **404** no definition is registered for the exact id (`ProblemDetail`).
- **Visibility.** Uses `NodeExplorerService.getNodeMetadata` and the registry's exact-id lookup. Palette expiry does
  not hide a retained row; only a missing registration returns 404. The shared node lookup cache can delay a changed
  manifest until its short expiry.

### POST /api/v1/node-explorer/nodes/availability — are these nodes live?

- **Callers.** Workbench workflow editor (warning banner for nodes whose worker has stopped).
- **Body.** `{"nodeIds": [...]}`: at most 500 ids, each non-blank and at most 500 characters; duplicates are answered
  once; an empty list gives an empty answer. **200** `{"nodes": [{"nodeId", "status"}]}`, one entry per distinct id in
  first-requested order. `status` is the enum `LIVE` (a registration exists and `expires_at` is in the future by the
  database clock, the palette's rule `NodeTreeVisibility.LIVE_NODE`), `EXPIRED` (a registration exists but `expires_at`
  is null or past) or `UNKNOWN` (no registration). Not user-scoped; read-only, idempotent, not cached.
- **400** has two body shapes, and the spec documents it as `ProblemDetail`, which both satisfy. A plain problem (title
  "Bad Request", no `errors` or `warnings`, `detail` names the problem and the index) answers more than 500 ids (counted
  before duplicates are removed), a blank id or an id longer than 500 characters. The api-server's refused-body problem
  (`WorkflowValidationProblem` shape: one `errors` entry with the text of `detail`, empty `warnings`) answers a body that
  is not an object with a `nodeIds` string array, including `[null]`, `{"nodeIds": null}` and `{}` (title "Bad Request",
  detail "Failed to read request"), a NUL in an id (title "Invalid request body", `pointer` such as `/nodeIds/0`), and an
  undecodable body or an unknown charset (title "Invalid request body", no `pointer`).
- **Implementation.** `NodeAvailabilityService` runs one query for all ids (`findAvailabilityByNodeIdIn`), no per-id
  lookups.

### POST /api/v1/node-explorer/nodes/task-queues — resolve node ids to worker task queues

- **Callers.** Orchestration `InitializeActivity` before dispatching nodes (no user header), system tests.
- **Body.** JSON array of node ids. **200** `{nodeId: taskQueue}`; unknown ids are absent (the orchestrator retries).
  Not user-scoped. Read-only, idempotent.
- **400** malformed body (not a JSON array of strings: title "Bad Request"), a NUL in a node id (`pointer` is the
  array index, e.g. `/1`), an undecodable body or an unknown charset (title "Invalid request body"): the api-server's
  refused-body problem (`WorkflowValidationProblem` shape, one `errors` entry with the text of `detail`, empty
  `warnings`). The `errors`/`warnings` fields are kept here so that every
  api-server endpoint returns one shape for a refused body; they carry no workflow findings on this endpoint.
- **Visibility.** Not affected by expiry: a registered node that is not currently listed still resolves, so runs,
  workflow start, validation and schedules keep working while a worker restarts.
- **Built-in nodes.** The built-in Loop (`org.projectcontinuum.core.builtin.Loop`) is registered by the orchestration
  service at its start-up with the marker task queue `$builtin` (no Temporal queue, no activity). Asked for it, this
  endpoint returns `$builtin` like any stored queue; the orchestrator never asks, because a loop runs inside the
  workflow.
- **Internal?** Called by the orchestration service, but the workbench and tests use it too and it reveals nothing
  user-specific; kept public.

### POST /api/v1/admin/schedules/validate — check every stored schedule (internal)

- **Callers.** Operators only, through the proxy. Never in the public spec.
- **Identity.** Not owner-scoped (all tenants). Requires one entry of `x-continuum-user-groups` to be in
  `CONTINUUM_ADMIN_GROUPS`; otherwise, and when no admin groups are configured, **404** exactly like an unknown path.
- **Undiscoverable.** For a non-admin the response equals an unknown path's for every method and `Accept`/`Content-Type`:
  `requireAdmin` throws Spring's `NoResourceFoundException` (same body as an unknown path), the mapping declares no
  `produces`/`consumes` (those would answer 406/415 before the check), and a catch-all mapping turns other methods
  into the 404 too. An admin gets the real 405 (`Allow: POST`). Its schemas are pruned from the ungrouped
  `/v3/api-docs`.
- **200** `ScheduleValidationReport {checked, valid, invalid[], unregisteredOnly[], failedToCheck[]}`; results carry
  `scheduleId, name, ownedBy, problems[{nodeId, nodeModel, kind: INVALID_PROPERTIES|UNREGISTERED_NODE, detail}]`.
- **Side effects.** None (report only). Pages through `workflow_schedules` 200 at a time.

---

## continuum-cluster-manager

Port 8080. Embedded React UI at `/ui/` (`/` redirects there).

### GET /api/v1/workbench/tags — available workbench image tags

- **Callers.** Embedded UI. **Identity.** Not user-scoped.
- **200** `DockerHubTag[] {name, lastUpdated (ISO-8601 from Docker Hub, nullable), fullSize (bytes, nullable)}` for
  `WORKBENCH_IMAGE_REPOSITORY`, newest first, up to 100. Cached 5 min; a stale cache is served if Docker Hub fails.
- **502** `{"error": "Failed to fetch data from external service"}` when Docker Hub fails and there is no cache.
  **TODO:** the service wraps `RestClientException` in `RuntimeException`, which today lands in the generic handler
  (500) unless Spring unwraps it; system tests accept 502. Verify.

### GET /api/v1/workbench/variants — overlay variants

- **200** sorted variant names (`<variant>--<resource>.yaml` files in `OVERLAY_PATH`), empty when overlays are
  disabled. Not user-scoped.

### GET /api/v1/workbench/authorize — Traefik ForwardAuth check (internal)

- **Callers.** Traefik `workbench-forward-auth` middleware only. Never in the public spec.
- **Headers.** `x-continuum-user-id` and `X-Forwarded-Host` both **required** (400 when missing).
- **200** the caller owns a RUNNING workbench whose stored `ingressUrl` is `https://<X-Forwarded-Host>`; **403**
  otherwise. Empty bodies. Lookup by ingress URL is cached.
- **Constraint.** `server.forward-headers-strategy: framework` would remove `X-Forwarded-Host` before the controller:
  this path must be excluded from the forwarded-header filter.
- **Any `Accept`.** ForwardAuth forwards the browser's headers (a page load sends `Accept: text/html`), so the mapping
  is `produces = */*`; the class-level `application/json` would make every check a 406.

### POST /api/v1/workbench — create a workbench

- **Callers.** Embedded UI, system tests. **Identity.** User-scoped; `x-continuum-user-id` must be 1–255 characters
  without control characters, quotes or backslashes (400).
- **Body.** `WorkbenchCreateRequest {instanceName, resources?, image?, variant?}`. `resources` fields are Kubernetes
  quantities (`500m`, `2`, `512Mi`, `5Gi`; regex + Fabric8 parse, ≤ 32 chars) with defaults cpuRequest 500m, cpuLimit
  2, memoryRequest 512Mi, memoryLimit 1Gi, storageSize 5Gi; `storageClassName` DNS-1123 subdomain or null. `image`
  must be a valid reference starting with an allowed prefix (`WORKBENCH_ALLOWED_IMAGE_PREFIXES`); default
  `projectcontinuum/continuum-workbench:0.0.5` (**TODO:** this hard-coded default ignores `WORKBENCH_DEFAULT_IMAGE`).
  `variant` must be a listed variant when overlays are enabled.
- **201** `WorkbenchResponse` with status RUNNING.
- **400** validation failure, a missing `instanceName`, or a body that is not JSON.
- **409** an active (RUNNING/SUSPENDED) workbench with the same name already exists ("already exists"; was 400 before
  platform 0.0.23).
- **500** Kubernetes failure (`Kubernetes operation failed: ...`), rendered-manifest verification failure.
- **Side effects.** Creates PVC, Deployment, Service, Ingress (`wb-<instanceId>-*`) in the workbench namespace, rolls
  them back on failure, then inserts the row. AUDIT log lines. Not idempotent.
- A partial `resources` object is accepted: omitted fields take their defaults (the HTTP JSON mapper has the Jackson 3
  Kotlin module).

### GET /api/v1/workbench — list the caller's workbenches

- **200** `WorkbenchResponse[]` (not DELETED/TERMINATING). Status as stored (not refreshed from Kubernetes).

### GET /api/v1/workbench/{instanceName} — workbench status

- **200** `WorkbenchResponse`; the status is refreshed from the Deployment (RUNNING when ≥ 1 ready replica, PENDING
  when not ready, UNKNOWN when the Deployment is missing) and saved if it changed. **404** unknown for this user.
- A SUSPENDED workbench is not refreshed (it has no Deployment on purpose) and stays SUSPENDED, so it can be resumed.

### GET /api/v1/workbench/{instanceName}/liveness — is the pod ready?

- **200** `{ready, status}`: `ready` true only for RUNNING with ≥ 1 ready replica; read-only. **404** unknown.

### PUT /api/v1/workbench/{instanceName}/suspend — stop the pod, keep the volume

- **200** `WorkbenchResponse` (SUSPENDED). Deletes Deployment, Service, Ingress; keeps the PVC. **400** already
  suspended. **404** unknown. **500** Kubernetes failure.

### PUT /api/v1/workbench/{instanceName}/resume — restart a suspended workbench

- **200** (RUNNING, new `ingressUrl`). Re-creates Deployment, Service, Ingress from the stored row. **400** not
  suspended. **404**. **500** (partial resources removed again).

### PUT /api/v1/workbench/{instanceName} — change image or resources

- **Body.** `WorkbenchUpdateRequest {resources?, image?}`; only given fields change, including inside `resources`
  (`WorkbenchResourcesUpdate`: every field optional, an omitted one keeps its current value).
- **200** updated response. **400** invalid image/quantities. **404**. **500** Kubernetes failure (old manifests are
  re-applied). A SUSPENDED workbench only stores the change (no Kubernetes call) and stays suspended; resume applies it.

### DELETE /api/v1/workbench/{instanceName} — delete a workbench and its volume

- **204**. Deletes Deployment, Service, PVC, Ingress by label (data on the PVC is lost), then marks the row DELETED.
  **404** unknown (a second delete is 404). **500** Kubernetes failure (row unchanged).

---

## continuum-credentials-server

Port 8080 (38083 in docker-compose). Embedded React UI at `/ui/` (`/` redirects there). Reached by the workbench under
the `/credentials-manager` prefix. Credential `data` is a flat `string → string` map, encrypted per value with AES-GCM
(master key `CREDENTIALS_ENCRYPTION_MASTER_KEY`) before it is stored, and returned **decrypted** by every read.

Shared facts:
- **Identity.** `/api/v1/credentials/**` is user-scoped by `x-continuum-user-id` (default `anonymous`). Another
  user's credential and an unknown name are the same 404. `/api/v1/credential-types/**` is **not** user-scoped.
- **Reads have a side effect:** every credential returned by a GET (list, by type, by name) gets
  `lastAccessedAt = now` written back, one row update per credential. Reads are therefore not side-effect free.
  **TODO:** list endpoints update every row on each call; probably meant only for `GET /{name}` (the worker read).
- **Data validation.** On create (and on update with `data`), `data` is validated against the credential type's
  `schema` with JSON Schema **draft 4** (networknt). An empty schema `{}` accepts anything.
  **TODO:** draft 4 here vs draft 7 for node properties (`continuum-commons`).
- **Errors before this change:** `{"error": "<message>"}` (`application/json`). Bean-validation errors join all
  field messages: `"name: Name is required; data: Data must not be empty"`. `error` is always a string.
- **Status mapping** (`GlobalExceptionHandler`): `CredentialNotFoundException` and `CredentialTypeNotFoundException`
  → 404; `CredentialAlreadyExistsException` → 409; `CredentialDataValidationException`, `IllegalArgumentException`,
  bean validation, missing header → 400; `OptimisticLockingFailureException` → 409 ("Resource was modified
  concurrently, please retry"); `EncryptionException` → 500 ("Failed to process credential data"); anything else
  → 500 ("Internal server error").
- A missing required field (e.g. `name`) or a non-JSON body is a 400 "Failed to read request": Jackson fails before
  bean validation runs, and the `ResponseEntityExceptionHandler` base maps it (it was a 500 from the catch-all handler).
- **NUL in a JSON body (since 0.0.23).** Every JSON `@RequestBody` is scanned before it is bound
  (`controller.NulCharacterRequestBodyAdvice`, `util.JsonNulCharacterScanner`, a copy of the api-server's). A NUL
  character (`\u0000`) in any string value or object key at any depth (credential `data` keys and values, `name`,
  `description`, anything inside a type's `schema` or `uiSchema`) is a **400** problem detail: title "Invalid request
  body", `detail` and `error` "The request body contains a NUL character (\u0000) at '<JSON pointer>'. NUL cannot be
  stored; remove it from every string value and object key.", and `pointer` (RFC 6901, control characters written as
  `\uXXXX`, at most 200 characters). The value itself is never echoed (it may be a secret). The check runs before bean
  validation, so such a body has no `fieldErrors`. Nothing is encrypted or stored. Before: a NUL in a key, a type
  schema, the name or the description was a 500 (PostgreSQL `jsonb`/`varchar` reject it); a NUL in a credential value
  was stored (values are encrypted) and returned to the node. Malformed JSON keeps "Failed to read request"; tab and
  line breaks pass. Applies to `POST /api/v1/credentials`, `PUT /api/v1/credentials/{name}` and
  `POST /api/v1/credential-types`. The body is read in its declared charset exactly as in the api-server
  (`util.JsonBodyCharsets`): a non-Unicode charset is decoded first, and an undecodable body or an unknown charset
  name on a JSON media type is the same 400 "Invalid request body" with `detail` and `error` but no `pointer`, never
  echoing body content. A non-JSON media type with a bad charset keeps its 415.
  **TODO:** the scanner and the advice exist in both the api-server and here; move
  them into `continuum-commons` once both services can take the change together.

### POST /api/v1/credentials — create a credential

- **Callers.** Embedded UI. Workers never write.
- **Body.** `CredentialCreateRequest {name, type, typeVersion, data, description?}`: `name` 1-255 chars of
  `[a-zA-Z0-9_-]`, unique per user; `type`, `typeVersion` ≤ 50 chars, must name an existing credential type version;
  `data` non-empty `string → string` map valid against the type's schema; `description` ≤ 1000 chars.
- **201** `CredentialResponse` (with decrypted `data`, `lastAccessedAt` null).
- **400** validation failure, a missing field, a non-JSON body or a NUL character anywhere in the body (example
  `nulCharacter`); **404** unknown type or version; **409** name already used by this user.
- **Side effects.** Inserts one `credentials` row with encrypted data. Not idempotent (a repeat is 409).

### GET /api/v1/credentials — list the caller's credentials

- **Callers.** Workbench credential picker (reads `name`, `description`), embedded UI.
- **200** `CredentialResponse[]` including decrypted `data`. Updates `lastAccessedAt` of each (see above).

### GET /api/v1/credentials/type/{type} and /type/{type}/{version} — list by type

- **Callers.** Workbench picker (`/type/{type}`, for `options.credentialType`), KNIME scheduler (`GENERIC`).
- **200** array (empty when none; an unknown type is not a 404). Updates `lastAccessedAt`.

### GET /api/v1/credentials/{name} — get one credential

- **Callers.** Worker starter `CredentialFetcherService` from a node's `execute()` (reads `data`), embedded UI.
- **200** with decrypted `data`; **404** unknown for this user. Updates `lastAccessedAt`.

### PUT /api/v1/credentials/{name} — update a credential

- **Body.** `CredentialUpdateRequest`, every field optional; only given fields change. `name` renames (409 if the
  new name is taken); `type`/`typeVersion`/`data` are rechecked against the (new) type's schema; `data` replaces the
  whole map. A null `description` keeps the old one (it cannot be cleared). **TODO:** clearing `description`.
- **200** updated credential; **400** (also a NUL anywhere in the body), **404** (credential or type), **409** (name
  taken, concurrent change).
- **Side effects.** Updates the row, `updatedBy`/`updatedAt`. Idempotent for the same body.

### DELETE /api/v1/credentials/{name} — delete a credential

- **204**; **404** unknown (a second delete is 404). Nodes that reference the name fail on their next run.

### POST /api/v1/credential-types — register a credential type version

- **Callers.** Operators, system tests. Not user-scoped: any caller can add types (**TODO:** restrict like the
  api-server admin endpoints?).
- **Body.** `CredentialTypeCreateRequest {type, schema?, uiSchema?, version?}`: `type` 1-50 chars `[a-zA-Z0-9_-]`;
  `schema` JSON Schema (draft 4) of the `data` map, default `{}`; `uiSchema` JSONForms UI schema for the UI, default
  `{}`; `version` ≤ 50 chars, default `1.0.0`.
- **201** `CredentialTypeResponse`. **400** validation, or a NUL anywhere in the body, `schema` and `uiSchema`
  included (example `nulCharacter`); **409** type + version exists, or the same type with an
  identical schema and uiSchema exists under another version (the id is a UUIDv5 of type + schema + uiSchema).
- **Side effects.** Inserts a `credential_types` row. Types cannot be changed or deleted (no endpoint; DELETE is 405).

### GET /api/v1/credential-types — list every type version

- **200** `CredentialTypeResponse[]`, including the built-in `GENERIC` 1.0.0 (any string values) seeded at start-up.

### GET /api/v1/credential-types/{type} — versions of one type

- **200** non-empty array; **404** unknown type.

### GET /api/v1/credential-types/{type}/{version} — one type version

- **200**; **404** unknown type or version.
