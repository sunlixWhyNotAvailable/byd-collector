package com.bydcollector.collector.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.bydcollector.collector.data.input.BusinessPage
import com.bydcollector.collector.data.normalized.*
import org.json.JSONArray
import org.json.JSONObject

internal data class MainBusinessProjection(val destinationGeneration: String, val key: String, val encoded: String) {
    constructor(destinationGeneration: String, page: BusinessPage) : this(destinationGeneration, page.key,
        JSONObject().put("page", JSONObject(page.encode())).toString())

    fun observations(): List<NormalizedObservation> {
        val json = JSONObject(encoded)
        if (json.has("page")) return BusinessPage.decode(json.getJSONObject("page").toString()).projectionObservations()
        val values = json.getJSONArray("observations")
        return (0 until values.length()).map { index ->
            val value = values.getJSONObject(index)
            val field = NormalizedFieldCatalog.fields.single { it.fieldKey == value.getString("field") }
            NormalizedObservation(field, NormalizedValue(field.valueType,
                if (value.isNull("text")) null else value.getString("text"),
                if (value.isNull("number")) null else value.getDouble("number"),
                if (value.isNull("bool")) null else value.getBoolean("bool")),
                NormalizedQuality.valueOf(value.getString("quality")),
                if (value.isNull("poll")) null else value.getLong("poll"),
                if (value.isNull("source")) null else value.getString("source"), value.getString("at"),
                if (value.isNull("reason")) null else value.getString("reason"))
        }
    }

    companion object {
        fun observations(destinationGeneration: String, values: List<NormalizedObservation>): MainBusinessProjection {
            require(values.isNotEmpty() && values.all { it.sourceStamp == null }) { "Projection requires retained derived/GPS observations" }
            val encoded = JSONObject().put("observations", JSONArray().apply {
                values.forEach { value -> put(JSONObject().put("field", value.field.fieldKey)
                    .put("text", value.value.text ?: JSONObject.NULL).put("number", value.value.number ?: JSONObject.NULL)
                    .put("bool", value.value.bool ?: JSONObject.NULL).put("quality", value.quality.name)
                    .put("poll", value.sourcePollId ?: JSONObject.NULL).put("source", value.sourceKey ?: JSONObject.NULL)
                    .put("at", value.observedAt).put("reason", value.reason ?: JSONObject.NULL)) }
            }).toString()
            return MainBusinessProjection(destinationGeneration, "observations:" + com.bydcollector.collector.diagnostics.diagnosticSha256(encoded), encoded)
        }
    }
}

/** Only used while BUSINESS is unavailable, on the runtime owner thread. */
internal class DeferredMainWindows {
    private data class Window(val boot: String, val start: Long, val generation: String, val session: Long,
                              var stop: Long? = null)
    private val windows = ArrayDeque<Window>()

    fun begin(boot: String, elapsed: Long, generation: String, session: Long) {
        windows.addLast(Window(boot, elapsed, generation, session))
    }

    fun end(elapsed: Long) { windows.lastOrNull()?.stop = elapsed }

    fun attach(target: BusinessMainProjectionStore) {
        while (windows.isNotEmpty()) {
            val window = windows.first()
            target.beginSession(window.boot, window.start, window.generation, window.session, window.stop)
            windows.removeFirst()
        }
    }
}

/** Durable handoff; Main failure cannot own the business-event acknowledgement. */
internal class BusinessMainProjectionStore(private val database: () -> SQLiteDatabase) {
    @Volatile private var configured: SQLiteDatabase? = null
    private val configurationLock = Any()

    fun prepare(): SQLiteDatabase {
        val db = database()
        if (configured === db) return db
        synchronized(configurationLock) {
            if (configured !== db) {
                db.execSQL("CREATE TABLE IF NOT EXISTS business_main_projections (page_key TEXT PRIMARY KEY, destination_generation TEXT NOT NULL, page_json TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_business_main_projection_destination ON business_main_projections(destination_generation)")
                db.execSQL("CREATE TABLE IF NOT EXISTS business_main_projection_receipts (page_key TEXT PRIMARY KEY)")
                db.execSQL("""CREATE TABLE IF NOT EXISTS business_main_windows (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT, boot TEXT NOT NULL, start_ms INTEGER NOT NULL,
                    stop_ms INTEGER, generation TEXT NOT NULL, main_session INTEGER NOT NULL
                )""")
                db.execSQL("CREATE INDEX IF NOT EXISTS business_main_time ON business_main_windows(boot,start_ms,seq)")
                configured = db
            }
        }
        return db
    }

