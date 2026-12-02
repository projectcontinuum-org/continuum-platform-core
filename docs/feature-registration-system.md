# Feature Registration System

## Overview

Workers announce their available node models on a Kafka topic using Avro binary serialization, and keep announcing them: **every node is sent again every interval (60 s by default), each announcement valid for a time to live (180 s by default)**. The `continuum-message-bridge` consumes these messages and upserts them into a PostgreSQL database, creating a centralized registry of all nodes available across all task queues, together with the time at which each registration expires. The api-server lists a node in the palette and in search only while that time is in the future, so a node whose worker stopped, crashed or was removed disappears by itself and comes back when its worker announces it again. Nothing is deleted.

```
┌──────────────────────┐      Avro binary       ┌──────────────────────┐       PostgreSQL           ┌──────────────┐
│  Worker              │ ──── Kafka topic ─────► │  Message Bridge      │ ────► node_tree_entries ──► │  API server  │
│  every 60 s, all     │  FeatureRegistration    │  expires_at = record │       (one row per node     │  palette and │
│  nodes, ttl 180 s    │  ttlSeconds             │  time + ttl          │        and category path)   │  search list │
│  (also the Loop, from│                         │  upsert per node     │       expires_at            │  live nodes  │
│  the orchestrator)   │                         │                      │                             │  only        │
└──────────────────────┘                         └──────────────────────┘                             └──────────────┘
```

---

## AVRO Schema

**File:** `continuum-avro-schemas/src/main/avro/org/projectcontinuum/core/protocol/event/FeatureRegistrationProtocol.avdl`

```avdl
@namespace("org.projectcontinuum.core.protocol.event")
protocol FeatureRegistrationProtocol {

	record FeatureRegistrationRequest {
		string nodeId;
		string workerId;
		string featureId;
		string taskQueue;
		string nodeManifest;
		string documentationMarkdown;
		@logicalType("timestamp-millis")
		long registeredAtTimestampUtc;
		array<string> categories = [];
		map<string> extensions = {};
		union { null, int } ttlSeconds = null;
	}
}
```

| Field | Type | Description |
|-------|------|-------------|
| `nodeId` | `string` | Fully qualified class name (e.g., `org.projectcontinuum.feature.analytics.node.CreateTableNodeModel`) |
| `workerId` | `string` | Unique worker instance ID (`worker-{UUID}`), the same in every announcement of one process and different after a restart |
| `featureId` | `string` | Root package of the feature module (e.g., `org.projectcontinuum.feature.analytics`) |
| `taskQueue` | `string` | Temporal activity task queue name (default: `ACTIVITY_TASK_QUEUE`) |
| `nodeManifest` | `string` | Full `NodeData` metadata serialized as JSON string (title, description, icon, ports, schemas) |
| `documentationMarkdown` | `string` | Node documentation markup text (always present) |
| `registeredAtTimestampUtc` | `timestamp-millis` | When this announcement was made |
| `categories` | `array<string>` | Category paths for the palette tree, e.g. `["analytics/data"]`; empty means a root-level node |
| `extensions` | `map<string>` | Reserved for future use without breaking schema compatibility |
| `ttlSeconds` | `union { null, int }` | Time to live in whole seconds, counted from when the message was produced. A duration, never a point in time. `null` (the default): the producer reports none (a worker on an older SDK) |

**Design decisions:**
- `nodeManifest` is an opaque JSON string rather than typed Avro fields — forward-compatible with any `NodeData` changes
- One message per node (not batched) for clean idempotent upsert semantics
- Avro binary serialization via Schema Registry (not JSON) on the `continuum-core-event-FeatureRegistration` topic
- `ttlSeconds` is optional and last, so schemas stay compatible both ways: a message written without it decodes with `ttlSeconds = null`, and a message with it decodes with the previous schema (the field is ignored). Old and new workers and bridges can therefore run together; what an old worker's registration means for the registry is described under "Legacy registrations".
- The expiry is a duration plus the record time, not a timestamp written by the worker, so the bridge never trusts a worker's clock further than "not in the future".

---

## Producer — `continuum-worker-springboot-starter`

