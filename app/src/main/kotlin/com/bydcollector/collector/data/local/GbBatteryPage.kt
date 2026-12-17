package com.bydcollector.collector.data.local

import android.database.sqlite.SQLiteDatabase
import com.bydcollector.collector.data.callback.StoredCallbackEvent
import com.bydcollector.collector.data.normalized.GbBatteryFields
import com.bydcollector.collector.data.normalized.NormalizedObservation
import com.bydcollector.collector.data.normalized.NormalizedSourceStamp
import com.bydcollector.collector.data.normalized.NormalizedStateStore
import com.bydcollector.collector.data.normalized.normalizedCallbackSourceStamp
import com.bydcollector.collector.data.normalized.usableNormalizedCallbackQuality
import com.bydcollector.collector.direct.GbBatteryFrame as Gb
import com.bydcollector.collector.direct.TelemetryCallbackBatch

/** Lives for one Main writer transaction. Deferred frames reference immutable raw rows,
 * so a crash cannot separate a normalization receipt from its remaining work. */
internal class GbBatteryPage(private val db: SQLiteDatabase, private val store: NormalizedStateStore) {
    val observations = mutableListOf<NormalizedObservation>()
    private val sessions = mutableMapOf<String, Session>()

    private inner class Session(val key: String) {
        var cells = 0
        var probes = 0
        var configuredAt = 0L
        var voltageGroup = -1
        var voltageCycle = -1
        var temperatureGroup = -1
        var waiting = 0
        var gaps = 0L
        var errors = 0L
        var lastIssue: String? = null
        var lastIssueEvent: Long? = null

        init {
            db.rawQuery("""SELECT cells, probes, voltage_group, voltage_cycle, temperature_group,
                waiting, gaps, errors, last_issue, last_issue_event, configured_at FROM gb_frame_sessions WHERE session_key=?""",
                arrayOf(key)).use { c ->
                if (c.moveToFirst()) {
                    cells = c.getInt(0)
                    probes = c.getInt(1)
                    voltageGroup = c.getInt(2)
                    voltageCycle = c.getInt(3)
                    temperatureGroup = c.getInt(4)
                    waiting = c.getInt(5)
                    gaps = c.getLong(6)
                    errors = c.getLong(7)
                    lastIssue = c.getString(8)
                    if (!c.isNull(9)) lastIssueEvent = c.getLong(9)
                    configuredAt = c.getLong(10)
                }
            }
        }

        fun save() {
            db.execSQL("""INSERT OR REPLACE INTO gb_frame_sessions
                (session_key,cells,probes,voltage_group,voltage_cycle,temperature_group,
                 waiting,gaps,errors,last_issue,last_issue_event,configured_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""",
                arrayOf(key, cells, probes, voltageGroup, voltageCycle, temperatureGroup,
                    waiting, gaps, errors, lastIssue, lastIssueEvent, configuredAt))
        }

        fun issue(id: Long, reason: String, gap: Boolean = false) {
            if (gap) gaps++ else errors++
            lastIssue = reason
            lastIssueEvent = id
        }

        fun configure(id: Long, bytes: ByteArray) {
            val c = Gb.payload(bytes, 0)
            val p = Gb.payload(bytes, 1)
            if (c !in 1..Gb.MAX_COUNT || p !in 1..Gb.MAX_COUNT) {
                return issue(id, "invalid_counts:$c/$p")
            }
            if (cells == c && probes == p) return
            if (cells != 0) return issue(id, "conflicting_counts:$c/$p")
            cells = c
            probes = p
            configuredAt = id
            GbBatteryFields.fields(c, p).forEach { store.upsertCatalogField(db, it) }
        }

        fun read(id: Long, bytes: ByteArray, voltage: Boolean, eventStamp: NormalizedSourceStamp) {
            val group = Gb.payload(bytes, 0)
            if (voltage && group == Gb.END_GROUP) return
            val count = if (voltage) cells else probes
            val slots = if (voltage) 3 else 6
            if (group * slots >= count) return issue(id, "group_out_of_range:$group/$count")
            val previous = if (voltage) voltageGroup else temperatureGroup
            val expected = if ((previous + 1) * slots >= count) 0 else previous + 1
            val cycle = Gb.payload(bytes, 7)
            val expectedCycle = (voltageCycle + if (expected == 0) 1 else 0) and 255
            if (previous >= 0 && (group != expected || voltage && cycle != expectedCycle)) {
                issue(id, if (voltage) "cell_gap:$expectedCycle/$expected->$cycle/$group"
                    else "probe_gap:$expected->$group", gap = true)
            }
            if (voltage) {
                voltageGroup = group
                voltageCycle = cycle
            } else temperatureGroup = group
            GbBatteryFields.decode(bytes, voltage, count, eventStamp, observations)?.let { issue(id, it) }
        }
    }

