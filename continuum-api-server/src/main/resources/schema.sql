CREATE TABLE IF NOT EXISTS workflow_runs (
    workflow_id     VARCHAR(255) PRIMARY KEY,
    workflow_type   VARCHAR(255) NOT NULL,
    owned_by        VARCHAR(255) NOT NULL,
    workflow_uri    VARCHAR(2048) NOT NULL,
    progress_percentage INT       NOT NULL DEFAULT 0,
    status          VARCHAR(50)  NOT NULL DEFAULT 'PENDING',
    data            JSONB        NOT NULL DEFAULT '{}',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

ALTER TABLE workflow_runs ALTER COLUMN workflow_id TYPE VARCHAR(255) USING workflow_id::VARCHAR(255);

CREATE TABLE IF NOT EXISTS workflow_schedules (
    schedule_id     UUID PRIMARY KEY,
    name            VARCHAR(255) NOT NULL,
    owned_by        VARCHAR(255) NOT NULL,
    cron_expression VARCHAR(120) NOT NULL,
    time_zone       VARCHAR(64),
    workflow        JSONB        NOT NULL DEFAULT '{}',
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_at      TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

ALTER TABLE workflow_runs ADD COLUMN IF NOT EXISTS schedule_id UUID REFERENCES workflow_schedules(schedule_id) ON DELETE SET NULL;
CREATE INDEX IF NOT EXISTS ix_workflow_runs_schedule_id ON workflow_runs (schedule_id) WHERE schedule_id IS NOT NULL;

-- Every endpoint is scoped by owner (list, count, tree, active, cancel, terminate, status, runs and node output), so
-- every one of them filters on owned_by. The list endpoints sort newest first, hence created_at DESC in the same
-- index: the common query (a caller's most recent runs, paged) is then one index scan with no sort. Without it each of
-- these queries scans the whole table, which grows with every run and cannot be pruned through the API.
CREATE INDEX IF NOT EXISTS ix_workflow_runs_owned_by_created_at ON workflow_runs (owned_by, created_at DESC);

-- Earlier 0.0.23 builds stored the id of each Temporal execution in an extra column (with an index) and read node
-- outputs by it. Outputs are now stored and read by workflow_id, the primary key, so the column and its index are dropped. Both statements are
-- no-ops on a database that never had them (0.0.22 and older) and on every start after the first, because this script
-- runs at every start.
DROP INDEX IF EXISTS ix_workflow_runs_run_id;
ALTER TABLE workflow_runs DROP COLUMN IF EXISTS run_id;

-- The message-bridge owns node_tree_entries (it creates and writes it). The node explorer lists only nodes whose
-- registration has not expired, so every query here needs expires_at. This guarantees the column exists when the
-- api-server starts before the bridge has migrated an existing table, instead of failing every listing. A no-op when the
-- column is already there or the table does not exist yet.
ALTER TABLE IF EXISTS node_tree_entries ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ NULL;
