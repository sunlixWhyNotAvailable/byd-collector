package com.bydcollector.collector.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.bydcollector.collector.diagnostics.OperationalEventJournal
import com.bydcollector.collector.direct.CollectorHelperProtocol

/** APP-owned durable inputs; its lifecycle never follows a recording session. */
internal object BusinessRuntimeStorage {
    const val DATABASE_NAME = "bydcollector_business.db"

    fun legacyReplayComplete(store: TelemetryStore): Boolean = store.businessDatabase().rawQuery(
        "SELECT 1 FROM business_legacy_replay WHERE singleton=1", null).use { it.moveToFirst() }

    fun completeLegacyReplay(store: TelemetryStore) {
        store.businessDatabase().execSQL("INSERT OR IGNORE INTO business_legacy_replay VALUES(1, ?)",
            arrayOf(System.currentTimeMillis()))
    }

    // A replacement owner may fail partway through migration. Invalidate the old proof first.
    fun invalidateMainHandoff(main: TelemetryStore) {
        val db = main.businessDatabase()
        if (db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='main_business_handoff'", null)
                .use { it.moveToFirst() }) db.execSQL("DELETE FROM main_business_handoff")
    }

    // Main may run without BUSINESS only after both migration barriers committed for this Main.
    // A readable owner always supersedes any previously witnessed handoff.
    fun confirmMainHandoff(main: TelemetryStore, business: TelemetryStore?): Boolean {
        val db = main.businessDatabase()
        db.execSQL("""CREATE TABLE IF NOT EXISTS main_business_handoff (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1), main_generation TEXT NOT NULL,
            owner_generation TEXT NOT NULL, cutover_ms INTEGER NOT NULL)""")
        val generation = main.businessInputGeneration()
        if (business != null) {
            val cutover = business.businessDatabase().rawQuery("""SELECT completed_at_ms
                FROM business_runtime_cutover WHERE singleton=1 AND EXISTS
                (SELECT 1 FROM business_legacy_replay WHERE singleton=1)""", null).use {
                if (it.moveToFirst()) it.getLong(0) else null
            }
            if (cutover == null) {
                db.execSQL("DELETE FROM main_business_handoff")
                return false
            }
            db.execSQL("INSERT OR REPLACE INTO main_business_handoff VALUES(1,?,?,?)",
                arrayOf(generation, business.businessInputGeneration(), cutover))
        }
        val confirmed = db.rawQuery("""SELECT 1 FROM main_business_handoff
            WHERE main_generation=? AND owner_generation<>'' AND cutover_ms>0""", arrayOf(generation))
            .use { it.moveToFirst() }
        if (confirmed) main.useExternalBusinessOwner()
        return confirmed
    }