    fun accept(event: StoredCallbackEvent) {
        val stamp = normalizedCallbackSourceStamp(event.bootId, event.helperGeneration, event.stream,
            event.epoch, event.eventSequence, event.receivedWallMs, event.receivedElapsedMs, event.sourceEpoch)
        val key = stamp.identity.substringBeforeLast(':') + ":" + event.epoch
        val session = sessions.getOrPut(key) { Session(key) }
        val bytes = event.rawBytes
        if (bytes == null || event.nativeType != TelemetryCallbackBatch.TYPE_BYTES ||
            !usableNormalizedCallbackQuality(event.quality)) {
            return session.issue(event.id, "invalid_frame:${event.nativeType}/${event.quality}")
        }
        when (val id = Gb.selectedId(bytes)) {
            Gb.COUNTS -> session.configure(event.id, bytes)
            Gb.TEMPERATURES, Gb.VOLTAGES -> {
                if (session.cells == 0 || session.waiting > 0) {
                    db.execSQL("INSERT INTO gb_pending_frames(event_id,session_key) VALUES(?,?)",
                        arrayOf(event.id, key))
                    session.waiting++
                } else session.read(event.id, bytes, id == Gb.VOLTAGES, stamp)
            }
            else -> session.issue(event.id, "invalid_frame_length:${bytes.size}")
        }
    }

    /** Bound replay even if a vehicle provided its first configuration very late. */
    fun finish(limit: Int): Boolean {
        var room = limit
        for (session in sessions.values) {
            if (session.cells > 0 && session.waiting > 0 && room > 0) {
                val ids = ArrayList<Long>()
                db.rawQuery("""SELECT e.id,e.raw_bytes,e.boot_id,e.helper_generation,e.epoch,e.event_sequence,
                    e.received_wall_ms,e.received_elapsed_ms,e.source_epoch FROM gb_pending_frames p
                    JOIN raw_callback_events e ON e.id=p.event_id
                    WHERE p.session_key=? ORDER BY p.event_id LIMIT ?""",
                    arrayOf(session.key, room.toString())).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        val bytes = c.getBlob(1)
                        val stamp = normalizedCallbackSourceStamp(c.getString(2), c.getString(3), 1,
                            c.getLong(4), c.getLong(5), c.getLong(6), c.getLong(7),
                            if (c.isNull(8)) null else c.getLong(8))
                        session.read(id, bytes, Gb.selectedId(bytes) == Gb.VOLTAGES, stamp)
                        ids.add(id)
                    }
                }
                check(ids.isNotEmpty()) { "Missing GB raw data for ${session.key}" }
                db.execSQL("DELETE FROM gb_pending_frames WHERE session_key=? AND event_id<=?",
                    arrayOf(session.key, ids.last()))
                session.waiting -= ids.size
                room -= ids.size
            }
            session.save()
        }
        return hasReady(db)
    }

    fun resume() {
        db.rawQuery(READY, null).use { c ->
            if (c.moveToFirst()) {
                val key = c.getString(0)
                sessions[key] = Session(key)
            }
        }
    }

    companion object {
        private const val READY = "SELECT session_key FROM gb_frame_sessions WHERE cells>0 AND waiting>0 LIMIT 1"
        fun hasReady(db: SQLiteDatabase): Boolean = db.rawQuery(READY, null).use { it.moveToFirst() }

        fun createSchema(db: SQLiteDatabase) {
            db.execSQL("""CREATE TABLE IF NOT EXISTS gb_frame_sessions(
                session_key TEXT PRIMARY KEY, cells INTEGER NOT NULL, probes INTEGER NOT NULL,
                voltage_group INTEGER NOT NULL, voltage_cycle INTEGER NOT NULL, temperature_group INTEGER NOT NULL,
                waiting INTEGER NOT NULL, gaps INTEGER NOT NULL, errors INTEGER NOT NULL,
                last_issue TEXT, last_issue_event INTEGER, configured_at INTEGER NOT NULL)""")
            db.execSQL("""CREATE INDEX IF NOT EXISTS gb_ready ON gb_frame_sessions(session_key)
                WHERE cells>0 AND waiting>0""")
            db.execSQL("""CREATE TABLE IF NOT EXISTS gb_pending_frames(
                event_id INTEGER PRIMARY KEY REFERENCES raw_callback_events(id), session_key TEXT NOT NULL)""")
            db.execSQL("CREATE INDEX IF NOT EXISTS gb_pending_session ON gb_pending_frames(session_key,event_id)")
        }
    }
}
