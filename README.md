<div align="center">
  <strong>🚀 Build visual, crash-proof workflows in your browser — open source, cloud-native, and extensible.</strong>
</div>

<div align="center">
  <img src="https://img.shields.io/badge/Kotlin-69.9%25-blue" alt="Kotlin 69.9%">
  <img src="https://img.shields.io/badge/Eclipse_Theia-IDE-1a237e?logo=eclipse&logoColor=white" alt="Eclipse Theia">
  <img src="https://img.shields.io/badge/Temporal.io-Durable_Execution-000?logo=temporal&logoColor=white" alt="Temporal.io">
  <img src="https://img.shields.io/badge/React_Flow-Canvas-ff0072?logo=react&logoColor=white" alt="React Flow">
</div>

<div align="center">
  <img src="docs/gifs/logo-ani.gif" width="25%" alt="Project Continuum Logo">
</div>

<h1 align="center">Project Continuum</h1>

<div align="center">
  <strong>Visual workflows that actually run — and survive.</strong><br/>
  Inspired by KNIME. Made for the cloud. Built to never die.
</div>

<div align="center">
  <a href="#-quick-start"><img src="https://img.shields.io/badge/Quick_Start-🚀-blue?style=for-the-badge" alt="Quick Start"></a>
  <a href="#-how-it-works"><img src="https://img.shields.io/badge/Architecture-🧱-orange?style=for-the-badge" alt="Architecture"></a>
  <a href="#-contribute"><img src="https://img.shields.io/badge/Contribute-💜-purple?style=for-the-badge" alt="Contribute"></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-green?style=for-the-badge" alt="License"></a>
</div>

<div align="center">
  <em>No desktop. No install. Just resilient workflows, in your browser.</em>
</div>

---

## 🌐 Ecosystem

Project Continuum is split across several focused repositories:

