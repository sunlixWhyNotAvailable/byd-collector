package com.bydcollector.collector.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.bydcollector.collector.BuildConfig
import com.bydcollector.collector.data.callback.CallbackRawSchema
import com.bydcollector.collector.data.input.BusinessInputSchema

//creates and upgrades the app-private sqlite database without dropping user telemetry on normal upgrades
class TelemetryDatabaseHelper(
    private val appContext: Context,
    databaseName: String = DATABASE_NAME,
    private val unavailable: Throwable? = null
) : SQLiteOpenHelper(appContext, databaseName, null, DATABASE_VERSION) {

    override fun getWritableDatabase(): SQLiteDatabase {
        check(!BuildConfig.RUNTIME_CLIENT) { "UI cannot own telemetry SQLite" }
        unavailable?.let { throw IllegalStateException("Storage unavailable: $databaseName", it) }
        return super.getWritableDatabase()
    }

    override fun getReadableDatabase(): SQLiteDatabase {
        check(!BuildConfig.RUNTIME_CLIENT) { "UI cannot own telemetry SQLite" }
        unavailable?.let { throw IllegalStateException("Storage unavailable: $databaseName", it) }
        return super.getReadableDatabase()
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        executeSqlAsset(db, COMPACT_SCHEMA_ASSET)
        CallbackRawSchema.create(db)
        GbBatteryPage.createSchema(db)
        createPollGetLineage(db)
        BusinessInputSchema.create(db)
        createCollectorEvents(db)
        createDeferredEnergyReceipts(db)
        ensurePublicationPermissions(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        //legacy databases stay writable until the archive cutover creates a fresh compact database
        val compactV2 = isCompactV2(db)
        executeSqlAsset(db, if (compactV2) COMPACT_SCHEMA_ASSET else LEGACY_SCHEMA_ASSET)
        CallbackRawSchema.create(db)
        GbBatteryPage.createSchema(db)
        createPollGetLineage(db)
        if (oldVersion < 17) BusinessInputSchema.migrateToV17(db)
        BusinessInputSchema.create(db)
        createCollectorEvents(db)
        createDeferredEnergyReceipts(db)
        if (!compactV2) ensureLegacySchemaCompatibility(db)
        if (oldVersion < 20) BusinessInputSchema.migrateToV20(db)
        //The compact schema asset is CREATE IF NOT EXISTS, so it cannot add this
        //column to an existing compact database. Keep the additive migration shared.
        ensureColumns(db, "mqtt_outbox", mapOf("destination_key" to "TEXT"))
        ensurePublicationPermissions(db)
        ensureColumns(db, "normalized_source_inputs", mapOf("source_epoch" to "INTEGER"))
        ensureColumns(db, "poll_callback_sources", mapOf("source_epoch" to "INTEGER"))
        ensureNormalizedQualityDetails(db)
        ensureColumns(db, "influx_export_state", mapOf("transport_wait_generation" to "TEXT"))
        if (oldVersion < 17) BusinessInputSchema.seedExistingSourceCheckpoint(db)
    }

    private fun ensurePublicationPermissions(db: SQLiteDatabase) {
        ensureColumns(db, "mqtt_outbox", mapOf("category_key" to "TEXT",
            "permission_revision" to "INTEGER NOT NULL DEFAULT 0", "hold_reason" to "TEXT"))
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Telemetry database downgrade $oldVersion->$newVersion is not supported; archive before opening older code")
    }

    private fun executeSqlAsset(db: SQLiteDatabase, assetName: String) {
        val sql = appContext.assets.open(assetName).bufferedReader(Charsets.UTF_8).use { it.readText() }
        splitStatements(sql).forEach { statement ->
            if (statement.isNotBlank()) db.execSQL(statement)
        }
    }

    private fun splitStatements(sql: String): List<String> {
        val statements = mutableListOf<String>()
        val current = StringBuilder()
        sql.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (!trimmed.startsWith("--")) {
                current.appendLine(line)
                if (trimmed.endsWith(";")) {
                    statements += current.toString()
                    current.setLength(0)
                }
            }
        }
        if (current.isNotBlank()) statements += current.toString()
        return statements
    }

    private fun createCollectorEvents(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS collector_events (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ts TEXT NOT NULL,
                category TEXT NOT NULL,
                message TEXT NOT NULL,
                detail TEXT,
                created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_collector_events_ts
                ON collector_events(ts)
            """.trimIndent()
        )
    }

    fun storageFormatVersion(db: SQLiteDatabase = readableDatabase): Int {
        if (!tableExists(db, "storage_meta")) return LEGACY_STORAGE_FORMAT
        db.rawQuery(
            "SELECT format_version FROM storage_meta WHERE schema_family = ? LIMIT 1",
            arrayOf(SCHEMA_FAMILY)
        ).use { cursor ->
            check(cursor.moveToFirst()) { "Compact storage marker is missing" }
            return cursor.getInt(0)
        }
    }

    private fun createDeferredEnergyReceipts(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS energy_deferred_receipts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                source_identity TEXT NOT NULL UNIQUE,
                observed_at TEXT NOT NULL,
                boot_id TEXT NOT NULL,
                elapsed_ms INTEGER NOT NULL,
                voltage REAL,
                current_a REAL,
                power_on INTEGER,
                gun_disconnected INTEGER,
                external_charging INTEGER,
                retry_count INTEGER NOT NULL DEFAULT 0,
                next_retry_at_ms INTEGER NOT NULL DEFAULT 0,
                last_error TEXT,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createPollGetLineage(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS poll_get_lineage (
                poll_id INTEGER NOT NULL,
                source_key TEXT NOT NULL,
                helper_boot_id TEXT NOT NULL,
                helper_generation TEXT NOT NULL,
                stream INTEGER NOT NULL CHECK(stream IN (1, 2)),
                source_epoch INTEGER NOT NULL CHECK(source_epoch >= 0),
                read_identity TEXT NOT NULL,
                record_sequence INTEGER NOT NULL CHECK(record_sequence >= 0),
                device INTEGER NOT NULL,
                fid INTEGER NOT NULL,
                tx INTEGER NOT NULL CHECK(tx IN (5, 7)),
                started_wall_ms INTEGER NOT NULL CHECK(started_wall_ms >= 0),
                started_elapsed_ms INTEGER NOT NULL CHECK(started_elapsed_ms >= 0),
                completed_wall_ms INTEGER NOT NULL CHECK(completed_wall_ms >= 0),
                completed_elapsed_ms INTEGER NOT NULL CHECK(completed_elapsed_ms >= started_elapsed_ms),
                callback_watermark_start INTEGER NOT NULL CHECK(callback_watermark_start >= -1),
                callback_watermark_end INTEGER NOT NULL CHECK(callback_watermark_end >= -1),
                superseded_by_callback INTEGER NOT NULL CHECK(superseded_by_callback IN (0, 1)),
                PRIMARY KEY(poll_id, source_key),
                UNIQUE(read_identity, record_sequence, source_key),
                FOREIGN KEY(poll_id) REFERENCES polls(id) ON DELETE CASCADE
            ) WITHOUT ROWID
            """.trimIndent()
        )
    }

    private fun ensureNormalizedQualityDetails(db: SQLiteDatabase) {
        // Additive metadata avoids rewriting historical telemetry just to describe partial coverage.
        listOf("vehicle_state_current", "vehicle_state_history").forEach { table ->
            ensureColumns(db, table, mapOf("quality_detail" to "TEXT"))
        }
    }

    fun isCompactV2(): Boolean = isCompactV2(readableDatabase)

    private fun ensureLegacySchemaCompatibility(db: SQLiteDatabase) {
        //keeps migrations idempotent because users often install debug builds over several intermediate versions
        ensureColumns(
            db = db,
            tableName = "catalog_versions",
            columns = mapOf(
                "version" to "TEXT",
                "seed_file" to "TEXT",
                "imported_at" to "TEXT",
                "notes" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "parameter_catalog",
            columns = mapOf(
                "catalog_version_id" to "INTEGER",
                "source_id" to "TEXT",
                "key" to "TEXT",
                "name" to "TEXT",
                "group_name" to "TEXT",
                "include_desc" to "INTEGER NOT NULL DEFAULT 1",
                "note" to "TEXT",
                "created_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "collection_sessions",
            columns = mapOf(
                "catalog_version_id" to "INTEGER",
                "session_type" to "TEXT",
                "source_file" to "TEXT",
                "source_folder" to "TEXT",
                "scenario_hint" to "TEXT",
                "started_at" to "TEXT",
                "ended_at" to "TEXT",
                "di_plus_version" to "TEXT",
                "vehicle_model" to "TEXT",
                "import_quality" to "TEXT",
                "created_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "polls",
            columns = mapOf(
                "session_id" to "INTEGER",
                "ts" to "TEXT",
                "ok" to "INTEGER",
                "elapsed_ms" to "INTEGER",
                "request_count" to "INTEGER",
                "errors" to "TEXT",
                "error_category" to "TEXT",
                "error_message" to "TEXT",
                "requested_parameter_count" to "INTEGER",
                "received_parameter_count" to "INTEGER",
                "missing_parameter_count" to "INTEGER",
                "raw_response_body" to "TEXT",
                "import_quality" to "TEXT",
                "created_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "poll_values",
            columns = mapOf(
                "poll_id" to "INTEGER",
                "created_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "vehicle_snapshots",
            columns = mapOf(
                "session_id" to "INTEGER",
                "poll_id" to "INTEGER",
                "ts" to "TEXT",
                "snapshot_json" to "TEXT",
                "data_quality" to "TEXT",
                "created_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "parameter_observations",
            columns = mapOf(
                "parameter_id" to "INTEGER",
                "catalog_version_id" to "INTEGER",
                "session_id" to "INTEGER",
                "di_plus_version" to "TEXT",
                "raw_status" to "TEXT NOT NULL DEFAULT 'unknown'",
                "desc_status" to "TEXT",
                "notes" to "TEXT",
                "observed_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "ec_import_runs",
            columns = mapOf(
                "session_id" to "INTEGER",
                "ts" to "TEXT",
                "source_path" to "TEXT",
                "ok" to "INTEGER NOT NULL DEFAULT 0",
                "source_row_count" to "INTEGER NOT NULL DEFAULT 0",
                "source_max_id" to "INTEGER",
                "inserted_count" to "INTEGER NOT NULL DEFAULT 0",
                "updated_count" to "INTEGER NOT NULL DEFAULT 0",
                "error_category" to "TEXT",
                "error_message" to "TEXT",
                "created_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "ec_energy_consumption",
            columns = mapOf(
                "source_id" to "INTEGER",
                "month" to "TEXT",
                "date" to "TEXT",
                "start_timestamp" to "INTEGER",
                "end_timestamp" to "INTEGER",
                "is_deleted" to "INTEGER",
                "duration" to "INTEGER",
                "trip" to "REAL",
                "electricity" to "REAL",
                "fuel" to "REAL",
                "source_path" to "TEXT",
                "first_seen_session_id" to "INTEGER",
                "last_seen_session_id" to "INTEGER",
                "first_seen_at" to "TEXT",
                "last_seen_at" to "TEXT",
                "updated_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "normalized_field_catalog",
            columns = mapOf(
                "field_key" to "TEXT",
                "category" to "TEXT",
                "value_type" to "TEXT",
                "unit" to "TEXT",
                "display_name" to "TEXT",
                "device_class" to "TEXT",
                "state_class" to "TEXT",
                "entity_platform" to "TEXT",
                "source_keys" to "TEXT",
                "normalizer_id" to "TEXT",
                "stale_after_ms" to "INTEGER NOT NULL DEFAULT 30000",
                "mqtt_default_enabled" to "INTEGER NOT NULL DEFAULT 1",
                "catalog_version" to "TEXT",
                "created_at" to "TEXT",
                "updated_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "vehicle_state_current",
            columns = mapOf(
                "field_key" to "TEXT",
                "category" to "TEXT",
                "value_type" to "TEXT",
                "value_text" to "TEXT",
                "value_number" to "REAL",
                "value_bool" to "INTEGER",
                "quality" to "TEXT",
                "unit" to "TEXT",
                "source_poll_id" to "INTEGER",
                "source_keys" to "TEXT",
                "observed_at" to "TEXT",
                "changed_at" to "TEXT",
                "updated_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "vehicle_state_history",
            columns = mapOf(
                "field_key" to "TEXT",
                "category" to "TEXT",
                "value_type" to "TEXT",
                "value_text" to "TEXT",
                "value_number" to "REAL",
                "value_bool" to "INTEGER",
                "quality" to "TEXT",
                "unit" to "TEXT",
                "source_poll_id" to "INTEGER",
                "source_keys" to "TEXT",
                "observed_at" to "TEXT",
                "changed_at" to "TEXT",
                "created_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "mqtt_publish_state",
            columns = mapOf(
                "target_key" to "TEXT",
                "target_type" to "TEXT",
                "payload_hash" to "TEXT",
                "last_published_at" to "TEXT",
                "last_error_at" to "TEXT",
                "last_error" to "TEXT",
                "settings_hash" to "TEXT",
                "catalog_hash" to "TEXT",
                "created_at" to "TEXT",
                "updated_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "mqtt_outbox",
            columns = mapOf(
                "target_key" to "TEXT",
                "target_type" to "TEXT",
                "topic" to "TEXT",
                "payload" to "TEXT",
                "payload_hash" to "TEXT",
                "retained" to "INTEGER NOT NULL DEFAULT 1",
                "qos" to "INTEGER NOT NULL DEFAULT 1",
                "priority" to "INTEGER NOT NULL DEFAULT 100",
                "created_at" to "TEXT",
                "updated_at" to "TEXT",
                "next_attempt_at" to "TEXT",
                "attempt_count" to "INTEGER NOT NULL DEFAULT 0",
                "last_attempt_at" to "TEXT",
                "last_error_at" to "TEXT",
                "last_error" to "TEXT",
                "destination_key" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "mqtt_retry_state",
            columns = mapOf(
                "failure_count" to "INTEGER NOT NULL DEFAULT 0",
                "next_attempt_at" to "TEXT",
                "last_failure_at" to "TEXT",
                "last_success_at" to "TEXT",
                "last_error" to "TEXT",
                "updated_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "influx_export_cursor",
            columns = mapOf(
                "field_key" to "TEXT",
                "last_exported_history_id" to "INTEGER NOT NULL DEFAULT 0",
                "last_success_at" to "TEXT",
                "last_error_at" to "TEXT",
                "last_error" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "influx_export_state",
            columns = mapOf(
                "status" to "TEXT NOT NULL DEFAULT 'stopped'",
                "mode" to "TEXT",
                "pending_rows" to "INTEGER NOT NULL DEFAULT 0",
                "oldest_pending_at" to "TEXT",
                "next_retry_at" to "TEXT",
                "last_success_at" to "TEXT",
                "last_error_at" to "TEXT",
                "last_error" to "TEXT",
                "exported_rows_total" to "INTEGER NOT NULL DEFAULT 0",
                "updated_at" to "TEXT"
            )
        )
        ensureColumns(
            db = db,
            tableName = "influx_export_events",
            columns = mapOf(
                "ts" to "TEXT",
                "event_type" to "TEXT",
                "message" to "TEXT",
                "batch_count" to "INTEGER",
                "from_history_id" to "INTEGER",
                "to_history_id" to "INTEGER"
            )
        )
    }

    private fun ensureColumns(
        db: SQLiteDatabase,
        tableName: String,
        columns: Map<String, String>
    ) {
        if (!tableExists(db, tableName)) return
        val existingColumns = tableColumns(db, tableName)
        columns.forEach { (columnName, definition) ->
            if (!existingColumns.contains(columnName)) {
                addColumnIfMissing(db, tableName, columnName, definition)
            }
        }
    }

    private fun addColumnIfMissing(
        db: SQLiteDatabase,
        tableName: String,
        columnName: String,
        definition: String
    ) {
        //sqlite supports adding nullable/defaulted columns in place, which preserves existing telemetry rows
        db.execSQL("ALTER TABLE $tableName ADD COLUMN $columnName $definition")
    }

    private fun tableExists(db: SQLiteDatabase, tableName: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ? LIMIT 1",
            arrayOf(tableName)
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun tableColumns(db: SQLiteDatabase, tableName: String): Set<String> {
        db.rawQuery("PRAGMA table_info($tableName)", emptyArray()).use { cursor ->
            return buildSet {
                while (cursor.moveToNext()) add(cursor.getString(1))
            }
        }
    }

    companion object {
        val DATABASE_NAME: String = BuildConfig.COLLECTOR_DATABASE_NAME
        const val DATABASE_VERSION = 23
        const val LEGACY_SCHEMA_ASSET = "schema.sql"
        const val COMPACT_SCHEMA_ASSET = "schema_v2.sql"
        const val LEGACY_STORAGE_FORMAT = 1
        const val SCHEMA_FAMILY = "main_telemetry"
        const val FORMAT_VERSION = 2

        fun isCompactV2(db: SQLiteDatabase): Boolean = runCatching {
            db.rawQuery(
                "SELECT format_version FROM storage_meta WHERE schema_family = ? LIMIT 1",
                arrayOf(SCHEMA_FAMILY)
            ).use { cursor ->
                cursor.moveToFirst() && cursor.getInt(0) == FORMAT_VERSION
            }
        }.getOrDefault(false)
    }
}
