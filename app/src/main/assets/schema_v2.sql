PRAGMA foreign_keys = ON;

CREATE TABLE IF NOT EXISTS storage_meta (
    schema_family TEXT PRIMARY KEY,
    format_version INTEGER NOT NULL,
    created_at_ms INTEGER NOT NULL
);

INSERT OR IGNORE INTO storage_meta (schema_family, format_version, created_at_ms)
VALUES ('main_telemetry', 2, CAST(strftime('%s', 'now') AS INTEGER) * 1000);

CREATE TABLE IF NOT EXISTS catalog_versions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    version TEXT NOT NULL UNIQUE,
    seed_file TEXT,
    imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    notes TEXT
);

CREATE TABLE IF NOT EXISTS parameter_catalog (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    catalog_version_id INTEGER NOT NULL,
    source_id TEXT,
    key TEXT NOT NULL,
    name TEXT NOT NULL,
    group_name TEXT,
    include_desc INTEGER NOT NULL CHECK (include_desc IN (0, 1)),
    note TEXT,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (catalog_version_id) REFERENCES catalog_versions(id),
    UNIQUE (catalog_version_id, key)
);

CREATE TABLE IF NOT EXISTS collection_sessions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    catalog_version_id INTEGER,
    session_type TEXT,
    source_file TEXT,
    source_folder TEXT,
    scenario_hint TEXT,
    started_at TEXT,
    ended_at TEXT,
    di_plus_version TEXT,
    vehicle_model TEXT,
    import_quality TEXT,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (catalog_version_id) REFERENCES catalog_versions(id)
);

CREATE TABLE IF NOT EXISTS polls (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id INTEGER NOT NULL,
    ts TEXT NOT NULL,
    ok INTEGER CHECK (ok IN (0, 1) OR ok IS NULL),
    elapsed_ms INTEGER,
    request_count INTEGER,
    errors TEXT,
    error_category TEXT,
    error_message TEXT,
    requested_parameter_count INTEGER,
    received_parameter_count INTEGER,
    missing_parameter_count INTEGER,
    raw_response_body TEXT,
    import_quality TEXT,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (session_id) REFERENCES collection_sessions(id)
);

CREATE TABLE IF NOT EXISTS decoded_value_dictionary (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    value TEXT COLLATE BINARY NOT NULL UNIQUE
);

CREATE TABLE IF NOT EXISTS poll_values (
    poll_id INTEGER PRIMARY KEY,
    FOREIGN KEY (poll_id) REFERENCES polls(id)
);