    fun open(context: Context, journal: OperationalEventJournal, migrateFromMain: (SQLiteDatabase) -> Unit): TelemetryStore {
        val result = TelemetryStore(context, TelemetryDatabaseHelper(context, DATABASE_NAME),
            operationalEventJournal = journal, businessSourceStream = CollectorHelperProtocol.STREAM_BUSINESS)
        try {
            val db = result.businessDatabase()
            prepareMarkers(db)
            if (!cutoverComplete(db)) migrateFromMain(db)
            check(cutoverComplete(db)) { "Independent BUSINESS migration did not commit" }
            result.businessTelegram.prepare()
            result.mainBusinessProjections.prepare()
            BusinessRetention.prepare(db)
            result.ensureCatalogImported()
            result.ensureNormalizedCatalogImported()
            return result
        } catch (error: Throwable) {
            try { result.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
    }

    private fun cutoverComplete(db: SQLiteDatabase) =
        db.rawQuery("SELECT 1 FROM business_runtime_cutover WHERE singleton=1", null).use { it.moveToFirst() }

    private fun prepareMarkers(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS business_legacy_replay (singleton INTEGER PRIMARY KEY CHECK(singleton=1), completed_at_ms INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS business_runtime_cutover (singleton INTEGER PRIMARY KEY CHECK(singleton=1), source_path TEXT NOT NULL, completed_at_ms INTEGER NOT NULL)")
    }

    /** Source remains untouched. Marker and copied evidence commit in the same destination transaction. */
    internal fun migrate(db: SQLiteDatabase, sourcePath: String) {
        prepareMarkers(db)
        if (cutoverComplete(db)) return
        val volume = java.io.File(db.path).parentFile ?: error("BUSINESS migration volume unavailable")
        val available = volume.usableSpace
        val minimum = minOf(java.io.File(sourcePath).length(), 16L * 1024 * 1024)
        check(available > minimum) { "BUSINESS migration lacks working space: available=$available minimum=$minimum" }
        db.execSQL("ATTACH DATABASE ? AS legacy_business", arrayOf(sourcePath))
        var failure: Throwable? = null
        try {
            db.beginTransaction()
            try {
                val sourceTables = db.rawQuery("SELECT name FROM legacy_business.sqlite_master WHERE type='table'", null)
                    .use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
                val pollIds = "SELECT poll_id FROM legacy_business.business_input_journal WHERE poll_id IS NOT NULL"
                val predicates = linkedMapOf(
                    "catalog_versions" to "1", "parameter_catalog" to "1", "collection_sessions" to "1",
                    "decoded_value_dictionary" to "1",
                    "polls" to "id IN ($pollIds)",
                    "poll_values" to "poll_id IN ($pollIds)",
                    "telemetry_worker_imports" to "poll_id IN ($pollIds)",
                    "poll_callback_sources" to "poll_id IN ($pollIds)",
                    "poll_get_lineage" to "poll_id IN ($pollIds)",
                    "raw_callback_batches" to "id IN (SELECT batch_id FROM legacy_business.raw_callback_events WHERE id IN (SELECT raw_ref_id FROM legacy_business.business_input_journal WHERE input_kind='callback') UNION SELECT batch_id FROM legacy_business.raw_callback_boundaries WHERE id IN (SELECT raw_ref_id FROM legacy_business.business_input_journal WHERE input_kind='continuity'))",
                    "raw_callback_events" to "batch_id IN (SELECT id FROM raw_callback_batches)",
                    "raw_callback_boundaries" to "batch_id IN (SELECT id FROM raw_callback_batches)",
                    "raw_callback_normalization_receipts" to "event_id IN (SELECT id FROM raw_callback_events)",
                    "normalized_field_catalog" to "1", "normalized_history_field_catalog" to "1",
                    "vehicle_state_current" to "1", "normalized_source_inputs" to "1",
                    "business_input_meta" to "1", "business_input_journal" to "1",
                    "business_input_receipts" to "1", "business_input_timer_proofs" to "1",
                    "business_input_source_checkpoints" to "1", "business_input_source_seed" to "1",
                    "business_input_source_continuity" to "1", "energy_deferred_receipts" to "1"
                )
                for ((table, predicate) in predicates) {
                    if (table !in sourceTables) continue
                    // Historical poll_values is a wide catalog-dependent table.
                    val columns = db.rawQuery("PRAGMA legacy_business.table_info(\"$table\")", null).use { c ->
                        buildList { while (c.moveToNext()) add(c.getString(1) to c.getString(2)) }
                    }
                    val targetColumns = db.rawQuery("PRAGMA table_info(\"$table\")", null).use { c ->
                        buildSet { while (c.moveToNext()) add(c.getString(1)) }
                    }
                    for ((column, type) in columns) if (column !in targetColumns) {
                        require(table == "poll_values") { "Unexpected business migration column: $table.$column" }
                        db.execSQL("ALTER TABLE \"$table\" ADD COLUMN \"$column\" $type")
                    }
                    val names = columns.joinToString(",") { "\"${it.first}\"" }
                    db.execSQL("DELETE FROM \"$table\"")
                    db.execSQL("INSERT INTO \"$table\"($names) SELECT $names FROM legacy_business.\"$table\" WHERE $predicate")
                }
                check(!db.rawQuery("PRAGMA foreign_key_check", null).use { it.moveToFirst() }) {
                    "Business input migration failed foreign-key verification"
                }
                db.execSQL("INSERT INTO business_runtime_cutover VALUES(1, ?, ?)", arrayOf(sourcePath, System.currentTimeMillis()))
                db.setTransactionSuccessful()
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                try { db.endTransaction() } catch (cleanup: Throwable) {
                    failure?.addSuppressed(cleanup) ?: throw cleanup
                }
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try { db.execSQL("DETACH DATABASE legacy_business") } catch (cleanup: Throwable) {
                failure?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }
}
