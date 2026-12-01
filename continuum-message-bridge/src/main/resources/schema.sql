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
    expires_at              TIMESTAMPTZ NULL,

    CONSTRAINT chk_node_tree_shape CHECK (
        (type = 'CATEGORY' AND node_id IS NULL AND node_manifest IS NULL)
        OR
        (type = 'CONTINUUM_NODE' AND node_id IS NOT NULL AND node_manifest IS NOT NULL)
    )
);

CREATE UNIQUE INDEX IF NOT EXISTS ux_node_tree_category_sibling
    ON node_tree_entries (COALESCE(parent_id, -1), name) WHERE type = 'CATEGORY';

CREATE UNIQUE INDEX IF NOT EXISTS ux_node_tree_node_placement
    ON node_tree_entries (node_id, COALESCE(parent_id, -1)) WHERE type = 'CONTINUUM_NODE';

CREATE INDEX IF NOT EXISTS ix_node_tree_parent_id ON node_tree_entries (parent_id);

CREATE INDEX IF NOT EXISTS ix_node_tree_node_id ON node_tree_entries (node_id) WHERE type = 'CONTINUUM_NODE';

-- When the registration of a node stops being valid: the time the worker last announced the node plus the time to live
-- it reported. The node explorer lists only nodes that have not expired. NULL means the worker reported no time to
-- live (an older worker), which the node explorer treats as expired. The table above is created only if absent, so a
-- database that already has it needs the column added here; running this again changes nothing.
ALTER TABLE IF EXISTS node_tree_entries ADD COLUMN IF NOT EXISTS expires_at TIMESTAMPTZ NULL;

-- Temporal run id of the execution (node outputs are stored under it). The api-server schema owns workflow_runs and
-- the backfill; this only guarantees the column exists if the bridge starts first. A no-op if the table is not there yet.
ALTER TABLE IF EXISTS workflow_runs ADD COLUMN IF NOT EXISTS run_id VARCHAR(64);