CREATE TABLE IF NOT EXISTS telemetry_worker_imports (
    boot_id TEXT NOT NULL,
    helper_generation TEXT NOT NULL,
    poll_sequence INTEGER NOT NULL CHECK (poll_sequence >= 0),
    poll_id INTEGER NOT NULL UNIQUE,
    imported_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (boot_id, helper_generation, poll_sequence),
    FOREIGN KEY (poll_id) REFERENCES polls(id) ON DELETE CASCADE
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS poll_callback_sources (
    poll_id INTEGER NOT NULL,
    source_key TEXT NOT NULL,
    boot_id TEXT NOT NULL,
    helper_generation TEXT NOT NULL,
    stream INTEGER NOT NULL CHECK (stream IN (1, 2, 4)),
    epoch INTEGER NOT NULL CHECK (epoch >= 0),
    source_epoch INTEGER,
    event_sequence INTEGER NOT NULL CHECK (event_sequence >= 0),
    device INTEGER NOT NULL,
    fid INTEGER NOT NULL,
    native_type INTEGER NOT NULL CHECK (native_type IN (1, 2)),
    raw_bits INTEGER NOT NULL,
    received_wall_ms INTEGER NOT NULL CHECK (received_wall_ms >= 0),
    received_elapsed_ms INTEGER NOT NULL CHECK (received_elapsed_ms >= 0),
    source_wall_ms INTEGER CHECK (source_wall_ms IS NULL OR source_wall_ms >= 0),
    quality TEXT NOT NULL,
    PRIMARY KEY (poll_id, source_key),
    FOREIGN KEY (poll_id) REFERENCES polls(id) ON DELETE CASCADE
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS normalized_source_inputs (
    source_key TEXT PRIMARY KEY,
    raw_value TEXT,
    desc_value TEXT,
    source_kind TEXT NOT NULL CHECK (source_kind IN ('poll', 'callback')),
    source_identity TEXT NOT NULL,
    source_boot_id TEXT NOT NULL,
    source_generator_id TEXT,
    source_sequence INTEGER,
    source_epoch INTEGER,
    source_wall_ms INTEGER NOT NULL CHECK (source_wall_ms >= 0),
    source_elapsed_ms INTEGER NOT NULL CHECK (source_elapsed_ms >= 0),
    source_poll_id INTEGER,
    updated_at_ms INTEGER NOT NULL
) WITHOUT ROWID;

CREATE TABLE IF NOT EXISTS vehicle_snapshots (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id INTEGER NOT NULL,
    poll_id INTEGER,
    ts TEXT NOT NULL,
    snapshot_json TEXT,
    data_quality TEXT,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (session_id) REFERENCES collection_sessions(id),
    FOREIGN KEY (poll_id) REFERENCES polls(id)
);

CREATE TABLE IF NOT EXISTS parameter_observations (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    parameter_id INTEGER NOT NULL,
    catalog_version_id INTEGER NOT NULL,
    session_id INTEGER,
    di_plus_version TEXT,
    raw_status TEXT NOT NULL DEFAULT 'unknown',
    desc_status TEXT,
    notes TEXT,
    observed_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (parameter_id) REFERENCES parameter_catalog(id),
    FOREIGN KEY (catalog_version_id) REFERENCES catalog_versions(id),
    FOREIGN KEY (session_id) REFERENCES collection_sessions(id)
);

CREATE TABLE IF NOT EXISTS ec_import_runs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id INTEGER,
    ts TEXT NOT NULL,
    source_path TEXT,
    ok INTEGER NOT NULL CHECK (ok IN (0, 1)),
    source_row_count INTEGER NOT NULL DEFAULT 0,
    source_max_id INTEGER,
    inserted_count INTEGER NOT NULL DEFAULT 0,
    updated_count INTEGER NOT NULL DEFAULT 0,
    error_category TEXT,
    error_message TEXT,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (session_id) REFERENCES collection_sessions(id)
);

CREATE TABLE IF NOT EXISTS ec_energy_consumption (
    source_id INTEGER PRIMARY KEY,
    month TEXT,
    date TEXT,
    start_timestamp INTEGER,
    end_timestamp INTEGER,
    is_deleted INTEGER,
    duration INTEGER,
    trip REAL,
    electricity REAL,
    fuel REAL,
    source_path TEXT,
    first_seen_session_id INTEGER,
    last_seen_session_id INTEGER,
    first_seen_at TEXT NOT NULL,
    last_seen_at TEXT NOT NULL,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (first_seen_session_id) REFERENCES collection_sessions(id),
    FOREIGN KEY (last_seen_session_id) REFERENCES collection_sessions(id)
);

CREATE TABLE IF NOT EXISTS normalized_field_catalog (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    field_key TEXT NOT NULL UNIQUE,
    category TEXT NOT NULL,
    value_type TEXT NOT NULL,
    unit TEXT,
    display_name TEXT NOT NULL,
    device_class TEXT,
    state_class TEXT,
    entity_platform TEXT NOT NULL,
    source_keys TEXT NOT NULL,
    normalizer_id TEXT NOT NULL,
    stale_after_ms INTEGER NOT NULL,
    mqtt_default_enabled INTEGER NOT NULL CHECK (mqtt_default_enabled IN (0, 1)),
    catalog_version TEXT NOT NULL,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS vehicle_state_current (
    field_key TEXT PRIMARY KEY,
    category TEXT NOT NULL,
    value_type TEXT NOT NULL,
    value_text TEXT,
    value_number REAL,
    value_bool INTEGER CHECK (value_bool IN (0, 1) OR value_bool IS NULL),
    quality TEXT NOT NULL,
    quality_detail TEXT,
    unit TEXT,
    source_poll_id INTEGER,
    source_keys TEXT NOT NULL,
    observed_at TEXT NOT NULL,
    changed_at TEXT NOT NULL,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    FOREIGN KEY (field_key) REFERENCES normalized_field_catalog(field_key),
    FOREIGN KEY (source_poll_id) REFERENCES polls(id)
);

CREATE TABLE IF NOT EXISTS normalized_history_field_catalog (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    field_key TEXT NOT NULL,
    category TEXT NOT NULL,
    value_type TEXT NOT NULL,
    unit TEXT NOT NULL,
    source_keys TEXT NOT NULL,
    normalizer_id TEXT NOT NULL,
    catalog_version TEXT NOT NULL,
    UNIQUE (field_key, category, value_type, unit, source_keys, normalizer_id, catalog_version)
);

CREATE TABLE IF NOT EXISTS vehicle_state_history (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    field_id INTEGER NOT NULL,
    value_text TEXT,
    value_number REAL,
    value_bool INTEGER CHECK (value_bool IN (0, 1) OR value_bool IS NULL),
    quality_code INTEGER NOT NULL CHECK (quality_code BETWEEN 0 AND 4),
    quality_detail TEXT,
    source_poll_id INTEGER,
    observed_at_ms INTEGER NOT NULL,
    changed_at_ms INTEGER NOT NULL,
    FOREIGN KEY (field_id) REFERENCES normalized_history_field_catalog(id),
    FOREIGN KEY (source_poll_id) REFERENCES polls(id)
);

CREATE TABLE IF NOT EXISTS mqtt_publish_state (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    target_key TEXT NOT NULL UNIQUE,
    target_type TEXT NOT NULL,
    payload_hash TEXT,
    last_published_at TEXT,
    last_error_at TEXT,
    last_error TEXT,
    settings_hash TEXT,
    catalog_hash TEXT,
    created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE IF NOT EXISTS mqtt_outbox (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    target_key TEXT NOT NULL UNIQUE,
    target_type TEXT NOT NULL,
    topic TEXT NOT NULL,
    payload TEXT NOT NULL,
    payload_hash TEXT NOT NULL,
    retained INTEGER NOT NULL CHECK (retained IN (0, 1)),
    qos INTEGER NOT NULL,
    priority INTEGER NOT NULL DEFAULT 100,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL,
    next_attempt_at TEXT,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    last_attempt_at TEXT,
    last_error_at TEXT,
    last_error TEXT,
    destination_key TEXT
);

CREATE INDEX IF NOT EXISTS idx_mqtt_outbox_due
ON mqtt_outbox(next_attempt_at, priority, updated_at);

CREATE TABLE IF NOT EXISTS telegram_outbox (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    dedupe_key TEXT NOT NULL UNIQUE,
    event_type TEXT NOT NULL,
    payload TEXT NOT NULL,
    created_at_ms INTEGER NOT NULL,
    next_attempt_at_ms INTEGER NOT NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    last_attempt_at_ms INTEGER,
    last_error TEXT,
    blocked INTEGER NOT NULL DEFAULT 0 CHECK (blocked IN (0, 1))
);

CREATE INDEX IF NOT EXISTS idx_telegram_outbox_due
ON telegram_outbox(blocked, next_attempt_at_ms, id);

CREATE TABLE IF NOT EXISTS telegram_runtime_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    state_json TEXT NOT NULL,
    updated_at_ms INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS mqtt_retry_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    failure_count INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TEXT,
    last_failure_at TEXT,
    last_success_at TEXT,
    last_error TEXT,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS influx_export_cursor (
    field_key TEXT PRIMARY KEY,
    last_exported_history_id INTEGER NOT NULL DEFAULT 0,
    last_success_at TEXT,
    last_error_at TEXT,
    last_error TEXT
);

CREATE TABLE IF NOT EXISTS influx_export_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    transport_wait_generation TEXT,
    status TEXT NOT NULL DEFAULT 'stopped',
    mode TEXT,
    pending_rows INTEGER NOT NULL DEFAULT 0,
    oldest_pending_at TEXT,
    next_retry_at TEXT,
    last_success_at TEXT,
    last_error_at TEXT,
    last_error TEXT,
    exported_rows_total INTEGER NOT NULL DEFAULT 0,
    updated_at TEXT
);

CREATE TABLE IF NOT EXISTS influx_export_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    ts TEXT NOT NULL,
    event_type TEXT NOT NULL,
    message TEXT,
    batch_count INTEGER,
    from_history_id INTEGER,
    to_history_id INTEGER
);

CREATE INDEX IF NOT EXISTS idx_vehicle_state_current_category
ON vehicle_state_current(category);

CREATE INDEX IF NOT EXISTS idx_vehicle_state_history_field_id
ON vehicle_state_history(field_id, id);

CREATE INDEX IF NOT EXISTS idx_polls_session_id
ON polls(session_id, id);

CREATE INDEX IF NOT EXISTS idx_ec_energy_consumption_start
ON ec_energy_consumption(start_timestamp);

CREATE TABLE IF NOT EXISTS raw_callback_batches (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    boot_id TEXT NOT NULL,
    helper_generation TEXT NOT NULL,
    stream INTEGER NOT NULL CHECK(stream IN (1, 2, 4)),
    epoch INTEGER NOT NULL,
    batch_sequence INTEGER NOT NULL,
    digest TEXT NOT NULL,
    acquisition TEXT NOT NULL CHECK(acquisition = 'callback'),
    delivery TEXT NOT NULL CHECK(delivery IN ('live', 'replay')),
    event_count INTEGER NOT NULL,
    first_event_sequence INTEGER NOT NULL,
    last_event_sequence INTEGER NOT NULL,
    imported_at_ms INTEGER NOT NULL,
    UNIQUE(boot_id, helper_generation, stream, epoch, batch_sequence)
);

CREATE TABLE IF NOT EXISTS raw_callback_events (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    batch_id INTEGER NOT NULL,
    boot_id TEXT NOT NULL,
    helper_generation TEXT NOT NULL,
    stream INTEGER NOT NULL CHECK(stream IN (1, 2, 4)),
    epoch INTEGER NOT NULL,
    event_sequence INTEGER NOT NULL,
    device INTEGER NOT NULL,
    fid INTEGER NOT NULL,
    native_type INTEGER NOT NULL,
    raw_bits INTEGER NOT NULL,
    raw_bytes BLOB,
    received_wall_ms INTEGER NOT NULL,
    received_elapsed_ms INTEGER NOT NULL,
    source_wall_ms INTEGER,
    quality TEXT NOT NULL,
    UNIQUE(boot_id, helper_generation, stream, epoch, event_sequence),
    UNIQUE(batch_id, event_sequence),
    FOREIGN KEY(batch_id) REFERENCES raw_callback_batches(id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS raw_callback_normalization_receipts (
    event_id INTEGER PRIMARY KEY,
    normalized_at_ms INTEGER NOT NULL,
    FOREIGN KEY(event_id) REFERENCES raw_callback_events(id) ON DELETE CASCADE
) WITHOUT ROWID;
