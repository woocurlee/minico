CREATE TABLE IF NOT EXISTS managed_services (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    name        TEXT    NOT NULL UNIQUE,
    display_name TEXT   NOT NULL,
    description TEXT,
    port        INTEGER,
    working_dir TEXT    NOT NULL,
    start_command TEXT  NOT NULL,
    build_tool  TEXT    DEFAULT 'GRADLE',
    jar_path    TEXT,
    git_repo    TEXT,
    branch      TEXT    DEFAULT 'main',
    health_check_url TEXT,
    env_file    TEXT,
    status      TEXT    DEFAULT 'UNKNOWN',
    pid         INTEGER,
    enabled     INTEGER DEFAULT 1,
    whitelisted INTEGER DEFAULT 1,
    process_manager TEXT DEFAULT 'NOHUP',
    hold        TEXT,
    switching_to TEXT,
    created_at  TEXT    DEFAULT (datetime('now')),
    updated_at  TEXT    DEFAULT (datetime('now'))
);

CREATE TABLE IF NOT EXISTS deployment_history (
    id               INTEGER PRIMARY KEY AUTOINCREMENT,
    service_id       INTEGER NOT NULL,
    commit_hash      TEXT,
    branch           TEXT    DEFAULT 'main',
    status           TEXT    NOT NULL DEFAULT 'PENDING',
    triggered_by     TEXT    DEFAULT 'manual',
    started_at       TEXT    DEFAULT (datetime('now')),
    finished_at      TEXT,
    error_message    TEXT,
    previous_jar_path TEXT,
    jar_path         TEXT,
    stage            TEXT,
    FOREIGN KEY (service_id) REFERENCES managed_services(id)
);

CREATE TABLE IF NOT EXISTS request_metrics (
    id                  INTEGER PRIMARY KEY AUTOINCREMENT,
    service_name        TEXT    NOT NULL,
    bucket_time         TEXT    NOT NULL,
    total_count         INTEGER DEFAULT 0,
    success_count       INTEGER DEFAULT 0,
    client_error_count  INTEGER DEFAULT 0,
    server_error_count  INTEGER DEFAULT 0,
    total_latency_ms    INTEGER DEFAULT 0,
    UNIQUE(service_name, bucket_time)
);

CREATE INDEX IF NOT EXISTS idx_metrics_service_time
    ON request_metrics(service_name, bucket_time);

CREATE INDEX IF NOT EXISTS idx_deploy_service
    ON deployment_history(service_id, started_at);

CREATE TABLE IF NOT EXISTS health_results (
    service_id INTEGER NOT NULL,
    scope TEXT NOT NULL,
    result TEXT NOT NULL,
    PRIMARY KEY(service_id, scope)
);

-- A row means the owner was alerted and has not been told about a recovery yet.
CREATE TABLE IF NOT EXISTS backup_problems (
    name TEXT PRIMARY KEY,
    reason TEXT NOT NULL
);
