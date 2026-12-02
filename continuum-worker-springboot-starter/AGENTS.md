## Purpose

Spring Boot auto-starter consumed by every feature worker. Handles the full node-execution lifecycle: S3 download → node `execute()` → S3 upload → progress reporting → feature registration. Feature workers depend on this; they do not re-implement any of this logic.

## Ownership

Core platform team. Published to Maven Central as `org.projectcontinuum.core:continuum-worker-springboot-starter`.

## Local Contracts

- `ContinuumNodeActivity` — Temporal `@ActivityImpl` on `ACTIVITY_TASK_QUEUE` (overridable via `continuum.core.worker.node-task-queue`). Discovers all `@ContinuumNode` beans at `@PostConstruct`, validates the annotation is present and that no declared port id (`inputPorts`, `outputPorts`, `metadata.inputs`, `metadata.outputs`) starts with `$` (`IllegalStateException`), then creates prototype instances on demand via `ApplicationContext.getBean()`. Processes `ProcessNodeModel` (with inputs) and `TriggerNodeModel` (no inputs) paths; both get the same `ExecutionContext` (owner, credentials, flow variables).
- Flow variables:
  - `inputs["$variable"]` becomes `ExecutionContext.inputFlowVariables`. Every `$` key is stripped before `prepareNodeInputs`, so a system key is never downloaded from S3.
  - `outputs["$variable"]` carries the variables the node set itself (`getOutputFlowVariables()`) plus the run's `DefaultFlowVariables`, added in `run()` by `withDefaultFlowVariables` for every result, success or `$error`. Never merge the inherited variables back in: the orchestrator collects them from the ancestors.
  - Defaults: `executionStatus`, `errorMessage` (failed only), `startTimestamp` / `endTimestamp` (epoch ms, measured around the whole activity), `durationMs`, `inputCount` (process nodes: `{portId: rows}` from the downloaded Parquet footers) and `outputCount` (successful nodes: `{portId: rows}` written). They override a node-set variable of the same name and are not counted against the size cap. There is no `statusCode` default.
  - The emitted map is checked against `continuum.core.worker.flow-variables.max-size-bytes` (default 65536, serialized as JSON with the Temporal payload mapper) before outputs are uploaded. Over the cap, or not serializable, is a non-retriable `NodeRuntimeException`.
  - An `output.$<id>.parquet` file is refused (non-retriable).
  - Error outputs carry `$error` plus `$variable` with the defaults (the node-set variables of a failed run are dropped).