**Files:** `continuum-worker-springboot-starter/src/main/kotlin/org/projectcontinuum/core/worker/starter/registration/` — `FeatureRegistrationPublisher` (the heartbeat), `NodeRegistrationSnapshots`, `FeatureRegistrationRequestFactory`, `FeatureRegistrationSender`, `RegistrationTimingProperties`, `FeatureRegistrationSchedulerConfig`. The timing and the repeating loop are shared with the orchestrator in `continuum-commons` (`registration/RegistrationTiming`, `RegistrationHeartbeat`, `DelayedTaskScheduler`).

### Behavior

1. On `ApplicationReadyEvent` (fires after all beans are initialized and StreamBridge is ready) reads the registration data of every `ContinuumNodeModel` bean **once** (`NodeRegistrationSnapshots`, so the prototype beans are not rebuilt every round). A node whose data cannot be read is logged and left out.
2. Starts a heartbeat on the daemon thread `feature-registration`. The first round runs at once; each later round starts after `interval − random(0 … jitter %)`, so a wait is never longer than the interval.
3. Every round sends **all** nodes: one `FeatureRegistrationRequest` per node with `ttlSeconds` set, Kafka message key = `nodeId` for deterministic partition assignment. One `worker-<uuid>` is generated per process and reused in every message.
4. A node whose send fails or is refused does not stop the other nodes of the round, and a failing round does not stop the next one. The first round logs each node at INFO; later rounds log at DEBUG (failures at WARN/ERROR). The heartbeat stops on shutdown.

### Properties

| Property (env var by relaxed binding) | Default | Rule |
|---|---|---|
| `continuum.core.worker.registration.interval-seconds` (`CONTINUUM_CORE_WORKER_REGISTRATION_INTERVAL_SECONDS`) | 60 | greater than 0 |
| `continuum.core.worker.registration.ttl-seconds` | 180 | must be greater than the interval, otherwise the worker refuses to start; keep it at three intervals or more so one lost announcement does not hide the nodes |
| `continuum.core.worker.registration.jitter-percent` | 10 | 0 to 50 |

An invalid combination stops the application with a message naming the property.

### featureId Derivation

Strips the trailing `.node` package segment from the node's fully qualified class name:

```
org.projectcontinuum.feature.analytics.node.CreateTableNodeModel → org.projectcontinuum.feature.analytics
org.projectcontinuum.feature.ai.node.UnslothTrainerNodeModel     → org.projectcontinuum.feature.ai
org.projectcontinuum.feature.template.node.ColumnJoinerNodeModel  → org.projectcontinuum.feature.template
```

### Kafka Binding Configuration

```yaml
# spring.cloud.stream.bindings
continuum-core-event-FeatureRegistration-output:
  binder: main-kafka-cluster
  destination: continuum-core-event-FeatureRegistration
  content-type: application/*+avro
  producer:
    use-native-encoding: true

# spring.cloud.stream.kafka.bindings (per-binding override)
continuum-core-event-FeatureRegistration-output:
  producer:
    configuration:
      value.serializer: io.confluent.kafka.serializers.KafkaAvroSerializer
      schema.registry.url: ${CONTINUUM_KAFKA_MAIN_SCHEMA_REGISTRY}
```

---

## Producer — `continuum-orchestration-service` (built-in nodes)

**File:** `continuum-orchestration-service/src/main/kotlin/org/projectcontinuum/core/orchestration/registration/BuiltinNodeRegistrationPublisher.kt`

Built-in nodes run inside the orchestrator, not on a worker (today only the Loop, `org.projectcontinuum.core.builtin.Loop`).
On `ApplicationReadyEvent` the orchestrator publishes one `FeatureRegistrationRequest` per built-in node, with the same
binding block as the worker starter:

- `featureId` = `org.projectcontinuum.core.builtin`, `taskQueue` = `$builtin` (a marker, never a Temporal queue), `workerId` = `orchestration-<uuid>`
- `nodeManifest` = the node's `NodeData` (for the Loop: `LoopNodeDescriptor.nodeData` in `continuum-commons`), `categories` = `["Flow Control"]`
- Kafka message key = `nodeId`
- The send runs on a background thread (`builtin-node-registration`), so start-up never waits for it, and is retried
  with backoff (`RegistrationRetryPolicy`: 5 attempts, waiting 5, 10, 20 and 40 s, about two minutes). Every attempt
  reuses the same `workerId`. A failed attempt is logged as a warning, the last one as an error naming the node and the
  number of attempts; nothing is sent after a success; shutting the service down stops pending retries.