| Repository | Description |
|-----------|-------------|
| **Continuum** (this repo) | Core backend — API server, worker framework, shared libraries |
| [continuum-workbench](https://github.com/projectcontinuum-org/continuum-workbench) | Browser IDE — Eclipse Theia + React Flow workflow editor |
| [continuum-feature-base](https://github.com/projectcontinuum-org/continuum-feature-base) | Base analytics nodes — data transforms, REST, scripting, anomaly detection |
| [continuum-feature-ai](https://github.com/projectcontinuum-org/continuum-feature-ai) | AI/ML nodes — LLM fine-tuning with Unsloth + LoRA |
| [continuum-feature-template](https://github.com/projectcontinuum-org/continuum-feature-template) | Template — scaffold your own custom worker with nodes |

---

## 📦 What's In This Repo

This monorepo contains the **core backend infrastructure** for Project Continuum:

| Module | Purpose |
|--------|---------|
| `continuum-commons` | Shared library — node model base classes, workflow/runtime data types, partial-run validation and planning, Parquet/S3 utilities, node registration timing and heartbeat |
| `continuum-worker-springboot-starter` | Spring Boot starter for building workers — auto-registers nodes with Temporal |
| `continuum-api-server` | REST API server — manages workflows, node registry (the palette lists live registrations; exact-id node definitions remain available while their rows are retained), executions, and tenant-scoped node-output previews |
| `continuum-orchestration-service` | Temporal workflow engine — runs `IContinuumWorkflow` full runs and `IPartialWorkflow` partial runs (implemented by `ContinuumWorkflow` and `PartialWorkflow`) that reuse cached ancestors (a fully cached loop too) and run the uncached ones, rejecting a cached node whose own ancestors are not cached or run again (partial runs start through `POST /api/v1/workflow/partial`); registers the built-in Loop at start-up |
| `continuum-message-bridge` | Kafka-to-MQTT bridge — streams execution events to the browser and stores node registrations (with their expiry) in the node registry |
| `continuum-avro-schemas` | Shared Avro schemas for Kafka messages (the node registration message carries an optional time to live) |
| `continuum-loop-condition` | Loop condition validator and evaluator (full CEL, Google cel-java), used by the API server and the orchestration service only ([README](continuum-loop-condition/README.md)) |
| `continuum-knime-base` | KNIME compatibility layer (experimental) |

> **Looking for workflow nodes?** See [continuum-feature-base](https://github.com/projectcontinuum-org/continuum-feature-base) and [continuum-feature-ai](https://github.com/projectcontinuum-org/continuum-feature-ai).
>
> **Looking for the UI?** See [continuum-workbench](https://github.com/projectcontinuum-org/continuum-workbench).

---

## 🔥 Why It's Cool

- **Truly cloud-native** — not a desktop app ported to the web. Built from day one for browsers, containers, and distributed infrastructure.
- **Crash-proof by design** — powered by [Temporal](https://temporal.io), workflows survive process crashes, network failures, and restarts without losing a single step.
- **Watch it happen live** — every node execution streams back to your browser in real time via Kafka → MQTT. No refresh. No polling.
- **Data stays fast** — nodes pass Apache Parquet tables, not JSON blobs. Columnar, compressed, query-ready from the start.
- **Extend without breaking** — add new capabilities by deploying new workers, not by touching existing ones. Zero downtime. Zero coupling.

---

## 🎬 See It In Action

<div align="center">
  <img src="docs/gifs/Sensor Anomaly.gif" width="80%" alt="Sensor Anomaly Detection Workflow">
</div>

<div align="center"><em>↑ A real workflow: streaming sensor data → anomaly detection → alert — all drag-and-drop.</em></div>

---

## 💡 The Idea

Start with a drop.
One node. Two.
Transform. Branch. Loop.

Each step tiny.
But at the end — it's a river.
A request turned system.
A click turned outcome.

> **Most tools look good. Then break.**
> We want graphs that keep running —
> even if Kafka dies, even if S3 lags, even if your code crashes.

---

## ✨ Features at a Glance

| | Feature | Description |
|---|---------|-------------|
| 🎨 | **Browser-Native Canvas** | Drag-and-drop workflow editor — real IDE feel, zero install |
| 🔁 | **Indestructible Execution** | Workflows survive crashes, restarts, and infrastructure failures |
| ⚡ | **Live Streaming Updates** | Watch your workflow execute step-by-step in real time |
| 📊 | **Columnar Data Passing** | Parquet tables between nodes — fast, query-ready |
| 🏷️ | **Flow Variables** | Nodes set small key/value variables (`executionContext.setFlowVariable(...)`) that every downstream node can read; they travel under the reserved `$variable` key, capped per node by `continuum.core.worker.flow-variables.max-size-bytes` (default 64 KiB). Every node also exports defaults such as `restNode_3.executionStatus`, `.durationMs` and `.outputCount` |
| 🧪 | **AI / ML Ready** | Train models with Unsloth, run inference, all inside your flow |
| 🐳 | **Self-Hostable** | Docker Compose up and you're running |

**Operator note:** the api-server schedules the hard stop for cancel and terminate requests in an in-memory timer,
5 seconds after signaling Temporal. If the api-server restarts in that interval, the pending stop and terminate
recording are lost; reissue the request after the server is available. The stop scheduler is not durable across restarts.

---

## 🧱 How It Works

```
┌─────────────────────────────────────────────────────┐
│                    BROWSER                           │
│   Eclipse Theia + React Flow (drag & drop canvas)   │
└──────────────────────┬──────────────────────────────┘
                       │ WebSocket / REST
                       ▼
┌─────────────────────────────────────────────────────┐
│              BACKEND (Kotlin + Spring Boot)          │
│         Typed, clean, contract-safe API server       │
└──────┬──────────────────────────────┬───────────────┘
       │                              │
       ▼                              ▼
┌──────────────┐          ┌───────────────────────┐
│   Temporal   │          │   Kafka → MQTT (WS)   │
│  Durable     │          │   Live event stream    │
│  Execution   │          │   step-by-step updates │
└──────────────┘          └───────────────────────┘
       │
       ▼
┌─────────────────────────────────────────────────────┐
│         Storage: AWS S3 / MinIO (local dev)         │
│         Format: Apache Parquet — columnar, fast     │
└─────────────────────────────────────────────────────┘
```

### The Stack

| Layer | Technology | Why |
|-------|-----------|-----|
| **Canvas** | [Eclipse Theia](https://theia-ide.org/) + [React Flow](https://reactflow.dev/) | Full IDE experience in the browser |
| **Engine** | [Temporal](https://temporal.io) | Durable execution, auto-retry, infinite scale |
| **Events** | Kafka → MQTT over WebSockets | Real-time step-by-step workflow updates |
| **Data** | Apache Parquet | Fast, columnar, query-ready inter-node data |
| **Flow Variables** | `$variable` system key, JSON | Small key/value context collected from all ancestors, next to the data ports |
| **Storage** | AWS S3 / MinIO | Open, portable, no vendor lock-in |
| **Backend** | Kotlin + Spring Boot | Type-safe, clean, battle-tested |
| **Resilience** | Temporal | Fails? Retries. Crashes? Recovers. Forever. |
| **Flow Control** | Output `null` on a port = flow stops; the built-in **Loop** repeats the nodes inside it while a CEL condition over flow variables holds | Guard logic and while loops. |

---

## 🧬 AI Training Workflows

<div align="center">
  <img src="docs/gifs/Unsloth1.gif" width="80%" alt="Unsloth AI Training Workflow">
</div>

<div align="center"><em>↑ Fine-tune LLMs with Unsloth — right inside your workflow graph.</em></div>

---

## 🚀 Quick Start

### Option A: IntelliJ IDEA (Recommended)

> 🧠 **Zero-config IDE setup** — This repo ships with shared [IntelliJ IDEA Run Configurations](https://www.jetbrains.com/help/idea/run-debug-configuration.html) in the `.run/` directory. Just open the project and they'll be **auto-detected** in your Run/Debug toolbar — no manual setup needed.
>
> Included configurations: **ApiServer**, **MessageBridge**

1. Open the project in IntelliJ IDEA
2. Pull Git LFS binaries (DuckDB extensions are tracked with LFS):
   ```bash
   git lfs install
   git lfs pull
   ```
3. Start infrastructure:
   ```bash
   cd docker && docker compose up -d
   ```
3. Select a run configuration from the toolbar and hit ▶️ — start **ApiServer** and **MessageBridge**
4. Start a feature worker from one of the feature repos (e.g., [continuum-feature-base](https://github.com/projectcontinuum-org/continuum-feature-base))
5. Start the browser UI from [continuum-workbench](https://github.com/projectcontinuum-org/continuum-workbench)
6. Open [http://localhost:3002](http://localhost:3002) and start building workflows!

### Option B: Command Line

```bash
# Clone the repo
git clone https://github.com/projectcontinuum-org/continuum-platform-core.git
cd Continuum

# Pull Git LFS binaries (DuckDB extensions are tracked with LFS)
git lfs install
git lfs pull

# Spin up infrastructure (Temporal, Kafka, MinIO, Mosquitto)
cd docker
docker compose up -d

# Build & run the backend
./gradlew :continuum-api-server:bootRun --args='--server.port=8080'

# (In another terminal) Build and run Message Bridge (Kafka → MQTT)
./gradlew :continuum-message-bridge:bootRun --args='--server.port=8082'

# Start a feature worker from a feature repo (e.g., continuum-feature-base)
# See: https://github.com/projectcontinuum-org/continuum-feature-base

# Start the browser UI from the workbench repo
# See: https://github.com/projectcontinuum-org/continuum-workbench
```

> 💡 **Tip:** Pass any `spring.*` property via `--args`:
> ```bash
> ./gradlew :continuum-api-server:bootRun --args='--spring.profiles.active=dev --server.port=9090'
> ```

> 💡 Full setup guide coming soon. For now — explore, break things, open issues.

### Git LFS is required

The API server bundles DuckDB's `httpfs` extension for every platform under
`continuum-api-server/src/main/resources/duckdb-extensions/`, tracked with [Git LFS](https://git-lfs.com).
Without LFS those files are small text pointers, and the API server **refuses to start**
("Bundled DuckDB extension ... is almost certainly a Git LFS pointer file"). After cloning, run once:

```bash
git lfs install
git lfs pull
```

CI checkouts that build modules use `actions/checkout` with `lfs: true` for the same reason.

### Backend tests

The message-bridge tests include PostgreSQL integration tests (the run-record upsert guard, which keeps the first final
status of a run, the node registry upsert, the registration sync and the `schema.sql` migration), and the api-server
tests include ones for the node explorer queries (listing and search hide expired nodes) and for the `workflow_runs`
migration in `schema.sql` (it drops the run id column of earlier 0.0.23 builds). Docker must be available to run them;
without Docker they are skipped:

```bash
./gradlew :continuum-message-bridge:test
./gradlew :continuum-api-server:test
```

### Code formatting

Kotlin sources and Gradle scripts are formatted with **Spotless** + **ktlint** (versions in `gradle/libs.versions.toml`,
rules in the root `build.gradle.kts`). `spotlessCheck` runs as part of `./gradlew check`/`build` and the Unit Tests CI
workflow, so a build or PR fails on any unformatted file.

```bash
./gradlew spotlessApply   # reformat every module's .kt and .gradle.kts files
./gradlew spotlessCheck   # verify; part of check/build, and run in CI
```

### Static analysis (Detekt)

Kotlin sources are also analyzed with **Detekt** 1.23.8 (`io.gitlab.arturbosch.detekt`, catalog alias `libs.plugins.detekt`)
for code-quality issues (complexity, potential bugs, naming, exceptions, etc.). The `detekt-formatting` ruleset is
not used — Spotless/ktlint owns formatting. The config is in `config/detekt/detekt.yml`, tuned for Spring Boot
idioms (constructor injection preferred over `@Autowired`, `LargeClass` excludes test sources, `LongParameterList`
thresholds accommodate Spring constructors and MVC controllers).

`detekt` is part of `./gradlew check`/`build` and the Unit Tests CI workflow, so a PR fails on any violation. Run it
on demand:

```bash
./gradlew detekt   # run static analysis; part of check/build and CI
```

Fix violations in the code, or adjust `config/detekt/detekt.yml` if a rule is a false positive. Never suppress with
`@Suppress` without an explanatory comment.

### Node registration (heartbeat and expiry)

Every feature worker announces its nodes to the node registry when it is ready and **again every interval**, and each
announcement says how long it stays valid (its time to live). The node explorer and node search list a node only while
its announcement has not expired, so a stopped or unreachable worker disappears from the palette by itself and returns
when it announces again. Nothing is deleted: runs, validation, documentation and task-queue lookups by node id keep
working for a node that is not listed. The orchestration service does the same for the built-in Loop. A worker built
against a platform version without a time to live is announced without an expiry and is **not listed**, so rebuild
feature workers against 0.0.23.

To check many nodes at once (for example the nodes of an open workflow), `POST /api/v1/node-explorer/nodes/availability`
takes up to 500 node ids and answers each with `LIVE` (registered, not expired), `EXPIRED` (registered, expired or
without expiry) or `UNKNOWN` (never registered), using the same rule as the palette.

| Setting (environment variable) | Used by | Default | Rule |
|--------------------------------|---------|---------|------|
| `continuum.core.worker.registration.interval-seconds` (`CONTINUUM_CORE_WORKER_REGISTRATION_INTERVAL_SECONDS`) | feature workers | 60 | greater than 0 |
| `continuum.core.worker.registration.ttl-seconds` | feature workers | 180 | greater than the interval; otherwise the worker refuses to start |
| `continuum.core.worker.registration.jitter-percent` | feature workers | 10 | 0 to 50; each wait is the interval minus up to this share of it |
| `continuum.core.orchestration.registration.interval-seconds` / `.ttl-seconds` / `.jitter-percent` | orchestration service | 60 / 180 / 10 | same rules |
| `continuum.core.bridge.registration.min-ttl-seconds` | message bridge | 30 | at least 1 and not above the maximum |
| `continuum.core.bridge.registration.max-ttl-seconds` | message bridge | 3600 | a time to live outside the range is clamped and logged, not rejected |

The bridge counts the time to live from the Kafka record timestamp (never later than the time it processes the
message), so keep the clocks of the nodes synchronised (NTP). A replayed backlog only leaves nodes whose latest
announcement is still inside its time to live. The schema, the expiry rules, the upgrade order and troubleshooting are in
[`docs/feature-registration-system.md`](docs/feature-registration-system.md); the release notes carry the upgrade warning.

### API documentation (OpenAPI)

Every platform HTTP service publishes an OpenAPI 3.1 spec and Swagger UI while running locally:

| Service | Swagger UI | Spec | Committed spec |
|---------|------------|------|----------------|
| `continuum-api-server` | `/swagger-ui/index.html` | `/v3/api-docs/public` | [`docs/api/continuum-api-server.openapi.yaml`](docs/api/continuum-api-server.openapi.yaml) |
| `continuum-cluster-manager` | `/swagger-ui/index.html` | `/v3/api-docs/public` | [`docs/api/continuum-cluster-manager.openapi.yaml`](docs/api/continuum-cluster-manager.openapi.yaml) |
| `continuum-credentials-server` | `/swagger-ui/index.html` | `/v3/api-docs/public` | [`docs/api/continuum-credentials-server.openapi.yaml`](docs/api/continuum-credentials-server.openapi.yaml) |

- `CONTINUUM_API_DOCS_ENABLED` (default `true`) turns the spec and Swagger UI on or off; the Helm chart sets it to
  `false` (override with `--set continuum.apiDocs.enabled=true`). Continuum has no authentication of its own, so the
  docs are not behind a login.
- `CONTINUUM_API_DOCS_INTERNAL_ENABLED` (default `false`) also serves the `internal` group (operator and ForwardAuth
  endpoints) at `/v3/api-docs/internal`.
- `CONTINUUM_API_DOCS_SERVER_URL` pins the spec's server URL (e.g. for client generation); by default it is derived
  from the request, including the proxy's `X-Forwarded-Prefix`.
- Generate a client from a committed spec, e.g.
  `npx @openapitools/openapi-generator-cli generate -i docs/api/continuum-api-server.openapi.yaml -g typescript-fetch -o out/`.
- Endpoint behavior, callers and open questions: [`docs/api/ENDPOINT_INVENTORY.md`](docs/api/ENDPOINT_INVENTORY.md).
  Annotation conventions: [`docs/api/CONVENTIONS.md`](docs/api/CONVENTIONS.md).

### Upgrading

Read the "Upgrade notes" of every [release notes](release_notes/) file between your version and the target before
upgrading. Upgrading to **0.0.23**:

- **Rebuild every feature worker against `continuumPlatformVersion=0.0.23` and deploy the workers before the
  orchestration service.** A worker built against 0.0.22 or older fails every node, because it cannot read the new
  `SCHEDULED` status.
- **Every worker and the orchestration service must be 0.0.23: there is no mixed-version mode.** Every node now
  exports default flow variables, so every workflow carries the `$variable` key. A worker older than 0.0.23 tries to
  download that key from S3, so every node with an upstream node fails.
- **Node output previews of older runs no longer open.** Node outputs are stored and read by the run's workflow id.
  Outputs of runs made before 0.0.23, or by workers not rebuilt against 0.0.23, were stored under the Temporal run id:
  their previews answer 404 and the workbench shows "Output not available". There is no migration; the old folders
  stay in object storage as unreferenced data.
- **Rebuild and redeploy every worker image against 0.0.23 together with the platform**, so new runs store their
  outputs where the api-server reads them.
- **Upgrade the api-server, and the workbench to 0.0.16, together with or before the workers.** Workers store every
  output in a per-execution folder (`{remote}<workflowId>/<nodeId>/<executionFolder>/output.<port>.parquet`), which an
  api-server or workbench from an earlier 0.0.23 build cannot read. Object storage keeps one copy per attempt and loop
  iteration (nothing deletes them); add a bucket lifecycle rule if you wish.
- **Upgrade the message bridge together with the api-server.** A bridge built from an earlier 0.0.23 snapshot writes a
  run id column that the new api-server drops on start, and an api-server pod from such a snapshot still reads it. Do
  not run api-server or bridge pods from earlier 0.0.23 snapshots next to 0.0.23 ones. Those snapshots were never
  released, so this only concerns development and test environments that ran them.
- **A cancelled run that is then terminated stays `CANCELLED`** in its run record (the first final status wins),
  although Temporal shows it as terminated.
- **Breaking for hand-written workflows: node ids must be 1 to 64 letters, digits or underscores**
  (`^[A-Za-z0-9_]{1,64}$`). `POST /api/v1/workflow` and schedule creation answer 400 (problem detail naming the id
  and the rule) for any other node id, before anything is saved or started; `/workflow/validate` reports it. Workers
  refuse such a node with a non-retriable error before touching any file, as a second layer, so a node can no longer
  write outside the worker's cache folder. Workbench workflows (numeric node keys) are unaffected; rename keys such as
  `skip-me`, `src-x` or `node.1` in hand-written workflows.
- **A NUL character (`\u0000`) anywhere in an api-server JSON request body is now a 400** problem detail naming its
  place (it was a 500, because PostgreSQL `jsonb` cannot store it). Nothing is saved or started. The body is read in
  the charset its `Content-Type` declares (UTF-8 by default), and a body that charset cannot decode, or an unknown
  charset name, is the same 400 "Invalid request body".
- **The credentials server refuses a NUL character the same way.** A NUL in any string or key of a credential or
  credential-type body (data keys and values, name, description, schema, UI schema) is a 400 problem detail with
  `pointer` naming its place, never the value. It was a 500, or, for a NUL inside a credential value, silently stored
  encrypted and handed to the node that uses the secret. Nothing is stored. The platform has no production deployment
  yet, so there is nothing to migrate; a NUL value saved by an earlier build in a development or test database keeps
  that value.

Details: [`release_notes/RELEASE_NOTES_v0.0.23.md`](release_notes/RELEASE_NOTES_v0.0.23.md#upgrade-notes).

---

## 🧩 Architecture Philosophy: Workers, Not Monoliths

> **Don't bloat. Distribute.**

Most workflow engines pack every capability into a single worker — and when it breaks, everything breaks.

Continuum takes a different path:

- **One worker = one set of capabilities.** A worker that handles REST calls doesn't need to know about chemistry or AI training.
- **Add capabilities by adding workers — not by inflating existing ones.** Need RDKit nodes? Spin up an RDKit worker. Need Unsloth? That's its own worker. The core stays untouched.
- **Zero downtime for everyone else.** Deploy, update, or crash a worker — other workers keep running. No shared fate.
- **Anyone can host a worker.** You can write and run your own worker offering custom nodes — plug it into the shared registry, and the platform discovers it automatically.

```
┌────────────┐  ┌────────────┐  ┌────────────┐  ┌──────────────┐
│ Base Worker │  │  AI Worker │  │ Chem Worker │  │ Your Worker  │
│  REST, CSV  │  │  Unsloth   │  │   RDKit    │  │  Anything!   │
│  Transform  │  │  Inference │  │  Molecules │  │  Your nodes  │
└─────┬──────┘  └─────┬──────┘  └─────┬──────┘  └──────┬───────┘
      │               │               │                 │
      └───────────────┴───────┬───────┴─────────────────┘
                              ▼
                    ┌──────────────────┐
                    │  Shared Registry  │
                    │  (Auto-discovery) │
                    └──────────────────┘
```

This is the vision: **a marketplace of workers** — lightweight, independent, community-driven.

---

## 🗺️ Roadmap

- [x] Drag-and-drop visual workflow editor
- [x] Durable execution with Temporal
- [x] Live streaming updates via Kafka → MQTT
- [x] Parquet-based data passing between nodes
- [x] Base node library (Transform, REST, Branch, etc.)
- [x] Unsloth AI training node
- [x] IntelliJ IDEA shared run configurations — zero-config dev setup
- [x] Multi-repo architecture — feature nodes developed independently as separate workers
- [ ] 🔁 True `while` / `for` loops with condition builder
- [ ] 🖥️ Electron standalone — run Continuum as a native desktop app, no browser required
- [ ] 🧪 More RDKit chemistry nodes — full RDKit integration for molecular workflows
- [ ] 🔥 PyTorch nodes — training, inference, and model management natively in your flow
- [ ] 🤖 Full AI training node suite (Unsloth ecosystem)
- [ ] 🔌 Plugin store — Slack, Stripe, Databases, AI services
- [ ] 🙋 Human-in-the-loop — interactive workflows with approval gates, manual review steps, and pause/resume
- [ ] 🐛 Visual debugger with timeline replay
- [ ] 👥 Auth, multi-tenancy & RBAC — authentication, role-based access control, and approval workflows baked in
- [ ] 🏗️ Multi-worker ecosystem — bring your own worker with custom nodes, auto-discovered via shared registry, zero downtime for others
- [ ] 📒 Central node repository — a single registry where all workers publish their available nodes, making them discoverable and composable across the platform
- [ ] ☸️ Helm chart — production-ready Kubernetes deployment for horizontal scaling
- [ ] 📦 Zero-config self-host with `docker compose up`

---

## 📺 YouTube Channel — Coming Soon

We're launching a dedicated YouTube channel with deep dives, demos, and architecture walkthroughs. Subscribe to stay in the loop:

- 🎥 **Live workflow builds** — watch real pipelines come together from scratch
- 🧠 **Architecture breakdowns** — how Temporal, Kafka, and the worker ecosystem fit together
- 💬 **Community discussions** — Q&A, roadmap talks, and contributor spotlights

> 🔔 Channel link dropping soon — star the repo so you don't miss it!

---

## 🤝 Contribute

We don't want perfect. We want **working**.

If you see the gap — fill it. Check out the [Issues](https://github.com/projectcontinuum-org/continuum-platform-core/issues) page, pick something, and send a PR.

**First time?** Look for issues labeled `good first issue`. We're friendly.

---

## 📄 License

[Apache 2.0](LICENSE) — open, safe, patent-protected.

---

## 🔗 Related Repositories

| Repository | Description |
|-----------|-------------|
| **Continuum** (this repo) | Core backend — API server, worker framework, shared libraries |
| [continuum-workbench](https://github.com/projectcontinuum-org/continuum-workbench) | Browser IDE — Eclipse Theia + React Flow workflow editor |
| [continuum-feature-base](https://github.com/projectcontinuum-org/continuum-feature-base) | Base analytics nodes — data transforms, REST, scripting, anomaly detection |
| [continuum-feature-ai](https://github.com/projectcontinuum-org/continuum-feature-ai) | AI/ML nodes — LLM fine-tuning with Unsloth + LoRA |
| [continuum-feature-template](https://github.com/projectcontinuum-org/continuum-feature-template) | Template — scaffold your own custom worker with nodes |

---

<div align="center">
  <strong>Welcome. Break it. Fix it. Flow with us.</strong>
</div>

