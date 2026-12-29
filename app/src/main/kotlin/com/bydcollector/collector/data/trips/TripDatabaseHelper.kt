package com.bydcollector.collector.data.trips

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/** Separate, app-private trip history and durable power-session state database. */
class TripDatabaseHelper(context: Context, databaseName: String = DATABASE_NAME) : SQLiteOpenHelper(
    context.applicationContext,
    databaseName,
    null,
    DATABASE_VERSION
) {
    init {
        com.bydcollector.collector.data.local.DurableSqlite.configure(this)
    }

    override fun getWritableDatabase(): SQLiteDatabase {
        check(!com.bydcollector.collector.BuildConfig.RUNTIME_CLIENT) { "UI cannot own Trips SQLite" }
        return super.getWritableDatabase()
    }

    override fun getReadableDatabase(): SQLiteDatabase {
        check(!com.bydcollector.collector.BuildConfig.RUNTIME_CLIENT) { "UI cannot own Trips SQLite" }
        return super.getReadableDatabase()
    }
    private val databasePath = context.applicationContext.getDatabasePath(databaseName)

    /** Resolves the file without opening SQLite; required while preparing a snapshot/candidate. */
    val databaseFile: File get() = databasePath
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        com.bydcollector.collector.data.local.DurableSqlite.configureConnection(db)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS trip_sessions (
                trip_id TEXT PRIMARY KEY NOT NULL,
                state TEXT NOT NULL CHECK (state IN ('open', 'closed')),
                started_at TEXT NOT NULL,
                ended_at TEXT,
                start_elapsed_ms INTEGER,
                end_elapsed_ms INTEGER,
                start_boot_id TEXT,
                end_boot_id TEXT,
                start_segment_id TEXT,
                end_segment_id TEXT,
                movement_observed INTEGER NOT NULL DEFAULT 0 CHECK (movement_observed IN (0, 1)),
                start_soc REAL,
                end_soc REAL,
                start_odometer_km REAL,
                last_odometer_km REAL,
                start_trip_energy_kwh REAL,
                last_trip_energy_kwh REAL,
                duration_ms INTEGER,
                distance_km REAL,
                energy_kwh REAL,
                average_consumption_kwh_per_100km REAL,
                discharged_kwh REAL,
                regenerated_kwh REAL,
                net_kwh REAL,
                energy_covered_ms INTEGER,
                energy_uncovered_ms INTEGER,
                energy_partial INTEGER CHECK (energy_partial IS NULL OR energy_partial IN (0, 1)),
                energy_observed_at TEXT,
                termination TEXT,
                quality TEXT NOT NULL DEFAULT 'ok',
                telegram_eligible INTEGER NOT NULL DEFAULT 0 CHECK (telegram_eligible IN (0, 1)),
                telegram_enqueued INTEGER NOT NULL DEFAULT 0 CHECK (telegram_enqueued IN (0, 1)),
                counter_coverage TEXT,
                energy_calculation_revision INTEGER NOT NULL DEFAULT 0 CHECK(energy_calculation_revision >= 0),
                compressor_kwh REAL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS route_points (
                trip_id TEXT NOT NULL,
                sequence INTEGER NOT NULL,
                kind TEXT NOT NULL CHECK (kind IN ('valid', 'gap')),
                observed_at TEXT NOT NULL,
                elapsed_ms INTEGER,
                receive_wall_time_ms INTEGER,
                boot_id TEXT,
                segment_id TEXT,
                latitude REAL,
                longitude REAL,
                accuracy_m REAL,
                speed_kmh REAL,
                instantaneous_consumption_kwh_per_100km REAL,
                altitude_m REAL,
                bearing_deg REAL,
                quality TEXT NOT NULL,
                is_first INTEGER NOT NULL DEFAULT 0 CHECK (is_first IN (0, 1)),
                is_final INTEGER NOT NULL DEFAULT 0 CHECK (is_final IN (0, 1)),
                CHECK ((kind = 'valid' AND latitude IS NOT NULL AND longitude IS NOT NULL AND latitude BETWEEN -90.0 AND 90.0 AND longitude BETWEEN -180.0 AND 180.0) OR (kind = 'gap' AND latitude IS NULL AND longitude IS NULL)),
                PRIMARY KEY (trip_id, sequence),
                FOREIGN KEY (trip_id) REFERENCES trip_sessions(trip_id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_trip_sessions_started_at ON trip_sessions(started_at DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_trip_sessions_state_movement ON trip_sessions(state, movement_observed, started_at DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_route_points_trip_order ON route_points(trip_id, sequence)")
        createRouteChunks(db)
        createEnergyRuntimeState(db)
        TripEnergyBoundaries.create(db)
        createEnergyQuarantine(db)
        createHistoricalEnergyBackfill(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_historical_energy_updated ON historical_energy_backfill(updated_at DESC)")
        createTripCompletions(db)
        createBusinessInputCursor(db)
        db.execSQL("CREATE TABLE IF NOT EXISTS business_page_handoff (singleton INTEGER PRIMARY KEY CHECK(singleton=1), page_key TEXT NOT NULL, payload TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        require(oldVersion <= DATABASE_VERSION) { "Trip database downgrade is unsupported" }
        if (oldVersion < 2) db.execSQL("ALTER TABLE route_points ADD COLUMN receive_wall_time_ms INTEGER")
        if (oldVersion < 3) createRouteChunks(db)
        if (oldVersion < 4) {
            db.execSQL("ALTER TABLE trip_sessions ADD COLUMN discharged_kwh REAL")
            db.execSQL("ALTER TABLE trip_sessions ADD COLUMN regenerated_kwh REAL")
            db.execSQL("ALTER TABLE trip_sessions ADD COLUMN net_kwh REAL")
            db.execSQL("ALTER TABLE trip_sessions ADD COLUMN energy_covered_ms INTEGER")
            db.execSQL("ALTER TABLE trip_sessions ADD COLUMN energy_uncovered_ms INTEGER")
            db.execSQL("ALTER TABLE trip_sessions ADD COLUMN energy_partial INTEGER CHECK (energy_partial IS NULL OR energy_partial IN (0, 1))")
            db.execSQL("ALTER TABLE trip_sessions ADD COLUMN energy_observed_at TEXT")
            createEnergyRuntimeState(db)
        }
        if (oldVersion < 5) createHistoricalEnergyBackfill(db)
        if (oldVersion in 5 until 6) {
            db.execSQL("ALTER TABLE historical_energy_backfill ADD COLUMN algorithm_version INTEGER NOT NULL DEFAULT 1")
        }
        if (oldVersion < 6) createTripCompletions(db)
        if (oldVersion < 7) createBusinessInputCursor(db)
        if (oldVersion < 9) db.execSQL("ALTER TABLE trip_sessions ADD COLUMN counter_coverage TEXT")
        if (oldVersion < 13) {
            val columns = db.rawQuery("PRAGMA table_info(trip_sessions)", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(1)) }
            }
            if ("energy_calculation_revision" !in columns) db.execSQL("ALTER TABLE trip_sessions ADD COLUMN energy_calculation_revision INTEGER NOT NULL DEFAULT 0 CHECK(energy_calculation_revision >= 0)")
            if ("compressor_kwh" !in columns) db.execSQL("ALTER TABLE trip_sessions ADD COLUMN compressor_kwh REAL")
        }
        onCreate(db)
        if (oldVersion < 11) {
            val columns = db.rawQuery("PRAGMA table_info(historical_energy_backfill)", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(1)) }
            }
            for (name in listOf("review_status", "previous_energy_json", "reviewed_energy_json")) {
                if (name !in columns) db.execSQL("ALTER TABLE historical_energy_backfill ADD COLUMN $name TEXT")
            }
        }
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Trip database downgrade $oldVersion->$newVersion is unsupported; archive first")
    }

    private fun createRouteChunks(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS route_chunks (
                trip_id TEXT NOT NULL,
                chunk_index INTEGER NOT NULL CHECK (chunk_index >= 0),
                first_sequence INTEGER NOT NULL CHECK (first_sequence >= 0),
                last_sequence INTEGER NOT NULL CHECK (last_sequence >= first_sequence),
                point_count INTEGER NOT NULL CHECK (point_count > 0),
                first_observed_at TEXT NOT NULL,
                last_observed_at TEXT NOT NULL,
                uncompressed_size INTEGER NOT NULL CHECK (uncompressed_size BETWEEN 1 AND 32768),
                compressed_size INTEGER NOT NULL CHECK (compressed_size BETWEEN 1 AND 65536),
                payload BLOB NOT NULL CHECK (length(payload) BETWEEN 1 AND 65536 AND length(payload) = compressed_size),
                PRIMARY KEY (trip_id, chunk_index),
                CHECK (last_sequence = first_sequence + point_count - 1),
                FOREIGN KEY (trip_id) REFERENCES trip_sessions(trip_id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    private fun createEnergyRuntimeState(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS energy_runtime_state (
                singleton_id INTEGER PRIMARY KEY NOT NULL CHECK (singleton_id = 1),
                state_json TEXT NOT NULL,
                pending_projection_json TEXT,
                updated_at TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    private fun createHistoricalEnergyBackfill(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS historical_energy_backfill (
                trip_id TEXT PRIMARY KEY NOT NULL,
                started_at TEXT NOT NULL,
                ended_at TEXT NOT NULL,
                source_identity TEXT NOT NULL,
                outcome TEXT NOT NULL CHECK (outcome IN ('complete', 'rejected')),
                reason TEXT NOT NULL,
                updated_at TEXT NOT NULL,
                algorithm_version INTEGER NOT NULL DEFAULT 2,
                review_status TEXT,
                previous_energy_json TEXT,
                reviewed_energy_json TEXT,
                FOREIGN KEY (trip_id) REFERENCES trip_sessions(trip_id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    private fun createEnergyQuarantine(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS energy_runtime_quarantine (
                identity TEXT PRIMARY KEY NOT NULL,
                state_json TEXT NOT NULL,
                pending_projection_json TEXT,
                updated_at TEXT NOT NULL,
                reason TEXT NOT NULL,
                quarantined_at TEXT NOT NULL
            )
        """.trimIndent())
    }

    private fun createTripCompletions(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS trip_completion_state (
                singleton_id INTEGER PRIMARY KEY NOT NULL CHECK (singleton_id = 1),
                high_water_sequence INTEGER NOT NULL CHECK (high_water_sequence >= 0)
            )
            """.trimIndent()
        )
        db.execSQL(
            "INSERT OR IGNORE INTO trip_completion_state(singleton_id, high_water_sequence) VALUES(1, 0)"
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS trip_completion_outbox (
                sequence INTEGER PRIMARY KEY NOT NULL CHECK (sequence > 0),
                identity TEXT NOT NULL UNIQUE CHECK (length(identity) BETWEEN 1 AND 512),
                observed_at TEXT NOT NULL CHECK (length(observed_at) BETWEEN 1 AND 128),
                payload TEXT NOT NULL CHECK (length(payload) BETWEEN 1 AND 262144)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_trip_completion_outbox_fifo ON trip_completion_outbox(sequence)")
    }

    private fun createBusinessInputCursor(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS trip_business_input_cursor (
                singleton_id INTEGER PRIMARY KEY NOT NULL CHECK (singleton_id = 1),
                journal_generation TEXT NOT NULL CHECK (length(journal_generation) BETWEEN 1 AND 512),
                input_id INTEGER NOT NULL CHECK (input_id > 0),
                source_identity TEXT NOT NULL CHECK (length(source_identity) BETWEEN 1 AND 512),
                prior_completion_watermark INTEGER NOT NULL CHECK (prior_completion_watermark >= 0),
                completion_watermark INTEGER NOT NULL CHECK (completion_watermark >= prior_completion_watermark),
                power_session_id TEXT CHECK (power_session_id IS NULL OR length(power_session_id) BETWEEN 1 AND 520)
            )
            """.trimIndent()
        )
    }

    companion object {
        const val DATABASE_NAME = "bydcollector_trips.db"
        const val DATABASE_VERSION = 13
    }
}