- Every message carries `ttlSeconds` (default 180), and after the start-up registration `BuiltinNodeRegistrationHeartbeat`
  (the shared `RegistrationHeartbeat`) sends all built-in nodes again every interval (default 60 s) with the same
  `workerId`, so the Loop stays listed while the orchestration service runs. A beat that fails logs a warning and waits
  for the next interval, so a Loop whose start-up attempts all failed appears once a later beat gets through; a restart
  is no longer needed for that. Shutdown stops the retries and the heartbeat.

| Property (env var by relaxed binding) | Default | Rule |
|---|---|---|
| `continuum.core.orchestration.registration.interval-seconds` | 60 | greater than 0 |
| `continuum.core.orchestration.registration.ttl-seconds` | 180 | must be greater than the interval, otherwise the service refuses to start |
| `continuum.core.orchestration.registration.jitter-percent` | 10 | 0 to 50 |

---

## Consumer — `continuum-message-bridge`

**Files:** `continuum-message-bridge/src/main/kotlin/org/projectcontinuum/core/bridge/` — `handler/FeatureRegistrationHandler.kt`, `registration/RegistrationExpiryPolicy.kt` (the expiry rules, pure), `registration/RegistrationExpiryProperties.kt`, `registration/KafkaRecordTimestamp.kt`, `service/NodeTreeSyncService.kt`, `repository/NodeTreeEntryRepository.kt`.

### Behavior

1. Non-reactive `Consumer<Message<FeatureRegistrationRequest>>` (Spring Cloud Stream functional consumer)
2. Deserializes Avro binary messages using `KafkaAvroDeserializer` + Schema Registry
3. Asks `RegistrationExpiryPolicy` when the registration expires (rules below) and, unless it has already expired, calls `NodeTreeSyncService.sync(...)`, which places the node under every category path of the message (creating categories as needed, looking an existing category up first) and upserts one row per placement with a single atomic `INSERT ... ON CONFLICT DO UPDATE`
4. Per-message logs are DEBUG (every worker repeats its registration every minute); a clamped time to live, a missing record timestamp and failures are logged above that

### Expiry rules

`expires_at = min(Kafka record timestamp, now) + clamp(ttlSeconds, min-ttl-seconds, max-ttl-seconds)`

| Situation | What the bridge does |
|---|---|
| Time to live in range | `expires_at` as above |
| Time to live below the minimum or above the maximum | clamped into the range and logged at WARN; never rejected |
| Record timestamp in the future (a producer clock running ahead) | `now` is used, so a node cannot stay listed longer than its time to live |
| No record timestamp (`KafkaHeaders.RECEIVED_TIMESTAMP` missing) | processing time is used, logged at WARN |
| `expires_at` is not after `now` on arrival (a replayed backlog) | the message is skipped (DEBUG): a bridge that was down must not bring back a node whose last announcement is over |
| No `ttlSeconds` | row stored or updated with `expires_at = NULL` (see "Legacy registrations") |

| Property (env var by relaxed binding) | Default | Rule |
|---|---|---|
| `continuum.core.bridge.registration.min-ttl-seconds` | 30 | at least 1 and not above the maximum, otherwise the bridge refuses to start |
| `continuum.core.bridge.registration.max-ttl-seconds` | 3600 | |

Keep node clocks NTP-synchronised. A topic with `message.timestamp.type=LogAppendTime` makes the record timestamp the broker's time and removes the dependency on producer clocks.

### Kafka Binding Configuration

```yaml
# spring.cloud.stream.bindings
continuum-core-event-FeatureRegistration-input-in-0:
  binder: main-kafka-cluster
  destination: continuum-core-event-FeatureRegistration
  content-type: application/*+avro
  group: ${spring.application.name}
  consumer:
    use-native-decoding: true

# spring.cloud.stream.kafka.bindings (per-binding override)
continuum-core-event-FeatureRegistration-input-in-0:
  consumer:
    configuration:
      value.deserializer: io.confluent.kafka.serializers.KafkaAvroDeserializer
      schema.registry.url: ${CONTINUUM_KAFKA_MAIN_SCHEMA_REGISTRY:http://localhost:38080}
      specific.avro.reader: true
```

---

## Database Schema

