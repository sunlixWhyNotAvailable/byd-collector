package com.bydcollector.collector.data.local

import android.database.sqlite.SQLiteDatabase
import com.bydcollector.collector.data.direct.DirectFidRegistry
import com.bydcollector.collector.data.direct.DirectValueDecoders
import com.bydcollector.collector.data.input.BusinessInputCheckpointKeys
import com.bydcollector.collector.data.normalized.usableNormalizedCallbackQuality
import com.bydcollector.collector.direct.TelemetryCallbackBatch
import java.io.File

/** BUSINESS only. The replay floor and both seeds move together, before any physical reclamation. */
internal object BusinessRetention {
    const val TTL = 48L * 60 * 60 * 1000
    private const val PAGE = 512L
    private const val SNAPSHOT_INTERVAL = 10 * 60_000L
    private val scalarFields by lazy {
        DirectFidRegistry.entries.filter { it.key in BusinessInputCheckpointKeys.ALL }
            .groupBy { Triple(it.dev, it.fid, it.tx) }.mapValues { it.value.singleOrNull() }
    }
    private val snapshots = mapOf(
        "business_input_source_checkpoints" to "business_input_source_seed",
        "business_input_source_continuity" to "business_continuity_seed"
    )

    fun prepare(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS business_retention(id INTEGER PRIMARY KEY CHECK(id=1), scanned INTEGER NOT NULL, removed INTEGER NOT NULL)")
        db.execSQL("INSERT OR IGNORE INTO business_retention VALUES(1,0,0)")
        db.execSQL("CREATE TABLE IF NOT EXISTS business_cuts(frontier INTEGER PRIMARY KEY, completed INTEGER NOT NULL)")
        db.execSQL("""CREATE TABLE IF NOT EXISTS business_telegram_history(
            after_id INTEGER PRIMARY KEY, through_id INTEGER NOT NULL)""")
        snapshots.forEach { (source, _) ->
            db.execSQL("CREATE TABLE IF NOT EXISTS cut_$source AS SELECT 0 AS frontier, * FROM $source WHERE 0")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_cut_$source ON cut_$source(frontier)")
        }
        db.execSQL("""CREATE TABLE IF NOT EXISTS business_usage(
            id INTEGER PRIMARY KEY, at_ms INTEGER, mode TEXT, db_bytes INTEGER, wal_bytes INTEGER,
            used_bytes INTEGER, free_pages INTEGER, completed INTEGER, dependency TEXT)""")
    }

    private fun SQLiteDatabase.scalar(sql: String): Long =
        rawQuery(sql, null).use { check(it.moveToFirst()); it.getLong(0) }

    fun sample(db: SQLiteDatabase, now: Long, mode: String, dependency: String?) {
        val previous = db.scalar("SELECT COALESCE((SELECT at_ms FROM business_usage ORDER BY id DESC LIMIT 1),0)")
        if (now - previous in 0 until 300_000L && db.rawQuery(
                "SELECT mode FROM business_usage ORDER BY id DESC LIMIT 1", null
            ).use { it.moveToFirst() && it.getString(0) == mode }) return
        val free = db.scalar("PRAGMA freelist_count")
        val used = (db.scalar("PRAGMA page_count") - free) * db.scalar("PRAGMA page_size")
        db.execSQL("""INSERT INTO business_usage(at_ms,mode,db_bytes,wal_bytes,used_bytes,free_pages,completed,dependency)
            SELECT ?,?,?,?,?,?,completed_input_id,? FROM business_input_meta""",
            arrayOf(now, mode, File(db.path).length(), File(db.path + "-wal").length(), used, free, dependency))
        db.execSQL("DELETE FROM business_usage WHERE id <= (SELECT MAX(id) FROM business_usage)-768")
    }

    // Archived projections already contain the complete payload. They remain in BUSINESS for diagnosis.
    fun hasBlockingProjection(db: SQLiteDatabase, archived: Set<String>): Boolean =
        db.rawQuery("SELECT DISTINCT destination_generation FROM business_main_projections", null).use { cursor ->
            while (cursor.moveToNext()) if (cursor.getString(0) !in archived) return@use true
            false
        }

