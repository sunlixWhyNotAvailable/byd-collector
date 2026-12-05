package com.bydcollector.collector.data.local

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.bydcollector.collector.telegram.TelegramCommand

internal data class TelegramCommandRequest(val scope: String, val updateId: Long, val command: TelegramCommand,
    val receivedAt: Long, val template: String?, val payload: String?) {
    val dedupeKey get() = "command:$scope:$updateId"
}

/** Shares the Telegram sidecar transaction boundary; no credentials or incoming text are retained. */
internal class TelegramCommandStore(private val helper: TelegramDatabaseHelper) {
    fun unblockLocalGates(scope: String) {
        helper.writableDatabase.execSQL("UPDATE telegram_outbox SET blocked=0, next_attempt_at_ms=? " +
            "WHERE dedupe_key LIKE ? AND last_error IN ('commands_disabled','command_destination_changed')",
            arrayOf(System.currentTimeMillis(), "command:$scope:%"))
        DurableSqlite.barrier(helper.writableDatabase)
    }

    fun queueSize(): Long = helper.readableDatabase.rawQuery("SELECT COUNT(*) FROM telegram_outbox", null)
        .use { check(it.moveToFirst()); it.getLong(0) }

    fun offset(bot: String): Long = helper.readableDatabase.rawQuery(
        "SELECT next_update FROM telegram_command_cursor WHERE bot_scope=?", arrayOf(bot)
    ).use { if (it.moveToFirst()) it.getLong(0) else 0L }

    fun registerScope(scope: String, since: Long): Long {
        helper.writableDatabase.insertWithOnConflict("telegram_command_scope", null, ContentValues().apply {
            put("scope", scope); put("since_ms", since)
        }, SQLiteDatabase.CONFLICT_IGNORE)
        return helper.readableDatabase.rawQuery("SELECT since_ms FROM telegram_command_scope WHERE scope=?", arrayOf(scope))
            .use { check(it.moveToFirst()); it.getLong(0) }
    }

    fun accept(bot: String, nextOffset: Long, requests: List<TelegramCommandRequest>, commitFence: (((() -> Unit)) -> Unit)? = null) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            requests.forEach { request -> db.insertWithOnConflict("telegram_command_inbox", null, ContentValues().apply {
                put("scope", request.scope); put("update_id", request.updateId); put("command", request.command.name)
                put("received_at", request.receivedAt); put("template", request.template); put("state", "pending")
            }, SQLiteDatabase.CONFLICT_IGNORE) }
            db.execSQL("INSERT OR IGNORE INTO telegram_command_cursor(bot_scope,next_update) VALUES(?,?)", arrayOf(bot, nextOffset))
            db.execSQL("UPDATE telegram_command_cursor SET next_update=MAX(next_update,?) WHERE bot_scope=?", arrayOf(nextOffset, bot))
            if (commitFence == null) db.setTransactionSuccessful() else commitFence { db.setTransactionSuccessful() }
        } finally { db.endTransaction() }
        DurableSqlite.barrier(db)
    }

    fun pending(scope: String): TelegramCommandRequest? = helper.readableDatabase.rawQuery(
        "SELECT update_id,command,received_at,template,payload FROM telegram_command_inbox WHERE scope=? AND state='pending' AND next_attempt<=strftime('%s','now')*1000 ORDER BY update_id LIMIT 1",
        arrayOf(scope)
    ).use { if (!it.moveToFirst()) null else TelegramCommandRequest(scope, it.getLong(0),
        TelegramCommand.valueOf(it.getString(1)), it.getLong(2), if (it.isNull(3)) null else it.getString(3),
        if (it.isNull(4)) null else it.getString(4)) }

    fun freeze(request: TelegramCommandRequest, payload: String) {
        require(payload.isNotBlank())
        helper.writableDatabase.update("telegram_command_inbox", ContentValues().apply { put("payload", payload) },
            "scope=? AND update_id=? AND payload IS NULL", arrayOf(request.scope, request.updateId.toString()))
        DurableSqlite.barrier(helper.writableDatabase)
    }

    fun postpone(request: TelegramCommandRequest, diagnostic: String) {
        helper.writableDatabase.update("telegram_command_inbox", ContentValues().apply {
            put("last_error", diagnostic); put("next_attempt", System.currentTimeMillis() + 30_000)
        }, "scope=? AND update_id=?", arrayOf(request.scope, request.updateId.toString()))
        DurableSqlite.barrier(helper.writableDatabase)
    }

    fun diagnostics(): List<String> = helper.readableDatabase.rawQuery(
        "SELECT state,COUNT(*),MIN(received_at),MAX(received_at) FROM telegram_command_inbox GROUP BY state", null
    ).use { buildList { while (it.moveToNext()) add("telegram_commands state=${it.getString(0)} count=${it.getLong(1)} first_ms=${it.getLong(2)} last_ms=${it.getLong(3)}") } }

    companion object {
        fun create(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS telegram_command_cursor(bot_scope TEXT PRIMARY KEY,next_update INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS telegram_command_scope(scope TEXT PRIMARY KEY,since_ms INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS telegram_command_inbox(scope TEXT NOT NULL,update_id INTEGER NOT NULL,command TEXT NOT NULL," +
                "received_at INTEGER NOT NULL,template TEXT,payload TEXT,state TEXT NOT NULL,next_attempt INTEGER NOT NULL DEFAULT 0,last_error TEXT,PRIMARY KEY(scope,update_id))")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_telegram_command_pending ON telegram_command_inbox(scope,state,update_id)")
        }
    }
}
