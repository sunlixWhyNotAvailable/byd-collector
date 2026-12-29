package com.bydcollector.collector.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.bydcollector.collector.data.input.BusinessPage
import com.bydcollector.collector.data.trips.TripCompletionIntent
import com.bydcollector.collector.data.trips.TripCompletionIntentCodec
import com.bydcollector.collector.diagnostics.diagnosticSha256
import com.bydcollector.collector.service.TelegramEventState
import com.bydcollector.collector.service.pendingTripEnergyEvidence
import java.io.Closeable
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/** Durable Telegram outbox/state facade. The database lives outside Main archives. */
class TelegramStore(
    context: Context,
    private val helper: TelegramDatabaseHelper = TelegramDatabaseHelper(context),
    private val clockMs: () -> Long = System::currentTimeMillis
) : Closeable, TelegramDeliveryStore {

    internal val commands = TelegramCommandStore(helper)

    internal fun enqueueCommand(request: TelegramCommandRequest): Boolean {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val count = db.rawQuery("SELECT COUNT(*) FROM telegram_outbox", null).use { it.moveToFirst(); it.getLong(0) }
            if (count >= TelegramDatabaseHelper.MAX_PENDING) return false
            enqueueTelegramMessage(db, TelegramOutboxMessage(request.dedupeKey, "command_reply", checkNotNull(request.payload)), clockMs())
            check(db.update("telegram_command_inbox", ContentValues().apply { put("state", "queued") },
                "scope=? AND update_id=? AND state='pending'", arrayOf(request.scope, request.updateId.toString())) == 1)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        ensureDeliveryDurable()
        return true
    }

    override fun telegramDestinationAllowed(entry: TelegramOutboxEntry, token: String, chat: String): Boolean =
        entry.eventType != "command_reply" || entry.dedupeKey.startsWith(
            "command:${com.bydcollector.collector.telegram.TelegramCommands.scope(token, chat)}:")

    override fun close() = helper.close()

    fun databaseFile() = helper.databaseFile()

    override fun ensureDeliveryDurable() = DurableSqlite.barrier(helper.writableDatabase)

    fun commitTelegramEvents(
        messages: List<TelegramOutboxMessage>,
        stateJson: String?,
        nowMs: Long = clockMs(),
        completionSequence: Long? = null,
        completionIdentity: String? = null,
        protectedTelegramIds: Set<Long> = emptySet(),
        businessPageKey: String? = null,
        pageCompletions: List<Pair<Long, String>> = emptyList(),
        tripReportEvidence: Map<String, JSONObject> = emptyMap(),
        updateLegacyPageReceipt: Boolean = true,
        activation: String? = null
    ): List<TelegramEnqueueResult> {
        require((completionSequence == null) == (completionIdentity == null))
        require(pageCompletions.isEmpty() || businessPageKey != null)
        require(pageCompletions.zipWithNext().all { (a, b) -> a.first < b.first })
        if (messages.isEmpty() && stateJson == null && completionSequence == null && businessPageKey == null) return emptyList()
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            if (businessPageKey != null && hasBusinessPageReceipt(businessPageKey)) {
                db.setTransactionSuccessful()
                return emptyList()
            }
            if (completionSequence != null && hasTripCompletionReceipt(db, completionSequence, completionIdentity!!)) {
                db.setTransactionSuccessful()
                return emptyList()
            }
            val results = messages.map { enqueueTelegramMessage(db, it, nowMs) }.toMutableList()
            messages.zip(results).forEach { (message, result) ->
                if (result.inserted) tripReportEvidence[message.dedupeKey]?.let { saveTripReportEvidence(db, it, nowMs) }
            }
            val protectedIds = protectedTelegramIds + readActiveTelegramDeliveryAttempt(db)?.outboxId?.let(::setOf).orEmpty()
            if (results.isNotEmpty()) {
                val repaired = repairTelegramDependencies(db, protectedIds)
                if (businessPageKey != null) {
                    val queued = countOutbox(db).toLong()
                    if (queued > TelegramDatabaseHelper.MAX_PENDING) {
                        val added = results.count { it.inserted }
                        throw TelegramRecoveryCapacityException(queued - added, added)
                    }
                }
                val removed = if (businessPageKey != null) 0 else trimTelegramGroups(db, protectedIds)
                results[results.lastIndex] = results.last().copy(overflowCount = removed, orphanCount = repaired.second)
            }
            stateJson?.let { saveTelegramRuntimeState(db, it, nowMs) }
            val completions = pageCompletions.ifEmpty { completionSequence?.let { listOf(it to completionIdentity!!) }.orEmpty() }
            completions.forEach { (sequence, identity) ->
                db.insertWithOnConflict("telegram_completion_receipts", null, ContentValues().apply {
                    put("sequence", sequence); put("identity", identity); put("created_at_ms", nowMs)
                }, SQLiteDatabase.CONFLICT_IGNORE)
                check(hasTripCompletionReceipt(db, sequence, identity)) { "Telegram completion receipt identity changed" }
            }
            val lastCompletion = completions.lastOrNull()
            if (lastCompletion != null) {
                val previous = db.rawQuery("SELECT sequence FROM telegram_trip_completion_receipt WHERE id=1", null)
                    .use { if (it.moveToFirst()) it.getLong(0) else 0L }
                if (lastCompletion.first >= previous) {
                db.delete("telegram_trip_completion_receipt", "id = 1", emptyArray())
                db.insertOrThrow("telegram_trip_completion_receipt", null, ContentValues().apply {
                    put("id", 1)
                    put("sequence", lastCompletion.first)
                    put("identity", lastCompletion.second)
                })
                }
            }
            activation?.let { db.execSQL("UPDATE telegram_migration_state SET automatic_epoch=? WHERE id=1", arrayOf(it)) }
            businessPageKey?.let { key ->
                require(key.isNotBlank())
                if (updateLegacyPageReceipt) check(db.insertWithOnConflict("telegram_business_page_receipt", null, ContentValues().apply {
                    put("singleton", 1); put("page_key", key)
                    put("completions_json", JSONArray().apply {
                        pageCompletions.forEach { (sequence, identity) ->
                            require(sequence > 0 && identity.isNotBlank())
                            put(JSONObject().put("sequence", sequence).put("identity", identity))
                        }
                    }.toString())
                }, SQLiteDatabase.CONFLICT_REPLACE) != -1L) { "Telegram business page receipt failed" }
                db.insertOrThrow("telegram_page_receipts", null, ContentValues().apply {
                    put("page_key", key); put("created_at_ms", nowMs)
                    put("completions_json", JSONArray().apply {
                        completions.forEach { (sequence, identity) ->
                            put(JSONObject().put("sequence", sequence).put("identity", identity))
                        }
                    }.toString())
                })
            }
            db.setTransactionSuccessful()
            return results
        } finally {
            db.endTransaction()
        }
    }

    private fun saveTripReportEvidence(db: SQLiteDatabase, evidence: JSONObject, nowMs: Long) {
        val report = evidence.getString("report_ref")
        val session = if (evidence.isNull("session_ref")) report else evidence.getString("session_ref")
        db.insertWithOnConflict("telegram_trip_report_evidence", null, ContentValues().apply {
            put("report_ref", report)
            put("session_ref", session)
            put("formed_at_ms", nowMs)
            put("evidence", JSONObject(evidence.toString()).put("committed_at_ms", nowMs).toString())
        }, SQLiteDatabase.CONFLICT_REPLACE).also { check(it != -1L) { "Trip report evidence write failed" } }
        db.execSQL("""
            DELETE FROM telegram_trip_report_evidence WHERE session_ref = ? AND report_ref NOT IN (
                SELECT report_ref FROM telegram_trip_report_evidence WHERE session_ref = ?
                ORDER BY formed_at_ms DESC, report_ref DESC LIMIT 32
            )
        """.trimIndent(), arrayOf(session, session))
        db.execSQL("""
            DELETE FROM telegram_trip_report_evidence WHERE session_ref NOT IN (
                SELECT session_ref FROM telegram_trip_report_evidence GROUP BY session_ref
                ORDER BY MAX(formed_at_ms) DESC, session_ref DESC LIMIT 12
            )
        """.trimIndent())
    }

    @Synchronized
    internal fun tripReportDiagnosticLines(closedSessionRefs: Set<String>): List<String> {
        val state = TelegramEventState.fromJsonOrNull(telegramRuntimeState())
        val pending = state?.let(::pendingTripEnergyEvidence)
        val activeSessionRef = state?.powerSession?.id?.let(::diagnosticSha256)
        val wanted = closedSessionRefs + listOfNotNull(activeSessionRef, pending?.optString("session_ref"))
        return buildList {
            pending?.let { add("trip_report_pending=$it") }
            if (wanted.isEmpty()) {
                add("trip_report_status=no_sessions")
                return@buildList
            }
            val placeholders = wanted.joinToString(",") { "?" }
            helper.readableDatabase.rawQuery(
                """SELECT evidence FROM telegram_trip_report_evidence WHERE session_ref IN ($placeholders)
                    ORDER BY formed_at_ms DESC, report_ref DESC LIMIT 41""".trimIndent(),
                wanted.toTypedArray()
            ).use { rows ->
                add("trip_report_status=${if (rows.count == 0) "not_recorded" else "ok"}")
                add("trip_report_rows_truncated=${rows.count > 40}")
                while (rows.moveToNext() && rows.position < 40) add("trip_report=${rows.getString(0)}")
            }
        }
    }

    fun hasTripCompletionReceipt(sequence: Long, identity: String): Boolean =
        hasTripCompletionReceipt(helper.readableDatabase, sequence, identity)

    /** Bounded metadata only: never export archived payloads, source values or detector state. */
    @Synchronized
    internal fun recoveryDiagnosticLines(): List<String> {
        val db = helper.readableDatabase
        val sanitizer = com.bydcollector.collector.diagnostics.DiagnosticShareSanitizer()
        fun safeError(value: String): String {
            // JSON exceptions can echo the entire private input, including message
            // text. Keep the type/frames here; the exact error stays in SQLite.
            val withoutJsonInput = Regex("(org\\.json\\.JSONException:)[\\s\\S]*?(?=\\n\\s+at |\\n(?:Caused by:|\\s*Suppressed:)|$)")
                .replace(value) { it.groupValues[1] + " [JSON input details redacted; original retained privately]" }
            val redacted = sanitizer.sanitizeText(withoutJsonInput)
            return if (redacted.length <= 4_096) redacted else redacted.take(4_096) + " [TRUNCATED]"
        }
        return buildList {
            addAll(DurableSqlite.diagnosticLines(db, "telegram"))
            db.rawQuery("SELECT dedupe_key, event_type, attempted_at_ms, diagnostic FROM telegram_unconfirmed_delivery " +
                "ORDER BY attempted_at_ms DESC, dedupe_key LIMIT 21", null).use { cursor ->
                add("telegram_unconfirmed_rows_truncated=${cursor.count > 20}")
                while (cursor.moveToNext() && cursor.position < 20) {
                    add("telegram_delivery_unconfirmed=" + JSONObject()
                        .put("dedupe_ref", diagnosticSha256(cursor.getString(0))).put("event", cursor.getString(1))
                        .put("attempted_at_ms", cursor.getLong(2)).put("error", safeError(cursor.getString(3))))
                }
            }
            listOf("telegram_page_receipts", "telegram_completion_receipts").forEach { table ->
                db.rawQuery("SELECT COUNT(*) FROM $table", null).use { check(it.moveToFirst()); add("${table}_count=${it.getLong(0)}") }
            }
            listOf("telegram_conflicting_delivery" to "resolution", "telegram_unconfirmed_business_recovery" to "status")
                .forEach { (table, status) ->
                    db.rawQuery("SELECT $status, COUNT(*) FROM $table GROUP BY $status", null).use {
                        while (it.moveToNext()) add("${table}_count=" + JSONObject().put("state", it.getString(0)).put("count", it.getLong(1)))
                    }
                }
            db.rawQuery("SELECT dedupe_key, attempt_id, owner_id, sequence, event_type, diagnostic, archived_at_ms, " +
                "recovered_at_ms, resolution, last_error, reconciled_outcome FROM telegram_conflicting_delivery " +
                "ORDER BY archived_at_ms DESC, dedupe_key LIMIT 21", null).use { cursor ->
                add("telegram_conflict_rows_truncated=${cursor.count > 20}")
                while (cursor.moveToNext() && cursor.position < 20) {
                    val row = JSONObject().put("dedupe_ref", diagnosticSha256(cursor.getString(0)))
                        .put("attempt_ref", diagnosticSha256(cursor.getString(1))).put("owner_ref", diagnosticSha256(cursor.getString(2)))
                        .put("sequence", cursor.getLong(3)).put("event", cursor.getString(4))
                        .put("original_error", safeError(cursor.getString(5))).put("archived_at_ms", cursor.getLong(6))
                        .put("recovered_at_ms", if (cursor.isNull(7)) JSONObject.NULL else cursor.getLong(7))
                        .put("resolution", cursor.getString(8))
                        .put("last_error", if (cursor.isNull(9)) JSONObject.NULL else safeError(cursor.getString(9)))
                    if (!cursor.isNull(10)) {
                        val outcome = com.bydcollector.collector.telegram.TelegramHelperProtocol.decodeRecovery(cursor.getString(10))
                        row.put("actual_attempt_ref", outcome.actualKey?.attemptId?.toString()?.let(::diagnosticSha256) ?: JSONObject.NULL)
                            .put("actual_sequence", outcome.actualKey?.sequence ?: JSONObject.NULL)
                            .put("reconciled_state", outcome.state.name).put("owner_retired", outcome.ownerRetired)
                            .put("result_confirmed_at_ms", outcome.confirmedAtMs ?: JSONObject.NULL)
                    }
                    add("telegram_conflict=$row")
                }
            }
            db.rawQuery("SELECT page_key, status, next_attempt_at_ms, updated_at_ms, last_error, " +
                "before_state_json IS NOT NULL, sources_json IS NOT NULL, messages_json IS NOT NULL, " +
                "length(page_payload), length(completions_json), attempt_count, repeat_count, " +
                "first_failed_at_ms, last_failed_at_ms, waiting_outbox_count FROM telegram_unconfirmed_business_recovery " +
                "ORDER BY updated_at_ms DESC, page_key LIMIT 21", null).use { cursor ->
                add("telegram_business_recovery_rows_truncated=${cursor.count > 20}")
                while (cursor.moveToNext() && cursor.position < 20) {
                    add("telegram_business_recovery=" + JSONObject().put("page_ref", diagnosticSha256(cursor.getString(0)))
                        .put("status", cursor.getString(1)).put("next_attempt_at_ms", cursor.getLong(2)).put("updated_at_ms", cursor.getLong(3))
                        .put("last_error", if (cursor.isNull(4)) JSONObject.NULL else safeError(cursor.getString(4)))
                        .put("before_state_saved", cursor.getInt(5) != 0).put("sources_saved", cursor.getInt(6) != 0)
                        .put("messages_saved", cursor.getInt(7) != 0).put("page_chars", cursor.getLong(8)).put("completions_chars", cursor.getLong(9))
                        .put("attempt_count", cursor.getLong(10)).put("repeat_count", cursor.getLong(11))
                        .put("first_failed_at_ms", if (cursor.isNull(12)) JSONObject.NULL else cursor.getLong(12))
                        .put("last_failed_at_ms", if (cursor.isNull(13)) JSONObject.NULL else cursor.getLong(13))
                        .put("waiting_outbox_count", if (cursor.isNull(14)) JSONObject.NULL else cursor.getLong(14)))
                }
            }
            activeTelegramDeliveryAttempt()?.let { attempt ->
                val outcome = attempt.reconciledOutcome
                add("telegram_active_attempt=" + JSONObject().put("owner_ref", diagnosticSha256(attempt.ownerId))
                    .put("attempt_ref", diagnosticSha256(attempt.attemptId)).put("sequence", attempt.sequence)
                    .put("dedupe_ref", diagnosticSha256(attempt.dedupeKey)).put("local_settled", attempt.localSettled)
                    .put("started_at_ms", attempt.startedAtMs).put("owner_retired", outcome?.ownerRetired ?: false)
                    .put("reconciled_state", outcome?.state?.name ?: JSONObject.NULL)
                    .put("actual_attempt_ref", outcome?.actualKey?.attemptId?.toString()?.let(::diagnosticSha256) ?: JSONObject.NULL)
                    .put("actual_sequence", outcome?.actualKey?.sequence ?: JSONObject.NULL)
                    .put("result_confirmed_at_ms", outcome?.confirmedAtMs ?: JSONObject.NULL))
            }
        }
    }

    internal fun archiveUnconfirmedBusinessPage(page: BusinessPage, completions: List<TripCompletionIntent>) {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val payload = page.encode()
            val intents = JSONArray().apply {
                completions.forEach { put(JSONObject(TripCompletionIntentCodec.encode(it))) }
            }.toString()
            val evidence = db.rawQuery("SELECT before_state_json, sources_json, messages_json " +
                "FROM telegram_page_receipts WHERE page_key=?", arrayOf(page.key)).use { cursor ->
                if (!cursor.moveToFirst()) null else arrayOf(cursor.getString(0), cursor.getString(1), cursor.getString(2))
            }
            db.insertWithOnConflict("telegram_unconfirmed_business_recovery", null, ContentValues().apply {
                put("page_key", page.key)
                put("page_payload", payload)
                put("completions_json", intents)
                put("before_state_json", evidence?.get(0)); put("sources_json", evidence?.get(1))
                put("messages_json", evidence?.get(2)); put("updated_at_ms", clockMs())
            }, SQLiteDatabase.CONFLICT_IGNORE)
            db.rawQuery("SELECT page_payload, completions_json FROM telegram_unconfirmed_business_recovery WHERE page_key=?",
                arrayOf(page.key)).use {
                check(it.moveToFirst() && it.getString(0) == payload && it.getString(1) == intents) {
                    "Unconfirmed Telegram business-page archive differs from the pending handoff"
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    internal fun automaticEpoch(): String? = helper.readableDatabase.rawQuery(
        "SELECT automatic_epoch FROM telegram_migration_state WHERE id=1", null
    ).use { if (it.moveToFirst()) it.getString(0) else null }

    internal fun hasBusinessPageReceipt(key: String): Boolean = helper.readableDatabase.rawQuery(
        "SELECT 1 FROM telegram_page_receipts WHERE page_key=? UNION ALL " +
            "SELECT 1 FROM telegram_business_page_receipt WHERE singleton=1 AND page_key=? LIMIT 1", arrayOf(key, key)
    ).use { it.moveToFirst() }

    internal fun releaseBusinessPageReceipt(key: String) {
        helper.writableDatabase.delete("telegram_page_receipts", "page_key=?", arrayOf(key))
        ensureDeliveryDurable()
    }

    /** Called at the serialized business frontier, never before the durable Main/Trips ACK. */
    internal fun retentionDependency(telegramDisabled: Boolean = false): String? {
        val db = helper.readableDatabase
        if (db.rawQuery("SELECT 1 FROM telegram_unconfirmed_business_recovery " +
                "WHERE status NOT IN ('resolved','source_unavailable') LIMIT 1",
                null).use { it.moveToFirst() }) return "telegram_recovery"
        if ((!telegramDisabled && db.rawQuery("SELECT 1 FROM telegram_outbox LIMIT 1", null).use { it.moveToFirst() }) ||
            activeTelegramDeliveryAttempt() != null) return "telegram_delivery"
        return null
    }

    /** Terminal recovery never retries. Preserve the original page and its input range
     * without preventing unrelated completed pages from ageing out. */
    internal fun isolatedBusinessInputs(generation: String): List<LongRange> =
        helper.readableDatabase.rawQuery(
            "SELECT page_key FROM telegram_unconfirmed_business_recovery WHERE status='source_unavailable'",
            null
        ).use { rows ->
            buildList {
                while (rows.moveToNext()) {
                    // BusinessPage.key has the same format in both pre- and post-cutover stores.
                    val key = rows.getString(0)
                    val prefix = key.substringBeforeLast(':', "")
                    val owner = prefix.substringBeforeLast(':', "")
                    val first = prefix.substringAfterLast(':').toLong()
                    val last = key.substringAfterLast(':').toLong()
                    check(owner.isNotBlank() && first > 0 && last >= first) {
                        "Invalid Telegram recovery page range during BUSINESS retention"
                    }
                    if (owner == generation) add(first..last)
                }
            }
        }

    internal fun reconcileBusinessPageReceipts(generation: String, completedId: Long, pendingKey: String?): Int {
        val db = helper.writableDatabase
        var removed = 0
        db.beginTransactionNonExclusive()
        try {
            val prefix = "$generation:"
            val candidates = db.rawQuery("SELECT page_key FROM telegram_page_receipts " +
                "WHERE substr(page_key,1,?)=? ORDER BY created_at_ms, page_key LIMIT 64",
                arrayOf(prefix.length.toString(), prefix)).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            for (key in candidates) {
                if (key == pendingKey) continue
                val range = key.removePrefix(prefix).split(':')
                val first = range.getOrNull(0)?.toLongOrNull() ?: continue
                val last = range.getOrNull(1)?.toLongOrNull() ?: continue
                if (range.size != 2 || first <= 0 || last < first || last > completedId) continue
                removed += db.delete("telegram_page_receipts", "page_key=?", arrayOf(key))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if (removed > 0) ensureDeliveryDurable()
        return removed
    }

    internal fun businessRecoveryDeadline(): Long? = helper.readableDatabase.rawQuery(
        "SELECT MIN(CASE WHEN status='waiting_capacity' THEN 0 ELSE next_attempt_at_ms END) " +
            "FROM telegram_unconfirmed_business_recovery WHERE status='pending' OR " +
            "(status='waiting_capacity' AND (SELECT COUNT(*) FROM telegram_outbox)<waiting_outbox_count)", null
    ).use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }

    internal fun nextBusinessRecovery(nowMs: Long): TelegramBusinessRecovery? = helper.readableDatabase.rawQuery(
        "SELECT page_key, page_payload, completions_json, before_state_json, sources_json, messages_json " +
            "FROM telegram_unconfirmed_business_recovery WHERE (status='pending' AND next_attempt_at_ms<=?) OR " +
            "(status='waiting_capacity' AND (SELECT COUNT(*) FROM telegram_outbox)<waiting_outbox_count) " +
            "ORDER BY updated_at_ms, page_key LIMIT 1", arrayOf(nowMs.toString())
    ).use { if (!it.moveToFirst()) null else TelegramBusinessRecovery(it.getString(0), it.getString(1),
        it.getString(2), it.getString(3), it.getString(4), it.getString(5)) }

    internal fun waitForBusinessRecoveryCapacity(key: String, queued: Long, nowMs: Long) {
        check(helper.writableDatabase.update("telegram_unconfirmed_business_recovery", ContentValues().apply {
            put("status", "waiting_capacity"); put("waiting_outbox_count", queued); put("updated_at_ms", nowMs)
        }, "page_key=?", arrayOf(key)) == 1)
        ensureDeliveryDurable()
    }

    /** Returns whether a new full diagnostic needs recording; unchanged errors retain repeat metadata. */
    internal fun failBusinessRecovery(key: String, error: Throwable, sourceUnavailable: Boolean, nowMs: Long): Boolean {
        val db = helper.writableDatabase
        val detail = error.stackTraceToString()
        var changed = false
        db.beginTransaction()
        try {
        val previous = db.rawQuery("SELECT attempt_count, repeat_count, first_failed_at_ms, last_error " +
            "FROM telegram_unconfirmed_business_recovery WHERE page_key=?", arrayOf(key)).use { c ->
            check(c.moveToFirst())
            listOf(c.getLong(0), c.getLong(1), if (c.isNull(2)) nowMs else c.getLong(2)) to c.getString(3)
        }
        changed = previous.second != detail
        val count = (previous.first[0] + 1).coerceAtMost(Int.MAX_VALUE.toLong())
        val delay = when (count) { 1L -> 30_000L; 2L -> 60_000L; 3L -> 120_000L; else -> 300_000L }
        check(db.update("telegram_unconfirmed_business_recovery", ContentValues().apply {
            put("status", if (sourceUnavailable) "source_unavailable" else "pending")
            put("last_error", detail); put("updated_at_ms", nowMs)
            put("attempt_count", count); put("repeat_count", if (changed) 1L else previous.first[1] + 1)
            put("first_failed_at_ms", previous.first[2]); put("last_failed_at_ms", nowMs)
            put("next_attempt_at_ms", nowMs + delay)
        }, "page_key=?", arrayOf(key)) == 1)
        db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        ensureDeliveryDurable()
        return changed
    }

    internal fun completeBusinessRecovery(key: String, messages: List<TelegramOutboxMessage>,
        completions: List<TripCompletionIntent>, evidence: Map<String, JSONObject>, nowMs: Long,
        protectedIds: Set<Long>, unresolvedDiagnostic: String? = null): List<TelegramEnqueueResult> {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val status = db.rawQuery("SELECT status FROM telegram_unconfirmed_business_recovery WHERE page_key=?",
                arrayOf(key)).use { check(it.moveToFirst()); it.getString(0) }
            if (status == "resolved") { db.setTransactionSuccessful(); return emptyList() }
            val queued = db.rawQuery("SELECT COUNT(*) FROM telegram_outbox", null)
                .use { check(it.moveToFirst()); it.getLong(0) }
            val additional = messages.distinctBy { it.dedupeKey }.count {
                telegramMessageByDedupeKey(it.dedupeKey) == null && !deliveryFinished(db, it.dedupeKey)
            }
            if (queued + additional > TelegramDatabaseHelper.MAX_PENDING)
                throw TelegramRecoveryCapacityException(queued, additional)
            val receipt = "recovery:$key"
            val results = commitTelegramEvents(messages, null, nowMs, protectedTelegramIds = protectedIds,
                businessPageKey = receipt, pageCompletions = completions.map { it.sequence to it.identity },
                tripReportEvidence = evidence, updateLegacyPageReceipt = false)
            check(db.update("telegram_unconfirmed_business_recovery", ContentValues().apply {
                put("status", if (unresolvedDiagnostic == null) "resolved" else "source_unavailable")
                put("updated_at_ms", nowMs); put("last_error", unresolvedDiagnostic)
            }, "page_key=?", arrayOf(key)) == 1)
            db.delete("telegram_page_receipts", "page_key=?", arrayOf(receipt))
            db.setTransactionSuccessful()
            return results
        } finally { db.endTransaction() }
    }

    private fun hasTripCompletionReceipt(db: SQLiteDatabase, sequence: Long, identity: String): Boolean {
        require(sequence > 0L && identity.isNotBlank())
        db.rawQuery("SELECT identity FROM telegram_completion_receipts WHERE sequence=?", arrayOf(sequence.toString())).use {
            if (it.moveToFirst()) {
                check(it.getString(0) == identity) { "Trip completion identity changed" }
                return true
            }
        }
        db.rawQuery("SELECT completions_json FROM telegram_business_page_receipt WHERE singleton=1", null).use { cursor ->
            if (cursor.moveToFirst()) {
                val entries = JSONArray(cursor.getString(0))
                for (index in 0 until entries.length()) {
                    val entry = entries.getJSONObject(index)
                    if (entry.getLong("sequence") == sequence) {
                        check(entry.getString("identity") == identity) { "Trip completion identity changed" }
                        return true
                    }
                }
            }
        }
        return db.rawQuery("SELECT sequence, identity FROM telegram_trip_completion_receipt WHERE id = 1", emptyArray()).use {
            if (!it.moveToFirst()) return@use false
            if (it.getLong(0) != sequence) return@use false
            check(it.getString(1) == identity) { "Trip completion identity changed" }
            true
        }
    }

    private fun enqueueTelegramMessage(
        db: SQLiteDatabase,
        message: TelegramOutboxMessage,
        nowMs: Long
    ): TelegramEnqueueResult {
        require(message.dedupeKey.isNotBlank()) { "Telegram dedupe key must not be blank" }
        require(message.eventType.isNotBlank()) { "Telegram event type must not be blank" }
        require(message.payload.isNotBlank()) { "Telegram payload must not be blank" }
        db.rawQuery("SELECT event_type FROM telegram_conflicting_delivery WHERE dedupe_key=? AND recovered_at_ms IS NULL",
            arrayOf(message.dedupeKey)).use {
            if (it.moveToFirst()) {
                check(it.getString(0) == message.eventType) { "Quarantined Telegram dedupe key changed event type" }
                return TelegramEnqueueResult(inserted = false, expiredCount = 0, overflowCount = 0)
            }
        }
        pruneDeliveryReceipts(db, nowMs)
        telegramDeliveryReceipt(db, message.dedupeKey)?.let { receipt ->
            check(receipt.eventType == message.eventType) {
                "Telegram dedupe key was reused for a different event type"
            }
            return TelegramEnqueueResult(inserted = false, expiredCount = 0, overflowCount = 0)
        }
        if (telegramMessageExists(db, message.dedupeKey) || isUnconfirmed(db, message.dedupeKey)) {
            return TelegramEnqueueResult(inserted = false, expiredCount = 0, overflowCount = 0)
        }
        val waitsForSummaryKey = message.waitsForSummaryKey?.takeUnless {
            deliveryFinished(db, it) ||
                (message.dedupeKey.endsWith(":final_summary") && !telegramMessageExists(db, it))
        }
        val inserted = db.insertWithOnConflict(
            "telegram_outbox",
            null,
            ContentValues().apply {
                put("dedupe_key", message.dedupeKey)
                put("event_type", message.eventType)
                put("payload", message.payload)
                waitsForSummaryKey?.let { put("waits_for_summary_key", it) }
                message.occurredAtMs?.let { put("occurred_at_ms", it) }
                put("created_at_ms", nowMs)
                put("next_attempt_at_ms", nowMs)
            },
            SQLiteDatabase.CONFLICT_IGNORE
        ) != -1L
        return TelegramEnqueueResult(inserted, 0, 0)
    }

    /** One-level summary/location groups are retained or evicted together. */
    private fun trimTelegramGroups(db: SQLiteDatabase, protectedIds: Set<Long>): Int {
        require(protectedIds.all { it > 0L })
        var pending = db.rawQuery("SELECT COUNT(*) FROM telegram_outbox", emptyArray()).use {
            it.moveToFirst(); it.getLong(0)
        }
        var removed = 0
        val protected = if (protectedIds.isEmpty()) "0" else "id IN (${protectedIds.joinToString(",")})"
        val inFlightCommandSlots = if (pending <= TelegramDatabaseHelper.MAX_PENDING || protectedIds.isEmpty()) 0L
            else db.rawQuery("SELECT COUNT(*) FROM telegram_outbox WHERE event_type='command_reply' AND ($protected)", null)
                .use { check(it.moveToFirst()); it.getLong(0) }
        while (pending > TelegramDatabaseHelper.MAX_PENDING) {
            val root = db.rawQuery("SELECT COALESCE(waits_for_summary_key, dedupe_key) AS root " +
                "FROM telegram_outbox GROUP BY root HAVING SUM(CASE WHEN $protected THEN 1 ELSE 0 END) = 0 " +
                "ORDER BY MIN(CASE WHEN event_type='command_reply' THEN 0 ELSE 1 END), MIN(id) LIMIT 1", emptyArray()).use { if (it.moveToFirst()) it.getString(0) else null } ?: break
            // An immutable HTTP attempt cannot yield its slot until settlement. It must not evict an automatic event.
            if (!root.startsWith("command:") && pending <= TelegramDatabaseHelper.MAX_PENDING + inFlightCommandSlots) break
            // Commands can relinquish their queue slot without losing the frozen reply.
            db.execSQL("UPDATE telegram_command_inbox SET state='pending' WHERE 'command:' || scope || ':' || update_id=? AND state='queued'", arrayOf(root))
            val count = db.delete("telegram_outbox", "dedupe_key = ? OR waits_for_summary_key = ?", arrayOf(root, root))
            check(count > 0) { "Telegram retention selected an empty dependency group" }
            pending -= count
            removed += count
        }
        return removed
    }

    fun repairTelegramDependencies(protectedIds: Set<Long> = emptySet()): Pair<Int, Int> {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val result = repairTelegramDependencies(db,
                protectedIds + readActiveTelegramDeliveryAttempt(db)?.outboxId?.let(::setOf).orEmpty())
            db.setTransactionSuccessful()
            return result
        } finally { db.endTransaction() }
    }

    private fun repairTelegramDependencies(db: SQLiteDatabase, protectedIds: Set<Long>): Pair<Int, Int> {
        var released = 0
        var removed = 0
        val missing = db.rawQuery("SELECT c.id, c.waits_for_summary_key FROM telegram_outbox c " +
            "WHERE c.waits_for_summary_key IS NOT NULL AND NOT EXISTS " +
            "(SELECT 1 FROM telegram_outbox p WHERE p.dedupe_key = c.waits_for_summary_key)", emptyArray()).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getString(1)) }
        }
        for ((id, parent) in missing) {
            if (deliveryFinished(db, parent)) {
                released += db.update("telegram_outbox", ContentValues().apply { putNull("waits_for_summary_key") },
                    "id = ?", arrayOf(id.toString()))
            } else if (id !in protectedIds) {
                removed += db.delete("telegram_outbox", "id = ?", arrayOf(id.toString()))
            }
        }
        return released to removed
    }

    fun oldestUnblockedTelegramMessage(eventType: String? = null): TelegramOutboxEntry? {
        val filter = if (eventType == null) "" else " AND event_type = ?"
        return queryTelegramMessage(
            """
            SELECT id, dedupe_key, event_type, payload, attempt_count, next_attempt_at_ms, blocked,
                   waits_for_summary_key, created_at_ms, failure_count, last_error, occurred_at_ms
            FROM telegram_outbox
            WHERE blocked = 0 AND waits_for_summary_key IS NULL$filter
            ORDER BY id
            LIMIT 1
            """.trimIndent(),
            if (eventType == null) emptyArray() else arrayOf(eventType)
        )
    }

    override fun oldestDueTelegramMessage(nowMs: Long, eventType: String?): TelegramOutboxEntry? {
        val filter = if (eventType == null) "" else " AND event_type = ?"
        val args = if (eventType == null) {
            arrayOf(nowMs.toString())
        } else {
            arrayOf(nowMs.toString(), eventType)
        }
        return queryTelegramMessage(
            """
            SELECT id, dedupe_key, event_type, payload, attempt_count, next_attempt_at_ms, blocked,
                   waits_for_summary_key, created_at_ms, failure_count, last_error, occurred_at_ms
            FROM telegram_outbox
            WHERE blocked = 0 AND waits_for_summary_key IS NULL
              AND next_attempt_at_ms <= ?$filter
            ORDER BY id
            LIMIT 1
            """.trimIndent(),
            args
        )
    }

    override fun nextTelegramAttemptAtMs(eventType: String?): Long? {
        val filter = if (eventType == null) "" else " AND event_type = ?"
        val args = if (eventType == null) emptyArray() else arrayOf(eventType)
        return helper.readableDatabase.rawQuery(
            """
            SELECT MIN(next_attempt_at_ms)
            FROM telegram_outbox
            WHERE blocked = 0 AND waits_for_summary_key IS NULL$filter
            """.trimIndent(),
            args
        ).use { cursor ->
            if (!cursor.moveToFirst() || cursor.isNull(0)) null else cursor.getLong(0)
        }
    }

    override fun telegramMessageByDedupeKey(dedupeKey: String): TelegramOutboxEntry? = queryTelegramMessage(
        """
            SELECT id, dedupe_key, event_type, payload, attempt_count, next_attempt_at_ms, blocked,
                   waits_for_summary_key, created_at_ms, failure_count, last_error, occurred_at_ms
            FROM telegram_outbox
            WHERE dedupe_key = ?
            LIMIT 1
        """.trimIndent(),
        arrayOf(dedupeKey)
    )

    private fun queryTelegramMessage(sql: String, args: Array<String>): TelegramOutboxEntry? =
        queryTelegramMessage(helper.readableDatabase, sql, args)

    private fun queryTelegramMessage(db: SQLiteDatabase, sql: String, args: Array<String>): TelegramOutboxEntry? =
        db.rawQuery(sql, args).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            TelegramOutboxEntry(
                id = cursor.getLong(0),
                dedupeKey = cursor.getString(1),
                eventType = cursor.getString(2),
                payload = cursor.getString(3),
                attemptCount = cursor.getInt(4),
                nextAttemptAtMs = cursor.getLong(5),
                blocked = cursor.getInt(6) != 0,
                waitsForSummaryKey = if (cursor.isNull(7)) null else cursor.getString(7),
                createdAtMs = cursor.getLong(8),
                failureCount = cursor.getInt(9),
                lastError = if (cursor.isNull(10)) null else cursor.getString(10),
                occurredAtMs = if (cursor.isNull(11)) null else cursor.getLong(11)
            )
        }

    override fun activeTelegramDeliveryAttempt(): TelegramPersistedDeliveryAttempt? =
        readActiveTelegramDeliveryAttempt(helper.readableDatabase)

    override fun prepareTelegramDeliveryAttempt(
        entry: TelegramOutboxEntry,
        requestDigest: String,
        destinationDigest: String,
        dedupeRef: String,
        botScope: String,
        startedAtMs: Long
    ): TelegramPersistedDeliveryAttempt {
        require(entry.id > 0L && entry.dedupeKey.isNotBlank() && entry.eventType.isNotBlank())
        requireDigest(requestDigest, "request digest")
        requireDigest(destinationDigest, "destination digest")
        requireDigest(dedupeRef, "dedupe reference")
        require(botScope.isNotBlank() && startedAtMs >= 0L)
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            readActiveTelegramDeliveryAttempt(db)?.let { active ->
                check(active.outboxId == entry.id && active.dedupeKey == entry.dedupeKey &&
                    active.eventType == entry.eventType && active.requestDigest == requestDigest &&
                    active.destinationDigest == destinationDigest && active.dedupeRef == dedupeRef &&
                    active.botScope == botScope) {
                    "A different Telegram outbox attempt is already active"
                }
                db.setTransactionSuccessful()
                return active
            }
            val current = queryTelegramMessage(
                db,
                "SELECT id, dedupe_key, event_type, payload, attempt_count, next_attempt_at_ms, blocked, " +
                    "waits_for_summary_key, created_at_ms, failure_count, last_error, occurred_at_ms " +
                    "FROM telegram_outbox WHERE id = ? LIMIT 1",
                arrayOf(entry.id.toString())
            ) ?: error("Telegram outbox row disappeared before attempt persistence")
            check(current.dedupeKey == entry.dedupeKey && current.eventType == entry.eventType &&
                current.payload == entry.payload) {
                "Telegram outbox row changed before attempt persistence"
            }
            check(!current.blocked && current.waitsForSummaryKey == null) {
                "Telegram outbox row is no longer deliverable"
            }
            check(current.attemptCount < Int.MAX_VALUE) { "Telegram attempt count exhausted" }
            val ownerId = ensureTelegramDeliveryOwner(db)
            val sequence = db.rawQuery(
                "SELECT last_sequence FROM telegram_delivery_owner WHERE id = 1",
                emptyArray()
            ).use { cursor ->
                check(cursor.moveToFirst()) { "Telegram delivery owner disappeared" }
                val previous = cursor.getLong(0)
                check(previous < Long.MAX_VALUE) { "Telegram delivery sequence exhausted" }
                previous + 1L
            }
            check(db.update(
                "telegram_delivery_owner",
                ContentValues().apply { put("last_sequence", sequence) },
                "id = 1 AND owner_id = ?",
                arrayOf(ownerId)
            ) == 1) { "Telegram delivery sequence could not be persisted" }
            check(db.update(
                "telegram_outbox",
                ContentValues().apply {
                    put("attempt_count", current.attemptCount + 1)
                    put("last_attempt_at_ms", startedAtMs)
                },
                "id = ? AND dedupe_key = ? AND event_type = ?",
                arrayOf(entry.id.toString(), entry.dedupeKey, entry.eventType)
            ) == 1) { "Telegram attempt accounting could not be persisted" }
            val attempt = TelegramPersistedDeliveryAttempt(
                ownerId = ownerId,
                attemptId = UUID.randomUUID().toString(),
                sequence = sequence,
                outboxId = entry.id,
                dedupeKey = entry.dedupeKey,
                eventType = entry.eventType,
                requestDigest = requestDigest,
                destinationDigest = destinationDigest,
                dedupeRef = dedupeRef,
                botScope = botScope,
                startedAtMs = startedAtMs,
                localSettled = false
            )
            db.insertOrThrow("telegram_delivery_attempt", null, ContentValues().apply {
                put("id", 1)
                put("owner_id", attempt.ownerId)
                put("attempt_id", attempt.attemptId)
                put("sequence", attempt.sequence)
                put("outbox_id", attempt.outboxId)
                put("dedupe_key", attempt.dedupeKey)
                put("event_type", attempt.eventType)
                put("request_digest", attempt.requestDigest)
                put("destination_digest", attempt.destinationDigest)
                put("dedupe_ref", attempt.dedupeRef)
                put("bot_scope", attempt.botScope)
                put("started_at_ms", attempt.startedAtMs)
                put("local_settled", 0)
            })
            db.setTransactionSuccessful()
            return attempt
        } finally {
            db.endTransaction()
        }
    }

    override fun protectedTelegramOutboxIds(): Set<Long> = activeTelegramDeliveryAttempt()
        ?.outboxId
        ?.let(::setOf)
        ?: emptySet()

    override fun acknowledgeTelegramDeliveryAttempt(attemptId: String): Boolean {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val attempt = readActiveTelegramDeliveryAttempt(db) ?: return false
            check(attempt.attemptId == attemptId) { "Telegram delivery ACK does not match the active attempt" }
            check(attempt.localSettled) { "Telegram delivery cannot be ACKed before local settlement" }
            if (attempt.reconciledOutcome != null) {
                db.update("telegram_delivery_owner", ContentValues().apply {
                    put("owner_id", UUID.randomUUID().toString())
                    put("last_sequence", 0L)
                }, "id=1 AND owner_id=?", arrayOf(attempt.ownerId))
            }
            db.update("telegram_conflicting_delivery", ContentValues().apply {
                put("recovered_at_ms", clockMs())
                put("resolution", "settled")
            }, "dedupe_key=? AND attempt_id=?", arrayOf(attempt.dedupeKey, attempt.attemptId))
            check(db.delete(
                "telegram_delivery_attempt",
                "id = 1 AND attempt_id = ? AND local_settled = 1",
                arrayOf(attemptId)
            ) == 1) { "Telegram delivery attempt disappeared before APP ACK" }
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    override fun discardPreparedTelegramDeliveryAttempt(attemptId: String): Boolean {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val attempt = readActiveTelegramDeliveryAttempt(db) ?: return false
            check(attempt.attemptId == attemptId) { "Telegram delivery discard does not match the active attempt" }
            check(!attempt.localSettled) { "A locally settled Telegram attempt cannot be discarded" }
            check(attempt.sequence > 0L) { "Telegram delivery sequence is invalid" }
            check(db.update(
                "telegram_delivery_owner",
                ContentValues().apply { put("last_sequence", attempt.sequence - 1L) },
                "id = 1 AND owner_id = ? AND last_sequence = ?",
                arrayOf(attempt.ownerId, attempt.sequence.toString())
            ) == 1) { "Telegram delivery sequence changed before safe discard" }
            check(db.delete("telegram_delivery_attempt", "id = 1 AND attempt_id = ?", arrayOf(attemptId)) == 1) {
                "Telegram delivery attempt disappeared during safe discard"
            }
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    override fun reconcileTelegramDeliveryAttempt(
        attempt: TelegramPersistedDeliveryAttempt,
        outcome: com.bydcollector.collector.telegram.TelegramHelperOutcome,
        diagnostic: String
    ): TelegramPersistedDeliveryAttempt {
        require(outcome.ownerRetired && outcome.state != com.bydcollector.collector.telegram.TelegramHelperState.RUNNING)
        require(outcome.actualKey?.ownerId?.toString()?.let { it == attempt.ownerId } != false)
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val current = checkNotNull(readActiveTelegramDeliveryAttempt(db))
            check(current.copy(reconciledOutcome = null) == attempt.copy(reconciledOutcome = null)) {
                "Telegram reconciliation no longer matches the active attempt"
            }
            current.reconciledOutcome?.let { db.setTransactionSuccessful(); return current }
            val entry = telegramMessageByDedupeKey(attempt.dedupeKey)
            db.insertWithOnConflict("telegram_conflicting_delivery", null, ContentValues().apply {
                put("dedupe_key", attempt.dedupeKey); put("attempt_id", attempt.attemptId)
                put("owner_id", attempt.ownerId); put("sequence", attempt.sequence)
                put("event_type", attempt.eventType); put("payload", entry?.payload)
                put("key_json", JSONObject().put("outbox_id", attempt.outboxId)
                    .put("request_digest", attempt.requestDigest).put("destination_digest", attempt.destinationDigest)
                    .put("dedupe_ref", attempt.dedupeRef).put("bot_scope", attempt.botScope)
                    .put("started_at_ms", attempt.startedAtMs).put("local_settled", attempt.localSettled).toString())
                put("diagnostic", diagnostic); put("archived_at_ms", clockMs())
            }, SQLiteDatabase.CONFLICT_IGNORE)
            val encoded = com.bydcollector.collector.telegram.TelegramHelperProtocol.encodeRecovery(outcome)
            check(db.update("telegram_delivery_attempt", ContentValues().apply {
                put("reconciled_outcome", encoded)
            }, "id=1 AND attempt_id=?", arrayOf(attempt.attemptId)) == 1)
            db.update("telegram_conflicting_delivery", ContentValues().apply {
                put("resolution", "reconciled"); put("reconciled_outcome", encoded); putNull("last_error")
            }, "dedupe_key=?", arrayOf(attempt.dedupeKey))
            db.setTransactionSuccessful()
            return current.copy(reconciledOutcome = outcome)
        } finally { db.endTransaction() }
    }

    override fun restoreConflictingTelegramAttempt(): TelegramPersistedDeliveryAttempt? {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            readActiveTelegramDeliveryAttempt(db)?.let { db.setTransactionSuccessful(); return it }
            val row = db.rawQuery("SELECT dedupe_key, attempt_id, owner_id, sequence, event_type, payload, key_json " +
                "FROM telegram_conflicting_delivery WHERE recovered_at_ms IS NULL AND resolution='pending' " +
                "ORDER BY archived_at_ms, dedupe_key LIMIT 1", null).use { cursor ->
                if (!cursor.moveToFirst()) null else JSONObject().apply {
                    put("dedupe", cursor.getString(0)); put("attempt", cursor.getString(1))
                    put("owner", cursor.getString(2)); put("sequence", cursor.getLong(3))
                    put("event", cursor.getString(4)); put("payload", cursor.getString(5))
                    put("key", cursor.getString(6))
                }
            } ?: run { db.setTransactionSuccessful(); return null }
            val dedupe = row.getString("dedupe")
            if (deliveryFinished(db, dedupe)) {
                db.update("telegram_conflicting_delivery", ContentValues().apply {
                    put("recovered_at_ms", clockMs())
                    put("resolution", if (isUnconfirmed(db, dedupe)) "unconfirmed" else "confirmed_receipt")
                }, "dedupe_key=?", arrayOf(dedupe))
                db.setTransactionSuccessful()
                return null
            }
            val restored = try {
                val key = JSONObject(row.getString("key"))
                var entry = telegramMessageByDedupeKey(dedupe)
                if (entry == null) {
                    check(!row.isNull("payload")) { "Original Telegram recovery payload is unavailable" }
                    db.insertOrThrow("telegram_outbox", null, ContentValues().apply {
                        put("dedupe_key", dedupe); put("event_type", row.getString("event"))
                        put("payload", row.getString("payload")); put("created_at_ms", key.getLong("started_at_ms"))
                        put("next_attempt_at_ms", clockMs()); put("blocked", 1)
                    })
                    entry = checkNotNull(telegramMessageByDedupeKey(dedupe))
                }
                check(entry.eventType == row.getString("event")) { "Telegram recovery event identity changed" }
                TelegramPersistedDeliveryAttempt(row.getString("owner"), row.getString("attempt"),
                    row.getLong("sequence"), entry.id, dedupe, entry.eventType,
                    key.getString("request_digest"), key.getString("destination_digest"), key.getString("dedupe_ref"),
                    key.getString("bot_scope"), key.getLong("started_at_ms"), false)
            } catch (error: Exception) {
                if (error is android.database.sqlite.SQLiteException || error is InterruptedException) throw error
                db.update("telegram_conflicting_delivery", ContentValues().apply {
                    put("resolution", "source_unavailable"); put("last_error", error.stackTraceToString())
                }, "dedupe_key=?", arrayOf(dedupe))
                db.setTransactionSuccessful()
                return null
            }
            db.insertOrThrow("telegram_delivery_attempt", null, ContentValues().apply {
                put("id", 1); put("owner_id", restored.ownerId); put("attempt_id", restored.attemptId)
                put("sequence", restored.sequence); put("outbox_id", restored.outboxId)
                put("dedupe_key", restored.dedupeKey); put("event_type", restored.eventType)
                put("request_digest", restored.requestDigest); put("destination_digest", restored.destinationDigest)
                put("dedupe_ref", restored.dedupeRef); put("bot_scope", restored.botScope)
                put("started_at_ms", restored.startedAtMs); put("local_settled", 0)
            })
            db.update("telegram_conflicting_delivery", ContentValues().apply { put("resolution", "recovering") },
                "dedupe_key=?", arrayOf(dedupe))
            db.setTransactionSuccessful()
            return restored
        } finally { db.endTransaction() }
    }

    private fun ensureTelegramDeliveryOwner(db: SQLiteDatabase): String {
        db.rawQuery("SELECT owner_id FROM telegram_delivery_owner WHERE id = 1", emptyArray()).use { cursor ->
            if (cursor.moveToFirst()) return cursor.getString(0)
        }
        val ownerId = UUID.randomUUID().toString()
        db.insertOrThrow("telegram_delivery_owner", null, ContentValues().apply {
            put("id", 1)
            put("owner_id", ownerId)
            put("last_sequence", 0L)
        })
        return ownerId
    }

    private fun readActiveTelegramDeliveryAttempt(db: SQLiteDatabase): TelegramPersistedDeliveryAttempt? =
        db.rawQuery(
            "SELECT owner_id, attempt_id, sequence, outbox_id, dedupe_key, event_type, " +
                "request_digest, destination_digest, dedupe_ref, bot_scope, started_at_ms, local_settled, reconciled_outcome " +
                "FROM telegram_delivery_attempt WHERE id = 1",
            emptyArray()
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            TelegramPersistedDeliveryAttempt(
                ownerId = cursor.getString(0),
                attemptId = cursor.getString(1),
                sequence = cursor.getLong(2),
                outboxId = cursor.getLong(3),
                dedupeKey = cursor.getString(4),
                eventType = cursor.getString(5),
                requestDigest = cursor.getString(6),
                destinationDigest = cursor.getString(7),
                dedupeRef = cursor.getString(8),
                botScope = cursor.getString(9),
                startedAtMs = cursor.getLong(10),
                localSettled = cursor.getInt(11) != 0,
                reconciledOutcome = if (cursor.isNull(12)) null else
                    com.bydcollector.collector.telegram.TelegramHelperProtocol.decodeRecovery(cursor.getString(12))
            )
        }

    private fun requireDigest(value: String, label: String) {
        require(value.matches(Regex("[0-9a-f]{64}"))) { "Telegram $label must be lowercase SHA-256 hex" }
    }

    private fun isUnconfirmed(db: SQLiteDatabase, key: String): Boolean =
        db.rawQuery("SELECT 1 FROM telegram_unconfirmed_delivery WHERE dedupe_key=?", arrayOf(key))
            .use { it.moveToFirst() }

    private fun deliveryFinished(db: SQLiteDatabase, key: String): Boolean =
        telegramDeliveryReceipt(db, key) != null || isUnconfirmed(db, key)

    fun telegramDeliveryReceipt(dedupeKey: String): TelegramDeliveryReceipt? =
        telegramDeliveryReceipt(helper.readableDatabase, dedupeKey)

    private fun telegramDeliveryReceipt(db: SQLiteDatabase, dedupeKey: String): TelegramDeliveryReceipt? =
        db.rawQuery(TelegramDatabaseSql.RECEIPT_BY_KEY, arrayOf(dedupeKey)).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            TelegramDeliveryReceipt(
                dedupeKey = cursor.getString(0),
                eventType = cursor.getString(1),
                confirmedAtMs = cursor.getLong(2),
                telegramMessageId = if (cursor.isNull(3)) null else cursor.getLong(3)
            )
        }

    fun pruneTelegramDeliveryReceipts(nowMs: Long = clockMs()) {
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            pruneDeliveryReceipts(db, nowMs)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun markTelegramDelivered(id: Long, stateJson: String?, deliveredAtMs: Long = clockMs()) {
        val entry = queryTelegramMessage(
            """
                SELECT id, dedupe_key, event_type, payload, attempt_count, next_attempt_at_ms, blocked,
                       waits_for_summary_key, created_at_ms, failure_count, last_error, occurred_at_ms
                FROM telegram_outbox WHERE id = ? LIMIT 1
            """.trimIndent(),
            arrayOf(id.toString())
        ) ?: error("Telegram outbox row disappeared before delivery commit")
        markTelegramDelivered(entry, stateJson, deliveredAtMs = deliveredAtMs)
    }

    /** Settles a captured outbox entry even if retention already removed its row. */
    fun markTelegramDelivered(
        entry: TelegramOutboxEntry,
        stateJson: String?,
        telegramMessageId: Long? = null,
        deliveredAtMs: Long = clockMs()
    ): Boolean = recordTelegramDelivery(
        TelegramDeliveryReceipt(entry.dedupeKey, entry.eventType, deliveredAtMs, telegramMessageId),
        stateJson
    )

    /** Records success for queued or manual sends through one atomic, idempotent transaction. */
    fun recordTelegramDelivery(
        receipt: TelegramDeliveryReceipt,
        stateJson: String? = null
    ): Boolean {
        require(receipt.dedupeKey.isNotBlank()) { "Telegram dedupe key must not be blank" }
        require(receipt.eventType.isNotBlank()) { "Telegram event type must not be blank" }
        require(receipt.confirmedAtMs >= 0L) { "Telegram delivery time must not be negative" }
        require(receipt.telegramMessageId == null || receipt.telegramMessageId > 0L) {
            "Telegram message ID must be positive"
        }
        stateJson?.let { require(it.isNotBlank()) { "Telegram runtime state must not be blank" } }
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val statement = db.compileStatement(TelegramDatabaseSql.INSERT_DELIVERY_RECEIPT)
            val inserted = try {
                statement.bindString(1, receipt.dedupeKey)
                statement.bindString(2, receipt.eventType)
                statement.bindLong(3, receipt.confirmedAtMs)
                if (receipt.telegramMessageId == null) statement.bindNull(4)
                else statement.bindLong(4, receipt.telegramMessageId)
                statement.executeInsert() != -1L
            } finally {
                statement.close()
            }
            if (!inserted) {
                val existing = checkNotNull(telegramDeliveryReceipt(db, receipt.dedupeKey)) {
                    "Telegram receipt insert was ignored without an existing receipt"
                }
                check(existing.eventType == receipt.eventType) {
                    "Telegram dedupe key was reused for a different event type"
                }
                db.setTransactionSuccessful()
                return false
            }
            db.execSQL(TelegramDatabaseSql.DELETE_OUTBOX_BY_KEY, arrayOf(receipt.dedupeKey))
            clearDeliveredCommand(db, receipt.dedupeKey)
            db.execSQL(TelegramDatabaseSql.RELEASE_SUMMARY_DEPENDENTS, arrayOf(receipt.dedupeKey))
            stateJson?.let { saveTelegramRuntimeState(db, it, receipt.confirmedAtMs) }
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    override fun settleTelegramDeliverySuccess(
        attemptId: String,
        receipt: TelegramDeliveryReceipt,
        stateJson: String?
    ): Boolean {
        require(receipt.dedupeKey.isNotBlank()) { "Telegram dedupe key must not be blank" }
        require(receipt.eventType.isNotBlank()) { "Telegram event type must not be blank" }
        require(receipt.confirmedAtMs >= 0L) { "Telegram delivery time must not be negative" }
        require(receipt.telegramMessageId == null || receipt.telegramMessageId > 0L) {
            "Telegram message ID must be positive"
        }
        stateJson?.let { require(it.isNotBlank()) { "Telegram runtime state must not be blank" } }
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val attempt = requireActiveAttempt(db, attemptId)
            check(attempt.dedupeKey == receipt.dedupeKey && attempt.eventType == receipt.eventType) {
                "Telegram success receipt does not match the active attempt"
            }
            if (attempt.localSettled) {
                db.setTransactionSuccessful()
                return false
            }
            val statement = db.compileStatement(TelegramDatabaseSql.INSERT_DELIVERY_RECEIPT)
            val inserted = try {
                statement.bindString(1, receipt.dedupeKey)
                statement.bindString(2, receipt.eventType)
                statement.bindLong(3, receipt.confirmedAtMs)
                if (receipt.telegramMessageId == null) statement.bindNull(4)
                else statement.bindLong(4, receipt.telegramMessageId)
                statement.executeInsert() != -1L
            } finally {
                statement.close()
            }
            if (!inserted) {
                val existing = checkNotNull(telegramDeliveryReceipt(db, receipt.dedupeKey)) {
                    "Telegram receipt insert was ignored without an existing receipt"
                }
                check(existing.eventType == receipt.eventType &&
                    (existing.telegramMessageId == null || receipt.telegramMessageId == null ||
                        existing.telegramMessageId == receipt.telegramMessageId)) {
                    "Telegram delivery receipt conflicts with the persisted receipt"
                }
            }
            check(db.delete("telegram_outbox", "id = ? AND dedupe_key = ?", arrayOf(
                attempt.outboxId.toString(), receipt.dedupeKey
            )) == 1) { "Telegram outbox row disappeared before local success settlement" }
            clearDeliveredCommand(db, receipt.dedupeKey)
            db.execSQL(TelegramDatabaseSql.RELEASE_SUMMARY_DEPENDENTS, arrayOf(receipt.dedupeKey))
            stateJson?.let { saveTelegramRuntimeState(db, it, receipt.confirmedAtMs) }
            check(db.update(
                "telegram_delivery_attempt",
                ContentValues().apply { put("local_settled", 1) },
                "id = 1 AND attempt_id = ? AND local_settled = 0",
                arrayOf(attemptId)
            ) == 1) { "Telegram delivery attempt changed before local success settlement" }
            db.setTransactionSuccessful()
            return inserted
        } finally {
            db.endTransaction()
        }
    }

    private fun clearDeliveredCommand(db: SQLiteDatabase, key: String) {
        if (!key.startsWith("command:")) return
        db.execSQL("UPDATE telegram_command_inbox SET state='delivered', last_error=NULL, template=NULL, payload=NULL " +
            "WHERE 'command:' || scope || ':' || update_id=?", arrayOf(key))
    }

    override fun settleTelegramDeliveryFailure(
        attemptId: String,
        error: String,
        attemptedAtMs: Long,
        nextAttemptAtMs: Long?,
        unconfirmed: Boolean
    ): Boolean {
        require(error.isNotBlank()) { "Telegram failure detail must not be blank" }
        require(attemptedAtMs >= 0L && (nextAttemptAtMs == null || nextAttemptAtMs >= 0L)) {
            "Telegram failure time must not be negative"
        }
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            val attempt = requireActiveAttempt(db, attemptId)
            if (attempt.localSettled) {
                db.setTransactionSuccessful()
                return false
            }
            val current = queryTelegramMessage(
                db,
                "SELECT id, dedupe_key, event_type, payload, attempt_count, next_attempt_at_ms, blocked, " +
                    "waits_for_summary_key, created_at_ms, failure_count, last_error, occurred_at_ms " +
                    "FROM telegram_outbox WHERE id = ? AND dedupe_key = ? LIMIT 1",
                arrayOf(attempt.outboxId.toString(), attempt.dedupeKey)
            ) ?: error("Telegram outbox row disappeared before local failure settlement")
            val diagnostic = error.truncateForStorage(MAX_ERROR_TEXT_LENGTH)
            val identity = arrayOf(attempt.outboxId.toString(), attempt.dedupeKey)
            val changed = if (unconfirmed) {
                // Keep the dedupe key without creating a success receipt or a row that credentials can unblock.
                check(nextAttemptAtMs == null)
                db.insertOrThrow("telegram_unconfirmed_delivery", null, ContentValues().apply {
                    put("dedupe_key", attempt.dedupeKey)
                    put("event_type", attempt.eventType)
                    put("attempted_at_ms", attemptedAtMs)
                    put("diagnostic", diagnostic)
                })
                if (attempt.dedupeKey.startsWith("command:")) {
                    db.execSQL("UPDATE telegram_command_inbox SET state='unconfirmed', last_error=?, template=NULL, payload=NULL " +
                        "WHERE 'command:' || scope || ':' || update_id=?", arrayOf(diagnostic, attempt.dedupeKey))
                }
                db.execSQL(TelegramDatabaseSql.RELEASE_SUMMARY_DEPENDENTS, arrayOf(attempt.dedupeKey))
                db.delete("telegram_outbox", "id = ? AND dedupe_key = ?", identity)
            } else {
                check(current.failureCount < Int.MAX_VALUE) { "Telegram failure count exhausted" }
                db.update("telegram_outbox", ContentValues().apply {
                    put("failure_count", current.failureCount + 1)
                    put("last_attempt_at_ms", attemptedAtMs)
                    put("last_error", diagnostic)
                    if (nextAttemptAtMs == null) put("blocked", 1)
                    else {
                        put("next_attempt_at_ms", nextAttemptAtMs)
                        put("blocked", 0)
                    }
                }, "id = ? AND dedupe_key = ?", identity)
            }
            check(changed == 1) { "Telegram outbox row changed before local failure settlement" }
            check(db.update(
                "telegram_delivery_attempt",
                ContentValues().apply { put("local_settled", 1) },
                "id = 1 AND attempt_id = ? AND local_settled = 0",
                arrayOf(attemptId)
            ) == 1) { "Telegram delivery attempt changed before local failure settlement" }
            db.setTransactionSuccessful()
            return true
        } finally {
            db.endTransaction()
        }
    }

    private fun requireActiveAttempt(db: SQLiteDatabase, attemptId: String): TelegramPersistedDeliveryAttempt {
        val attempt = checkNotNull(readActiveTelegramDeliveryAttempt(db)) {
            "Telegram delivery attempt disappeared before local settlement"
        }
        check(attempt.attemptId == attemptId) { "Telegram result does not match the active attempt" }
        return attempt
    }

    private fun pruneDeliveryReceipts(db: SQLiteDatabase, nowMs: Long) {
        db.execSQL("DELETE FROM telegram_unconfirmed_delivery WHERE attempted_at_ms < ? " +
            "AND NOT EXISTS (SELECT 1 FROM telegram_delivery_attempt a " +
            "WHERE a.dedupe_key = telegram_unconfirmed_delivery.dedupe_key)",
            arrayOf(nowMs - TelegramDatabaseHelper.RETENTION_MS))
        db.execSQL(
            TelegramDatabaseSql.PRUNE_DELIVERY_RECEIPTS,
            arrayOf(nowMs - TelegramDatabaseHelper.RETENTION_MS)
        )
    }

    override fun markTelegramRetry(
        id: Long,
        error: String,
        attemptedAtMs: Long,
        nextAttemptAtMs: Long
    ) {
        helper.writableDatabase.execSQL(
            """
            UPDATE telegram_outbox
            SET attempt_count = attempt_count + 1,
                failure_count = failure_count + 1,
                last_attempt_at_ms = ?,
                next_attempt_at_ms = ?,
                last_error = ?,
                blocked = 0
            WHERE id = ?
            """.trimIndent(),
            arrayOf(
                attemptedAtMs,
                nextAttemptAtMs,
                error.truncateForStorage(MAX_ERROR_TEXT_LENGTH),
                id
            )
        )
    }

    override fun markTelegramBlocked(id: Long, error: String, attemptedAtMs: Long) {
        helper.writableDatabase.execSQL(
            """
            UPDATE telegram_outbox
            SET attempt_count = attempt_count + 1,
                failure_count = failure_count + 1,
                last_attempt_at_ms = ?,
                last_error = ?,
                blocked = 1
            WHERE id = ?
            """.trimIndent(),
            arrayOf(
                attemptedAtMs,
                error.truncateForStorage(MAX_ERROR_TEXT_LENGTH),
                id
            )
        )
    }

    fun unblockTelegramMessages(nowMs: Long = clockMs()) {
        helper.writableDatabase.execSQL(
            """
            UPDATE telegram_outbox
            SET blocked = 0,
                next_attempt_at_ms = MAX(next_attempt_at_ms, ?)
            WHERE blocked = 1 AND NOT EXISTS (
                SELECT 1 FROM telegram_conflicting_delivery q WHERE q.dedupe_key = telegram_outbox.dedupe_key
                    AND q.recovered_at_ms IS NULL
            )
            """.trimIndent(),
            arrayOf(nowMs)
        )
    }

    /** Returns the durable server cooldown for one bot scope, binding legacy state once. */
    override fun telegramServerNotBefore(botScope: String): Long {
        val scope = botScope.trim().takeIf(String::isNotEmpty) ?: return 0L
        // The common steady state has no unclaimed migration row.  Keep that
        // read path read-only; only the one-time legacy bind needs a write lock.
        val readable = helper.readableDatabase
        if (senderGateDeadline(readable, TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE) == null) {
            return senderGateDeadline(readable, scope) ?: 0L
        }
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            bindLegacyCooldown(db, scope)
            val deadline = senderGateDeadline(db, scope) ?: 0L
            db.setTransactionSuccessful()
            return deadline
        } finally {
            db.endTransaction()
        }
    }

    /** Extends a bot's server cooldown monotonically and keeps expired bot history bounded. */
    override fun extendTelegramServerNotBefore(botScope: String, notBeforeMs: Long) {
        val scope = botScope.trim().takeIf(String::isNotEmpty) ?: return
        if (scope == TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE) return
        val requested = notBeforeMs.coerceAtLeast(0L)
        val db = helper.writableDatabase
        db.beginTransactionNonExclusive()
        try {
            bindLegacyCooldown(db, scope)
            val current = senderGateDeadline(db, scope)
            if (current == null) {
                db.insertWithOnConflict(
                    "telegram_sender_gate",
                    null,
                    ContentValues().apply {
                        put("bot_scope", scope)
                        put("not_before_ms", requested)
                    },
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            } else if (requested > current) {
                db.update(
                    "telegram_sender_gate",
                    ContentValues().apply { put("not_before_ms", requested) },
                    "bot_scope = ?",
                    arrayOf(scope)
                )
            }
            pruneExpiredSenderGates(db, clockMs(), scope)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Makes only transport-failed, unblocked rows immediately eligible after network recovery.
     * Historical attempt_count is intentionally untouched; failure_count is the retry streak.
     */
    override fun expediteNetworkRetries(nowMs: Long, excludeIds: Set<Long>): Int {
        val selection = StringBuilder(
            "blocked = 0 AND (next_attempt_at_ms > ? OR failure_count > 0) AND (last_error = ? OR last_error GLOB ?)"
        )
        // GLOB keeps the prefix case-sensitive; SQLite LIKE is ASCII
        // case-insensitive unless a connection-wide PRAGMA changes it.
        val args = mutableListOf(nowMs.toString(), "network_error", "network_error:*")
        if (excludeIds.isNotEmpty()) {
            selection.append(" AND id NOT IN (")
            // IDs originate from SQLite rows and are numeric by type.  Using
            // numeric literals keeps this safe for a recovery set at or above
            // SQLite's 999 bind-parameter limit.
            selection.append(excludeIds.joinToString(",") { it.toString() })
            selection.append(')')
        }
        return helper.writableDatabase.update(
            "telegram_outbox",
            ContentValues().apply {
                put("failure_count", 0)
                put("next_attempt_at_ms", nowMs)
            },
            selection.toString(),
            args.toTypedArray()
        )
    }

    private fun senderGateDeadline(db: SQLiteDatabase, botScope: String): Long? = db.rawQuery(
        "SELECT not_before_ms FROM telegram_sender_gate WHERE bot_scope = ? LIMIT 1",
        arrayOf(botScope)
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }

    /** Must be called inside the same write transaction as the first bot-scope lookup. */
    private fun bindLegacyCooldown(db: SQLiteDatabase, botScope: String) {
        if (botScope == TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE) return
        val legacy = senderGateDeadline(db, TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE) ?: return
        val current = senderGateDeadline(db, botScope)
        if (current == null) {
            db.insertWithOnConflict(
                "telegram_sender_gate",
                null,
                ContentValues().apply {
                    put("bot_scope", botScope)
                    put("not_before_ms", legacy)
                },
                SQLiteDatabase.CONFLICT_IGNORE
            )
        } else if (legacy > current) {
            db.update(
                "telegram_sender_gate",
                ContentValues().apply { put("not_before_ms", legacy) },
                "bot_scope = ?",
                arrayOf(botScope)
            )
        }
        // The deadline has been transferred to the first real bot scope.  No
        // row deadline is discarded: the larger value is retained above.
        db.delete(
            "telegram_sender_gate",
            "bot_scope = ?",
            arrayOf(TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE)
        )
    }

    private fun pruneExpiredSenderGates(db: SQLiteDatabase, nowMs: Long, protectedScope: String) {
        val count = db.rawQuery(
            "SELECT COUNT(*) FROM telegram_sender_gate WHERE bot_scope <> ?",
            arrayOf(TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE)
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
        if (count <= TelegramDatabaseHelper.MAX_SERVER_GATE_HISTORY) return
        db.delete(
            "telegram_sender_gate",
            "bot_scope <> ? AND bot_scope <> ? AND not_before_ms <= ?",
            arrayOf(
                TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE,
                protectedScope,
                nowMs.toString()
            )
        )
    }

    private fun protectedIdFilter(ids: Set<Long>): Pair<String, Array<String>> {
        if (ids.isEmpty()) return "" to emptyArray()
        require(ids.all { it > 0L }) { "Protected Telegram outbox IDs must be positive" }
        return " AND id NOT IN (${ids.joinToString(",") { "?" }})" to
            ids.map { it.toString() }.toTypedArray()
    }

    fun telegramRuntimeState(): String? = helper.readableDatabase.rawQuery(
        "SELECT state_json FROM telegram_runtime_state WHERE id = 1",
        emptyArray()
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    @Synchronized
    fun loadTelegramRuntimeState(onRecovery: (Exception, String) -> Unit): TelegramEventState {
        val db = helper.writableDatabase
        var recovery: Pair<Exception, String>? = null
        val state: TelegramEventState
        db.beginTransaction()
        try {
            val raw = telegramRuntimeState()
            state = try { TelegramEventState.fromJson(raw) } catch (error: Exception) {
                try {
                    val original = checkNotNull(raw)
                    val directory = java.io.File(databaseFile().parentFile, "telegram-state-recovery")
                    com.bydcollector.collector.util.DurableFiles.ensureDirectory(directory)
                    val evidence = java.io.File(directory,
                        "${com.bydcollector.collector.diagnostics.diagnosticSha256(original)}.json")
                    com.bydcollector.collector.util.DurableFiles.write(evidence,
                        org.json.JSONObject().put("state", original)
                            .put("error", error.stackTraceToString()).toString().toByteArray(Charsets.UTF_8))
                    // Never persist a fresh detector in place of an unreadable document.
                    val document = org.json.JSONObject(original)
                    require(document.has("detectorTiming") || document.has("recoveryBaselines")) {
                        "Telegram state damage is outside the recoverable timing section"
                    }
                    val recovered = TelegramEventState.recoverJson(original)
                    saveTelegramRuntimeState(db, recovered.toJson(), clockMs())
                    recovery = error to evidence.name
                    recovered
                } catch (recoveryError: Exception) {
                    error.addSuppressed(recoveryError)
                    throw error
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        recovery?.let { onRecovery(it.first, it.second) }
        return state
    }

    /** Reads only bounded, redacted delivery metadata; payloads and errors never leave this store. */
    @Synchronized
    internal fun diagnosticSnapshot(limit: Int = 64): TelegramDiagnosticSnapshot {
        require(limit in 1..64) { "Diagnostic Telegram row limit must be 1..64" }
        val db = helper.readableDatabase
        var runtimePresent = false
        var runtimeUpdatedAtMs: Long? = null
        var pendingTripId: String? = null
        var pendingPowerSessionId: String? = null
        var summaryDelivered = false
        var runtimeValid = true
        db.rawQuery(
            "SELECT state_json, updated_at_ms FROM telegram_runtime_state WHERE id = 1",
            emptyArray()
        ).use { cursor ->
            if (cursor.moveToFirst()) {
                runtimePresent = true
                runtimeUpdatedAtMs = cursor.getLong(1)
                val stateJson = cursor.getString(0)
                val state = TelegramEventState.fromJsonOrNull(stateJson)
                runtimeValid = state != null
                pendingTripId = state?.pendingPowerOffLocationTripId
                pendingPowerSessionId = state?.pendingPowerOffLocationPowerSessionId
                summaryDelivered = state?.pendingPowerOffLocationSummaryDelivered == true
            }
        }
        val relevantWhere = "(event_type = ? OR waits_for_summary_key IS NOT NULL)"
        val relevantArgs = arrayOf("trip_summary")
        val outboxTotal = db.rawQuery("SELECT COUNT(*) FROM telegram_outbox", emptyArray()).use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
        val relevantTotal = db.rawQuery(
            "SELECT COUNT(*) FROM telegram_outbox WHERE $relevantWhere",
            relevantArgs
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else 0L }
        val rows = queryDiagnosticRows(
            db,
            "WHERE $relevantWhere ORDER BY id DESC LIMIT ?",
            arrayOf("trip_summary", limit.toString())
        ).toMutableList()
        val pendingKeys = pendingTripId?.takeIf(String::isNotBlank)?.let {
            listOf("$it:summary", "$it:location")
        }.orEmpty()
        if (pendingKeys.isNotEmpty()) {
            val placeholders = pendingKeys.joinToString(",") { "?" }
            val targeted = queryDiagnosticRows(
                db,
                "WHERE dedupe_key IN ($placeholders) ORDER BY id DESC",
                pendingKeys.toTypedArray()
            )
            targeted.forEach { row ->
                if (rows.none { it.id == row.id }) {
                    if (rows.size >= limit) rows.removeAt(rows.lastIndex)
                    rows += row
                }
            }
            rows.sortByDescending { it.id }
        }
        return TelegramDiagnosticSnapshot(
            status = "ok",
            runtimeStatePresent = runtimePresent,
            runtimeStateValid = runtimeValid,
            runtimeStateUpdatedAtMs = runtimeUpdatedAtMs,
            pendingPowerOffLocationTripId = pendingTripId,
            pendingPowerOffLocationPowerSessionId = pendingPowerSessionId,
            pendingPowerOffLocationSummaryDelivered = summaryDelivered,
            outboxTotal = outboxTotal,
            relevantRowsTotal = relevantTotal,
            rows = rows,
            rowsTruncated = relevantTotal > rows.size
        )
    }

    private fun queryDiagnosticRows(
        db: SQLiteDatabase,
        suffix: String,
        args: Array<String>
    ): List<TelegramDiagnosticRow> = db.rawQuery(
        "SELECT id, dedupe_key, event_type, created_at_ms, next_attempt_at_ms, attempt_count, blocked, waits_for_summary_key FROM telegram_outbox $suffix",
        args
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) {
                add(
                    TelegramDiagnosticRow(
                        id = cursor.getLong(0),
                        dedupeKey = cursor.getString(1),
                        eventType = cursor.getString(2),
                        createdAtMs = cursor.getLong(3),
                        nextAttemptAtMs = cursor.getLong(4),
                        attemptCount = cursor.getInt(5),
                        blocked = cursor.getInt(6) != 0,
                        waitsForSummaryKey = if (cursor.isNull(7)) null else cursor.getString(7)
                    )
                )
            }
        }
    }

    fun verifyRuntimeState(): Boolean = helper.readableDatabase.rawQuery(
        "SELECT state_json, updated_at_ms FROM telegram_runtime_state WHERE id = 1",
        emptyArray()
    ).use { cursor ->
        if (!cursor.moveToFirst()) true
        else !cursor.isNull(0) && !cursor.isNull(1) &&
            cursor.getString(0).isNotBlank() && cursor.getLong(1) >= 0L &&
            TelegramEventState.fromJsonOrNull(cursor.getString(0)) != null
    }

    fun saveTelegramRuntimeState(stateJson: String, nowMs: Long = clockMs()) {
        require(stateJson.isNotBlank()) { "Telegram runtime state must not be blank" }
        saveTelegramRuntimeState(helper.writableDatabase, stateJson, nowMs)
    }

    private fun saveTelegramRuntimeState(db: SQLiteDatabase, stateJson: String, nowMs: Long) {
        db.replaceOrThrow(
            "telegram_runtime_state",
            null,
            ContentValues().apply {
                put("id", 1)
                put("state_json", stateJson)
                put("updated_at_ms", nowMs)
            }
        )
    }

    /** Import the bounded Main snapshot and commit its completion marker atomically. */
    @Synchronized
    fun importLegacySnapshot(
        snapshot: TelegramLegacySnapshot,
        nowMs: Long = clockMs()
    ): TelegramMigrationResult {
        return try {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                // The sidecar marker is authoritative even when Main is temporarily
                // unreadable or has already been cleaned/archived.
                val marker = mainImportMarker(db)
                if (marker.complete) {
                    val copiedCount = countOutbox(db)
                    val cleanupVerified = snapshot.completedImportCleanupVerified(
                        exactSidecarSnapshot = snapshot.validForImport &&
                            !snapshot.provenEmpty &&
                            exactSnapshot(db, snapshot, nowMs)
                    )
                    db.setTransactionSuccessful()
                    return TelegramMigrationResult(
                        status = TelegramMigrationResult.Status.ALREADY_COMPLETE,
                        copiedOutboxCount = copiedCount,
                        expectedOutboxCount = snapshot.outbox.size,
                        stateCopied = marker.importedStatePresent,
                        errorMessage = if (cleanupVerified) null else "Completed Telegram migration is authoritative; legacy cleanup is not verified",
                        sidecarVerified = true,
                        cleanupVerified = cleanupVerified
                    )
                }
                if (!snapshot.validForImport || snapshot.outbox.size > TelegramDatabaseHelper.MAX_PENDING || snapshot.runtimeStateJson?.isBlank() == true) {
                    return TelegramMigrationResult(
                        status = TelegramMigrationResult.Status.SKIPPED_INVALID,
                        expectedOutboxCount = snapshot.outbox.size,
                        errorMessage = snapshot.readError ?: "Legacy Telegram snapshot is invalid"
                    )
                }
                if ((snapshot.runtimeStateJson == null) != (snapshot.runtimeStateUpdatedAtMs == null) ||
                    snapshot.runtimeStateUpdatedAtMs?.let { it < 0L } == true
                ) {
                    return TelegramMigrationResult(
                        status = TelegramMigrationResult.Status.SKIPPED_INVALID,
                        expectedOutboxCount = snapshot.outbox.size,
                        errorMessage = "Legacy Telegram runtime-state timestamp is invalid"
                    )
                }
                snapshot.outbox.firstOrNull { invalidLegacyRow(it) }?.let { row ->
                    return TelegramMigrationResult(
                        status = TelegramMigrationResult.Status.SKIPPED_INVALID,
                        expectedOutboxCount = snapshot.outbox.size,
                        errorMessage = "Legacy Telegram outbox row ${row.id} is invalid"
                    )
                }
                snapshot.runtimeStateJson?.let { state ->
                    if (TelegramEventState.fromJsonOrNull(state) == null) {
                        return TelegramMigrationResult(
                            status = TelegramMigrationResult.Status.SKIPPED_INVALID,
                            expectedOutboxCount = snapshot.outbox.size,
                            errorMessage = "Legacy Telegram runtime state is not parseable"
                        )
                    }
                }

                // A previous process may have inserted rows before dying. IGNORE
                // makes replay safe; the count checks below reject partial/corrupt copies.
                snapshot.outbox.forEach { row ->
                    db.insertWithOnConflict(
                        "telegram_outbox",
                        null,
                        row.toContentValues(),
                        SQLiteDatabase.CONFLICT_IGNORE
                    )
                }
                legacyRateLimitedDeadline(snapshot)?.let { deadline ->
                    seedLegacyCooldown(db, deadline)
                }
                snapshot.runtimeStateJson?.let { state ->
                    db.insertWithOnConflict(
                        "telegram_runtime_state",
                        null,
                        ContentValues().apply {
                            put("id", 1)
                            put("state_json", state)
                            put("updated_at_ms", snapshot.runtimeStateUpdatedAtMs ?: nowMs)
                        },
                        SQLiteDatabase.CONFLICT_REPLACE
                    )
                }
                val copiedCount = countOutbox(db)
                check(copiedCount == snapshot.outbox.size) {
                    "Telegram outbox migration copied $copiedCount/${snapshot.outbox.size} rows"
                }
                check(exactRuntimeState(db, snapshot, nowMs)) {
                    "Telegram runtime state migration verification failed"
                }
                val stateCopied = snapshot.runtimeStateJson != null
                check(exactSnapshot(db, snapshot, nowMs)) {
                    "Telegram outbox migration column verification failed"
                }
                db.update(
                    "telegram_migration_state",
                    ContentValues().apply {
                        put("main_import_complete", 1)
                        put("imported_outbox_count", copiedCount)
                        put("imported_state_present", if (stateCopied) 1 else 0)
                        put("completed_at_ms", nowMs)
                    },
                    "id = 1",
                    emptyArray()
                ).also { check(it == 1) { "Telegram migration marker is missing" } }
                db.setTransactionSuccessful()
                return TelegramMigrationResult(
                    status = TelegramMigrationResult.Status.COMMITTED,
                    copiedOutboxCount = copiedCount,
                    expectedOutboxCount = snapshot.outbox.size,
                    stateCopied = stateCopied
                )
            } finally {
                db.endTransaction()
            }
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            TelegramMigrationResult(
                status = TelegramMigrationResult.Status.FAILED,
                expectedOutboxCount = snapshot.outbox.size,
                errorMessage = error.message ?: error::class.java.simpleName
            )
        }
    }

    fun migrateFromMain(mainStore: TelemetryStore, nowMs: Long = clockMs()): TelegramMigrationResult =
        importLegacySnapshot(mainStore.readLegacyTelegramSnapshot(), nowMs)

    fun isMainImportComplete(): Boolean = helper.readableDatabase.rawQuery(
        "SELECT main_import_complete FROM telegram_migration_state WHERE id = 1",
        emptyArray()
    ).use { cursor -> cursor.moveToFirst() && cursor.getInt(0) == 1 }

    private fun mainImportMarker(db: SQLiteDatabase): MainImportMarker = db.rawQuery(
        "SELECT main_import_complete, imported_state_present " +
            "FROM telegram_migration_state WHERE id = 1",
        emptyArray()
    ).use { cursor ->
        if (!cursor.moveToFirst()) MainImportMarker(false, false)
        else MainImportMarker(
            complete = cursor.getInt(0) == 1,
            importedStatePresent = cursor.getInt(1) == 1
        )
    }

    private data class MainImportMarker(
        val complete: Boolean,
        val importedStatePresent: Boolean
    )

    private fun countOutbox(): Int = countOutbox(helper.readableDatabase)

    private fun countOutbox(db: SQLiteDatabase): Int = db.rawQuery(
        "SELECT COUNT(*) FROM telegram_outbox", emptyArray()
    ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }

    private fun telegramMessageExists(db: SQLiteDatabase, dedupeKey: String): Boolean = db.rawQuery(
        "SELECT 1 FROM telegram_outbox WHERE dedupe_key = ? LIMIT 1",
        arrayOf(dedupeKey)
    ).use { cursor -> cursor.moveToFirst() }

    private fun invalidLegacyRow(row: TelegramLegacyOutboxRow): Boolean =
        row.id <= 0L || row.dedupeKey.isBlank() || row.eventType.isBlank() || row.payload.isBlank() ||
            row.createdAtMs < 0L || row.nextAttemptAtMs < 0L || row.attemptCount < 0 ||
            row.lastAttemptAtMs?.let { it < 0L } == true || row.blockedCode !in 0..1

    private fun exactSnapshot(
        db: SQLiteDatabase,
        snapshot: TelegramLegacySnapshot,
        nowMs: Long
    ): Boolean {
        if (countOutbox(db) != snapshot.outbox.size) return false
        if (!snapshot.outbox.all { row -> exactOutboxRow(db, row) }) return false
        return exactRuntimeState(db, snapshot, nowMs)
    }

    private fun exactOutboxRow(db: SQLiteDatabase, row: TelegramLegacyOutboxRow): Boolean = db.rawQuery(
        """
        SELECT dedupe_key, event_type, payload, created_at_ms, next_attempt_at_ms,
               attempt_count, last_attempt_at_ms, last_error, blocked
        FROM telegram_outbox WHERE id = ?
        """.trimIndent(),
        arrayOf(row.id.toString())
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use false
        cursor.getString(0) == row.dedupeKey &&
            cursor.getString(1) == row.eventType &&
            cursor.getString(2) == row.payload &&
            cursor.getLong(3) == row.createdAtMs &&
            cursor.getLong(4) == row.nextAttemptAtMs &&
            cursor.getInt(5) == row.attemptCount &&
            (if (cursor.isNull(6)) null else cursor.getLong(6)) == row.lastAttemptAtMs &&
            (if (cursor.isNull(7)) null else cursor.getString(7)) == row.lastError &&
            cursor.getInt(8) == row.blockedCode
    }

    private fun exactRuntimeState(
        db: SQLiteDatabase,
        snapshot: TelegramLegacySnapshot,
        nowMs: Long
    ): Boolean {
        val expected = snapshot.runtimeStateJson
        val expectedTimestamp = snapshot.runtimeStateUpdatedAtMs ?: nowMs
        return db.rawQuery(
            "SELECT state_json, updated_at_ms FROM telegram_runtime_state WHERE id = 1",
            emptyArray()
        ).use { cursor ->
            if (expected == null) {
                !cursor.moveToFirst()
            } else {
                cursor.moveToFirst() && cursor.getString(0) == expected && cursor.getLong(1) == expectedTimestamp
            }
        }
    }

    private fun TelegramLegacyOutboxRow.toContentValues() = ContentValues().apply {
        put("id", id)
        put("dedupe_key", dedupeKey)
        put("event_type", eventType)
        put("payload", payload)
        put("created_at_ms", createdAtMs)
        put("next_attempt_at_ms", nextAttemptAtMs)
        put("attempt_count", attemptCount)
        if (lastAttemptAtMs == null) putNull("last_attempt_at_ms") else put("last_attempt_at_ms", lastAttemptAtMs)
        if (lastError == null) putNull("last_error") else put("last_error", lastError)
        put("blocked", if (blocked) 1 else 0)
        // Main has no separate retry-streak column; preserve its historical
        // attempt count as the initial failure streak during the cutover.
        put("failure_count", attemptCount)
    }

    private fun legacyRateLimitedDeadline(snapshot: TelegramLegacySnapshot): Long? = snapshot.outbox
        .asSequence()
        .filter { row ->
            row.lastError == "rate_limited" ||
                row.lastError?.startsWith("rate_limited:") == true
        }
        .map { it.nextAttemptAtMs }
        .maxOrNull()

    private fun seedLegacyCooldown(db: SQLiteDatabase, deadline: Long) {
        val current = senderGateDeadline(db, TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE)
        if (current == null) {
            db.insertWithOnConflict(
                "telegram_sender_gate",
                null,
                ContentValues().apply {
                    put("bot_scope", TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE)
                    put("not_before_ms", deadline)
                },
                SQLiteDatabase.CONFLICT_IGNORE
            )
        } else if (deadline > current) {
            db.update(
                "telegram_sender_gate",
                ContentValues().apply { put("not_before_ms", deadline) },
                "bot_scope = ?",
                arrayOf(TelegramDatabaseHelper.LEGACY_UNCLAIMED_BOT_SCOPE)
            )
        }
    }

    private fun String.truncateForStorage(maxLength: Int): String {
        if (length <= maxLength) return this
        return take(maxLength) + "...[truncated ${length - maxLength} chars]"
    }

    companion object {
        private const val MAX_ERROR_TEXT_LENGTH =
            com.bydcollector.collector.telegram.TelegramHelperProtocol.MAX_DIAGNOSTIC_CHARS + 1_024
    }
}