    // Initial detector recovery reads the history preceding a page. Keep its original replay
    // floor and both seeds even when the normal 48-hour frontier moves beyond that page.
    private fun protectTelegramHistory(db: SQLiteDatabase, floor: Long) {
        val through = db.scalar("""SELECT COALESCE(MAX(last_input),0) FROM business_telegram_pages
            WHERE activation IS NOT NULL""")
        if (through <= floor || through <= db.scalar(
                "SELECT COALESCE(MAX(through_id),0) FROM business_telegram_history")) return
        db.execSQL("INSERT INTO business_telegram_history VALUES(?,?)", arrayOf(floor, through))
        // Non-negative frontiers belong to regular snapshots. Zero is a valid initial floor.
        for ((source, seed) in snapshots) {
            db.execSQL("INSERT INTO cut_$source SELECT ${-floor - 1},* FROM $seed")
        }
    }

    private fun releaseAcknowledgedHistory(db: SQLiteDatabase) {
        val released = db.rawQuery("""SELECT after_id FROM business_telegram_history h
            WHERE NOT EXISTS (SELECT 1 FROM business_telegram_pages p WHERE p.activation IS NOT NULL
                AND p.first_input>h.after_id AND p.first_input<=h.through_id) ORDER BY after_id LIMIT 1""", null)
            .use { if (it.moveToFirst()) it.getLong(0) else return }
        // Revisit skipped rows through the same bounded, receipt-checked sweep.
        db.execSQL("UPDATE business_retention SET scanned=MIN(scanned,$released)")
        snapshots.keys.forEach { db.execSQL("DELETE FROM cut_$it WHERE frontier=${-released - 1}") }
        db.execSQL("DELETE FROM business_telegram_history WHERE after_id=$released")
    }

    /** Only called at a closed, fully consumed frontier with exclusive access to history. */
    fun advance(db: SQLiteDatabase, now: Long, isolatedInputs: List<LongRange> = emptyList(),
                archived: Set<String> = emptySet(), telegramDisabled: Boolean = false): Long {
        db.beginTransactionNonExclusive()
        var primary: Throwable? = null
        try {
            val result = step(db, now, isolatedInputs, archived, telegramDisabled)
            db.setTransactionSuccessful()
            return result
        } catch (error: Throwable) {
            primary = error
            throw error
        } finally {
            try { db.endTransaction() } catch (cleanup: Throwable) { primary?.addSuppressed(cleanup) ?: throw cleanup }
        }
    }