- Storage layout (`activity.NodeRunStorageLayout`, pure; `ContinuumNodeActivity` builds one per activity from `info.workflowId` and only delegates): everything is keyed by the run's Temporal **workflow id**, never the run id, because the api-server reads outputs by the workflow id. Outputs are uploaded to `{cacheBucketBasePath}/{workflowId}/{nodeId}/output.{portId}.parquet` and returned as `{remote}{workflowId}/{nodeId}/output.{portId}.parquet`; the scratch folder is `{cache-storage-path}/{workflowId}/{nodeId}` and inputs are downloaded there as `input.{portId}.parquet` from the `{remote}` reference the upstream node returned. A download goes to `input.{portId}.parquet.<uuid>.tmp` and is moved onto the input file with `ATOMIC_MOVE` only when complete, so a retried attempt that finds the input file can trust it; never download straight to the final path. The api-server's `NodeOutputRepository` reads the same layout; change both together.
  - The workflow id is chosen by whoever starts the workflow, so `NodeRunStorageLayout.forWorkflow` refuses an empty id, `.`, `..`, an id with `/` or `\`, or one whose folder leaves the cache root, with a non-retriable `NodeRuntimeException` (the node fails with `$error`) before any file or S3 access. Any other character, including the `:` of a scheduled run's id, is kept.
  - The node id (the node's key in the workflow, numeric in workbench workflows) also becomes a folder name and key segment, so `forWorkflow` refuses a node id that breaks the shared `commons.validation.NodeIdRule` (`^[A-Za-z0-9_]{1,64}$`, the rule the api-server enforces at start; here it is the second layer) or whose folder leaves the run folder, and `nodeCacheFolder`, `inputFile` and `outputFileKey` repeat that check; `inputFile` also refuses a port id with `/` or `\`. Control characters (NUL, tab, line breaks) are refused in every id, and an `InvalidPathException` from `Path.resolve` inside the guard counts as unsafe, so such an id fails once with the non-retriable error instead of a retried plain exception. Never resolve a node id or port id against a path outside this class.
- Progress reporting is rate-limited (`continuum.core.worker.progress-report-rate-limit-ms`, default 5000 ms). Always reports 0%, 100%, and stage changes regardless of rate limit. Progress signals are sent to the parent Temporal workflow via `IContinuumWorkflow.updateNodeProgressSignal()`.
- Background heartbeat scheduler (`continuum.core.worker.heartbeat-interval-ms`, default 60000 ms) keeps long-running activities alive in Temporal even when the node doesn't call `report()`.
- Cancellation: when a heartbeat (background or from `report()`) throws `ActivityCompletionException`, the activity thread is interrupted and the activity rethrows that exception, even if `execute()` swallowed the interrupt or returned normally. Nodes running subprocesses must stop them on `InterruptedException` or on an exception from `report()`. The interrupt is cleared before the worker thread is reused.
- `NodeRuntimeException(isRetriable = false)` causes immediate non-retryable failure: the activity returns an `$error` output with status `FAILED`. Invalid node properties take this path, on the first attempt (the check is in the commons base classes, see `ContinuumNodeActivityValidationTest`). Other exceptions allow Temporal's retry mechanism.
- `CredentialFetcherService` — fetches a named credential on demand via `GET {credentialsServerBaseUrl}/api/v1/credentials/{name}` with `x-continuum-user-id` header. The URL is built with `UriComponentsBuilder.pathSegment(...)` and sent as a `URI`. This encodes `{name}` as a single path segment, so `/`, `?`, `#`, `%` and whitespace in a name cannot change the path or query. Blank, `.` and `..` names are refused (`fetch` returns null and sends no request). `ContinuumNodeActivity` wraps it in a `CredentialFetcher` on `ExecutionContext`, so nodes call `executionContext.getCredential(name)` from `execute()` by whatever name they parsed from their own `properties` — the framework does not scan `propertiesUISchema` to find credentials.
- Feature registration (package `registration`): at `ApplicationReadyEvent`, `FeatureRegistrationPublisher` reads every `ContinuumNodeModel` **once** (`NodeRegistrationSnapshots`; the node models are prototype beans, so they are not rebuilt every round) and announces all nodes at once and then every interval through a `RegistrationHeartbeat` from `continuum-commons` on the daemon thread `feature-registration` (`FeatureRegistrationSchedulerConfig` owns the scheduler bean and shuts it down). One `workerId = worker-<uuid>` per process is in every message. `FeatureRegistrationRequestFactory` builds the message (pure) with `ttlSeconds`; `FeatureRegistrationSender` (`StreamBridgeFeatureRegistrationSender`) sends it keyed by node id and never throws. The registry hides a node whose announcement has expired, so a worker that stops disappears from the palette after at most the time to live and returns at its next announcement. A failing node does not stop the other nodes of the round and a failing round does not stop the next one; the first round logs per node at INFO, later rounds at DEBUG and failures at WARN/ERROR. `@PreDestroy` stops the heartbeat. A worker built on a starter without this change registers once, without a time to live, and is not listed. A round sends its nodes one after the other on the single `feature-registration` thread, and the next wait starts after the round returns, so a slow or unreachable broker (each blocked `StreamBridge.send` can wait up to the producer's `max.block.ms`) stretches a round and can let the nodes expire until a round gets through; keep the time to live well above the longest realistic round.

## Work Guidance

- README: every change here updates the repository root `README.md` (module table, worker configuration) in the same change (root `AGENTS.md`, "User Preferences").
- Config properties consumed by workers:
  - `continuum.core.worker.storage.bucket-name`
  - `continuum.core.worker.storage.bucket-base-path`
  - `continuum.core.worker.cache-storage-path`
  - `continuum.core.worker.node-task-queue` (defaults to `ACTIVITY_TASK_QUEUE`)
  - `continuum.core.worker.progress-report-rate-limit-ms`
  - `continuum.core.worker.heartbeat-interval-ms`
  - `continuum.core.worker.credentials-server-base-url` (default `http://localhost:8083`)
  - `continuum.core.worker.flow-variables.max-size-bytes` (default `65536`)
  - `continuum.core.worker.registration.interval-seconds` (default `60`, greater than 0): seconds between two node announcements
  - `continuum.core.worker.registration.ttl-seconds` (default `180`): seconds an announcement stays valid; must be greater than the interval, otherwise the bean `RegistrationTimingProperties` fails and the worker does not start
  - `continuum.core.worker.registration.jitter-percent` (default `10`, 0 to 50): each wait is the interval minus up to this share of it, so a wait is never longer than the interval
  - Each can be set through its environment variable, e.g. `CONTINUUM_CORE_WORKER_REGISTRATION_INTERVAL_SECONDS`.
- Activity tests that need the worker's progress signals delivered (every successful node signals 100%) run the activity under a small host workflow in `TestWorkflowEnvironment` (see `ContinuumNodeActivityFlowVariablesTest`). A bare `TestActivityEnvironment` cannot deliver signals, so only failure paths work there.
- The `@ActivityImpl` task queue annotation uses a Spring property expression — the constant in `TaskQueues.ACTIVITY_TASK_QUEUE` is the default, but each worker can override it to deploy on a different queue.

## Verification

```bash
./gradlew :continuum-worker-springboot-starter:test
```