**Table:** `node_tree_entries` on the PostgreSQL database `continuum` (host port 35432 in the local compose stack). It is the node palette as a tree: one row per category and one row per node placement. The bridge writes it; the api-server reads it. Both own an idempotent `schema.sql` (the api-server's carries the same `ALTER`), so either can start first.

```sql
CREATE TABLE IF NOT EXISTS node_tree_entries (
    id                      BIGSERIAL PRIMARY KEY,
    parent_id               BIGINT NULL REFERENCES node_tree_entries(id) ON DELETE RESTRICT,
    type                    VARCHAR(20) NOT NULL CHECK (type IN ('CATEGORY', 'CONTINUUM_NODE')),
    name                    VARCHAR(500) NOT NULL,
    node_id                 VARCHAR(500) NULL,
    task_queue              VARCHAR(255) NULL,
    worker_id               VARCHAR(255) NULL,
    feature_id              VARCHAR(500) NULL,
    node_manifest           JSON NULL,
    documentation_markdown  TEXT NULL,
    extensions              JSONB NULL DEFAULT '{}',
    registered_at           TIMESTAMPTZ NULL,
    last_seen_at            TIMESTAMPTZ NULL,
    expires_at              TIMESTAMPTZ NULL
    -- plus a shape check, unique indexes for category siblings and node placements, and lookup indexes
);

ALTER TABLE IF EXISTS node_tree_entries ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ NULL;
```

- **Upsert key:** a node placement is unique on `(node_id, COALESCE(parent_id, -1))`. The same node on the same category path overwrites its row; replicas of one worker share one row; a node announced under several category paths has one row per path, all with the same `expires_at`.
- **`expires_at`:** when this registration stops being valid: the announcement time plus the time to live. Overwritten by every upsert, so the **latest message decides**, including back to `NULL` for a message without a time to live. The `ALTER` adds the column to a table that already exists, loses no row and changes nothing when run again; existing rows have `NULL`.
- **`last_seen_at`:** the bridge's processing time of the latest message; informational only. Expiry is decided by `expires_at`.
- **JSON columns:** `node_manifest` and `extensions` are queryable with PostgreSQL JSON operators (e.g., `node_manifest->>'title'`).
- **Rows are never deleted by expiry.** The only deletes are the bridge's removal of a placement when a node moves to another category (and of the categories that become empty). There is no clean-up job and no setting for one.

### Upsert Query

```sql
INSERT INTO node_tree_entries (parent_id, type, name, node_id, task_queue, worker_id, feature_id, ..., expires_at)
VALUES (:parentId, 'CONTINUUM_NODE', :name, :nodeId, :taskQueue, :workerId, :featureId, ..., :expiresAt)
ON CONFLICT (node_id, COALESCE(parent_id, -1)) WHERE type = 'CONTINUUM_NODE' DO UPDATE SET
  name = :name,
  task_queue = :taskQueue,
  worker_id = :workerId,
  feature_id = :featureId,
  node_manifest = CAST(:nodeManifest AS JSON),
  ...
  last_seen_at = :lastSeenAt,
  expires_at = :expiresAt
```

The insert draws a sequence value even when it ends in the update, so a node row burns one `id` per announcement (about 3,500 a minute for 58 nodes, harmless for a 64-bit sequence); category rows are looked up first and so burn none.

---

## What the api-server lists

`continuum-api-server` reads the table through `NodeTreeEntryRepository`; the rule is in one place, `NodeTreeVisibility`.

- **Listed** means `type = 'CONTINUUM_NODE' AND expires_at IS NOT NULL AND expires_at > now()` (the database clock). A category is listed only while a listed node sits somewhere below it, at any depth, so the palette never shows an empty folder.
- `GET /api/v1/node-explorer/children` (root and nested), `GET /api/v1/node-explorer/search` and the MCP list and search tools follow this rule.
- **Lookups by exact node id ignore expiry:** `POST /api/v1/node-explorer/nodes/task-queues`, node metadata and documentation, workflow start and validation, schedule creation and the MCP metadata and documentation tools. A node whose worker is briefly away, or whose registration was never listed, still resolves, so running workflows and saved workflows (which embed their node definitions) are unaffected.
- An open palette shows a change only after a Refresh (or a reload); there is no push.

### Legacy registrations

A worker on a starter older than 0.0.23 announces its nodes once, without a time to live. The bridge stores them (`expires_at = NULL`), so task-queue and documentation lookups work, but they are **not listed**; this also applies right after an upgrade to every existing row until its worker announces again. The fix is to rebuild and restart the worker on the 0.0.23 starter. An old and a new replica of one worker running side by side flicker: the old replica's single start-up announcement replaces the shared row's expiry with none until a new replica announces again (at most one interval).

### Upgrade order and failure modes

- **Order:** message bridge, then api-server, then workers (the orchestration service with the bridge and the api-server). A new api-server in front of an old bridge hides every node, because an old bridge stores no expiry.
- **Outage longer than the time to live** (bridge, Kafka or schema registry down): the nodes expire and drop out of the palette. They return at the first announcement after the outage, within one interval. Announcements replayed from a backlog that have expired already are skipped, so a gone worker's nodes do not come back.
- **Clock skew:** see "Expiry rules" above; keep clocks NTP-synchronised.

### Troubleshooting

- **A node is missing from the palette but workflows that use it run.** The lookups by id still work, so the registration exists but has expired or never had a time to live. Check, in this order: is the worker running; is it on the 0.0.23 starter (a worker on an older starter is stored but never listed); did its last announcement reach the bridge (worker log `Feature registration complete. Sent N of M node(s).` at start-up, bridge log at DEBUG); is Kafka or the schema registry reachable from the worker; does `SELECT node_id, last_seen_at, expires_at FROM node_tree_entries WHERE node_id = '<id>'` show `expires_at` in the past or `NULL`. After a restart, wait up to one interval and refresh the palette.
- **A node flickers in and out.** The time to live is too short for the interval (keep it at three intervals or more), the worker is under long pauses, or an old replica is running next to a new one.

---

## Infrastructure

### Docker Compose

The platform services share one PostgreSQL instance (the one Temporal uses) and its `continuum` database. Local compose files mount an init script that creates it. Init scripts only run on the first start of an empty volume.

### Dependencies — `continuum-message-bridge`

```kotlin
implementation("org.springframework.boot:spring-boot-starter-data-jdbc")
runtimeOnly("org.postgresql:postgresql")
implementation(project(":continuum-avro-schemas"))
```

---

## Where the code is

| Class | Module | Purpose |
|------|--------|---------|
| `FeatureRegistrationProtocol.avdl` | avro-schemas | Avro schema, including `ttlSeconds` |
| `registration/RegistrationTiming`, `RegistrationHeartbeat`, `DelayedTaskScheduler` | commons | validated interval / time to live / jitter and the repeating loop shared by the worker starter and the orchestrator |
| `FeatureRegistrationPublisher` and its collaborators | worker-starter | announces every node on start and then every interval |
| `BuiltinNodeRegistrationPublisher`, `BuiltinNodeRegistrationHeartbeat` | orchestration-service | the same for the built-in Loop |
| `FeatureRegistrationHandler`, `RegistrationExpiryPolicy` | message-bridge | Kafka consumer, expiry rules, DB upsert |
| `NodeTreeEntryRepository`, `NodeTreeVisibility` | api-server | listing and search of live nodes; exact-id lookups |

---

## Verification Checklist

1. `docker compose up` — verify the `continuum` database is created
2. `./gradlew build` — all modules compile
3. Start message-bridge — verify the PostgreSQL connection and that `node_tree_entries` has the `expires_at` column
4. Start any worker — check logs for `"Published feature registration for node:"` per node and `"Feature registration complete."`
5. Redpanda Console (port 38082) — verify messages on `continuum-core-event-FeatureRegistration` topic, repeating every interval
6. Query database:
   ```sql
   SELECT node_id, feature_id, node_manifest->>'title' AS title, expires_at
   FROM node_tree_entries WHERE type = 'CONTINUUM_NODE';
   ```
   `expires_at` moves forward every interval for a running worker.
7. `GET /api/v1/node-explorer/search?query=<node title>` lists the node; stop the worker, wait the time to live, and it is gone from search and from `children`, while `GET /api/v1/node-explorer/nodes/<node id>/documentation` still answers. Start the worker again and the node is listed within one interval.
8. `make registry-ttl` in `continuum-system-tests` runs this end to end against a compose stack on a short interval.