    private fun step(db: SQLiteDatabase, now: Long, isolatedInputs: List<LongRange>, archived: Set<String>,
                     telegramDisabled: Boolean): Long {
        check(db.scalar("SELECT COUNT(*) FROM business_legacy_replay") == 1L)
        val completed = db.scalar("SELECT completed_input_id FROM business_input_meta")
        if (completed <= 0) return TTL
        if (db.scalar("SELECT EXISTS(SELECT 1 FROM business_input_journal WHERE id>$completed)") != 0L ||
            (!telegramDisabled && db.scalar("SELECT EXISTS(SELECT 1 FROM business_telegram_pages WHERE activation IS NOT NULL)") != 0L) ||
            hasBlockingProjection(db, archived)) return 60_000L

        releaseAcknowledgedHistory(db)
        var floor = db.scalar("SELECT retired_input_id FROM business_input_meta")
        val scanned = db.scalar("SELECT scanned FROM business_retention")
        check(scanned <= floor && floor <= completed)
        if (scanned == floor) {
            val latest = db.scalar("SELECT COALESCE(MAX(frontier),$floor) FROM business_cuts")
            val lastCut = db.scalar("SELECT COALESCE(MAX(completed),0) FROM business_cuts")
            if (completed > latest) {
                val last = db.scalar("SELECT completed_at_ms FROM business_input_receipts WHERE input_id=$completed")
                if (lastCut > 0 && last - lastCut in 0 until SNAPSHOT_INTERVAL && now - last < SNAPSHOT_INTERVAL) {
                    // An idle tail also gets a checkpoint if no callback arrives later.
                    if (now - lastCut < TTL) return minOf(SNAPSHOT_INTERVAL, (lastCut + TTL - now).coerceAtLeast(1L))
                } else {
                    check(last > 0)
                    db.execSQL("INSERT INTO business_cuts VALUES(?,?)", arrayOf(completed, maxOf(last, lastCut)))
                    snapshots.keys.forEach { table -> db.execSQL("INSERT INTO cut_$table SELECT $completed,* FROM $table") }
                }
            }
            val cutoff = now - TTL
            val eligible = db.scalar("SELECT COALESCE(MAX(frontier),0) FROM business_cuts WHERE completed<=$cutoff")
            if (eligible == 0L) {
                val oldest = db.scalar("SELECT COALESCE(MIN(completed),0) FROM business_cuts")
                return if (oldest == 0L) TTL else (oldest + TTL - now).coerceIn(1L, TTL)
            }
            check(eligible in (floor + 1)..completed)
            if (telegramDisabled) protectTelegramHistory(db, floor)
            for ((source, target) in snapshots) {
                val columns = db.rawQuery("PRAGMA table_info($target)", null).use { c ->
                    buildList { while (c.moveToNext()) add(c.getString(1)) }.joinToString(",")
                }
                db.execSQL("DELETE FROM $target")
                db.execSQL("INSERT INTO $target($columns) SELECT $columns FROM cut_$source WHERE frontier=$eligible")
                db.execSQL("DELETE FROM cut_$source WHERE frontier BETWEEN 0 AND $eligible")
            }
            db.execSQL("UPDATE business_input_meta SET retired_input_id=$eligible")
            db.execSQL("DELETE FROM business_cuts WHERE frontier<=$eligible")
            floor = eligible
        }

        val to = minOf(floor, scanned + PAGE)
        // A lost/reordered receipt or clock regression cannot authorize deletion of this page.
        val range = "j.id>$scanned AND j.id<=$to"
        val outstanding = db.scalar("""SELECT EXISTS(SELECT 1 FROM business_input_journal j
            LEFT JOIN business_input_receipts r ON r.input_id=j.id
            WHERE $range AND (r.input_id IS NULL OR r.completed_at_ms<=0 OR r.completed_at_ms>${now - TTL}
                OR (j.input_kind='callback' AND NOT EXISTS(SELECT 1 FROM raw_callback_normalization_receipts n
                    WHERE n.event_id=j.raw_ref_id))))""")
        check(outstanding == 0L) { "BUSINESS retention waiting for receipts in ${scanned+1}..$to" }
        // Keep uncertain legacy pages (including the original inputs), evidence of failures,
        // continuity records and GET lineage. Batch headers/digests remain the helper ACK authority.
        // Journal ok=1 confirms callback arrival, including events that could not be decoded.
        // Select the bounded IDs once, before deleting either side of the raw reference.
        val ids = db.rawQuery("""SELECT j.id,j.input_kind,e.device,e.fid,e.native_type,e.raw_bits,e.quality
            FROM business_input_journal j LEFT JOIN raw_callback_events e ON e.id=j.raw_ref_id
            WHERE $range AND j.ok=1 AND j.error_category IS NULL AND
            (j.input_kind='timer' OR (j.input_kind='callback' AND e.raw_bytes IS NULL AND e.id IS NOT NULL))
            AND NOT EXISTS(SELECT 1 FROM business_telegram_history h
                WHERE j.id>h.after_id AND j.id<=h.through_id)
            AND NOT EXISTS(SELECT 1 FROM business_telegram_pages p
                WHERE j.id BETWEEN p.first_input AND p.last_input)""", null).use { cursor ->
            val pinned = isolatedInputs.filter { it.last > scanned && it.first <= to }
            buildList {
                while (cursor.moveToNext()) {
                    if (pinned.any { cursor.getLong(0) in it }) continue
                    if (cursor.getString(1) == "callback") {
                        if (!usableNormalizedCallbackQuality(cursor.getString(6))) continue
                        val tx = when (cursor.getInt(4)) {
                            TelemetryCallbackBatch.TYPE_INT -> DirectFidRegistry.TX_GET_INT
                            TelemetryCallbackBatch.TYPE_FLOAT -> DirectFidRegistry.TX_GET_FLOAT
                            else -> continue
                        }
                        val field = scalarFields[Triple(cursor.getInt(2), cursor.getInt(3), tx)] ?: continue
                        if (DirectValueDecoders.decode(field, cursor.getInt(5)) == null) continue
                    }
                    add(cursor.getLong(0).toString())
                }
            }
        }
        val removed = if (ids.isEmpty()) 0 else {
            val placeholders = ids.joinToString(",") { "?" }
            val args = ids.toTypedArray()
            db.delete("raw_callback_events", "id IN (SELECT raw_ref_id FROM business_input_journal " +
                "WHERE input_kind='callback' AND id IN ($placeholders))", args)
            db.delete("business_input_journal", "id IN ($placeholders)", args).also { check(it == ids.size) }
        }
        db.execSQL("UPDATE business_retention SET scanned=$to, removed=removed+$removed")
        return if (to < floor) 250L else 60_000L
    }
}