    fun beginSession(boot: String, elapsed: Long, generation: String, session: Long, stop: Long? = null) {
        val db = prepare()
        db.beginTransaction()
        try {
            endSession(boot, elapsed)
            db.execSQL("INSERT INTO business_main_windows(boot,start_ms,generation,main_session,stop_ms) VALUES (?,?,?,?,?)",
                arrayOf(boot, elapsed, generation, session, stop))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun endSession(boot: String, elapsed: Long) {
        prepare().execSQL("UPDATE business_main_windows SET stop_ms=? WHERE boot=? AND stop_ms IS NULL",
            arrayOf(elapsed, boot))
    }

    // Resolve on the acquisition clock, also when replaying a page after process death.
    // The sequence separates two sessions in one database and orders same-ms transitions.
    fun stageByAcquisition(db: SQLiteDatabase, observations: List<NormalizedObservation>, pageKey: String? = null) {
        data class Window(val seq: Long, val generation: String, val start: Long, val stop: Long)
        val routed = linkedMapOf<Window, MutableList<NormalizedObservation>>()
        for ((boot, batch) in observations.groupBy { it.acquisitionBoot }) {
            if (boot == null) continue // Legacy observations with no clock remain in BUSINESS.
            val times = batch.map { checkNotNull(it.acquisitionElapsedMs) }
            val windows = db.rawQuery("""SELECT seq,generation,start_ms,stop_ms FROM business_main_windows
                WHERE boot=? AND start_ms<=? AND (stop_ms IS NULL OR stop_ms>?) ORDER BY seq DESC""",
                arrayOf(boot, times.max().toString(), times.min().toString())).use { cursor ->
                buildList {
                    while (cursor.moveToNext()) add(Window(cursor.getLong(0), cursor.getString(1), cursor.getLong(2),
                        if (cursor.isNull(3)) Long.MAX_VALUE else cursor.getLong(3)))
                }
            }
            batch.forEachIndexed { i, observation ->
                val window = windows.firstOrNull { times[i] >= it.start && times[i] < it.stop } ?: return@forEachIndexed
                routed.getOrPut(window) { mutableListOf() }.add(observation)
            }
        }
        for ((window, values) in routed) {
            val job = MainBusinessProjection.observations(window.generation, values)
            stageInTransaction(db, job.copy(key = "session:${window.seq}:${pageKey ?: job.key}"))
        }
    }


    fun stageInTransaction(db: SQLiteDatabase, projection: MainBusinessProjection) {
        check(db.inTransaction()) { "Main projection must be staged with business completion" }
        val inserted = db.insertWithOnConflict("business_main_projections", null, ContentValues().apply {
            put("page_key", projection.key); put("destination_generation", projection.destinationGeneration)
            put("page_json", projection.encoded)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        if (inserted == -1L) db.rawQuery("SELECT destination_generation,page_json FROM business_main_projections WHERE page_key=?",
            arrayOf(projection.key)).use { cursor ->
            check(cursor.moveToFirst() && cursor.getString(0) == projection.destinationGeneration && cursor.getString(1) == projection.encoded) {
                "Main projection identity was reused with different content: ${projection.key}"
            }
        }
    }

    fun next(destinationGeneration: String): MainBusinessProjection? = prepare().rawQuery(
        "SELECT page_key,page_json FROM business_main_projections WHERE destination_generation=? ORDER BY rowid LIMIT 1",
        arrayOf(destinationGeneration)).use { cursor ->
        if (!cursor.moveToFirst()) null else MainBusinessProjection(destinationGeneration, cursor.getString(0), cursor.getString(1))
    }

    fun acknowledge(projection: MainBusinessProjection) {
        prepare().delete("business_main_projections", "page_key=? AND destination_generation=?",
            arrayOf(projection.key, projection.destinationGeneration))
    }

    fun hasReceipt(db: SQLiteDatabase, key: String): Boolean = db.rawQuery(
        "SELECT 1 FROM business_main_projection_receipts WHERE page_key=?", arrayOf(key)).use { it.moveToFirst() }

    fun receipt(db: SQLiteDatabase, key: String) {
        check(db.inTransaction())
        db.execSQL("INSERT INTO business_main_projection_receipts(page_key) VALUES(?)", arrayOf(key))
    }
}
