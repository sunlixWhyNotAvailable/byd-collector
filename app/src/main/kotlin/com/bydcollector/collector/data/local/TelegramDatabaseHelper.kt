package com.bydcollector.collector.data.local

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Small app-private database that is not replaced by Main telemetry archives. */
class TelegramDatabaseHelper(
    private val context: Context,
    private val databaseName: String = DATABASE_NAME
) : SQLiteOpenHelper(context, databaseName, null, DATABASE_VERSION) {

    init {
        // WAL keeps the independent sender readable while its short writes commit.
        DurableSqlite.configure(this)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        DurableSqlite.configureConnection(db)
    }

    override fun onCreate(db: SQLiteDatabase) {
        TelegramCommandStore.create(db)
        db.execSQL(
            """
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
                blocked INTEGER NOT NULL DEFAULT 0 CHECK (blocked IN (0, 1)),
                waits_for_summary_key TEXT,
                failure_count INTEGER NOT NULL DEFAULT 0,
                occurred_at_ms INTEGER
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_telegram_outbox_due
            ON telegram_outbox(blocked, next_attempt_at_ms, id)
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS telegram_runtime_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                state_json TEXT NOT NULL,
                updated_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        // Written in the same transaction as the first Main import.  Keeping this
        // marker in the sidecar makes migration idempotent across process death.
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS telegram_migration_state (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                main_import_complete INTEGER NOT NULL DEFAULT 0 CHECK (main_import_complete IN (0, 1)),
                imported_outbox_count INTEGER NOT NULL DEFAULT 0,
                imported_state_present INTEGER NOT NULL DEFAULT 0 CHECK (imported_state_present IN (0, 1)),
                completed_at_ms INTEGER
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS telegram_sender_gate (
                bot_scope TEXT PRIMARY KEY NOT NULL,
                not_before_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )
        // FIFO completion handoff: advance only together with the rendered batch/state.
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS telegram_trip_completion_receipt (
                id INTEGER PRIMARY KEY CHECK (id = 1),
                sequence INTEGER NOT NULL,
                identity TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS telegram_trip_report_evidence (
                report_ref TEXT PRIMARY KEY, session_ref TEXT NOT NULL, formed_at_ms INTEGER NOT NULL,
                evidence TEXT NOT NULL
            ) WITHOUT ROWID
        """.trimIndent())
        db.execSQL(TelegramDatabaseSql.CREATE_DELIVERY_RECEIPT_TABLE)
        db.execSQL("CREATE TABLE IF NOT EXISTS telegram_unconfirmed_delivery (" +
            "dedupe_key TEXT PRIMARY KEY, event_type TEXT NOT NULL, attempted_at_ms INTEGER NOT NULL, " +
            "diagnostic TEXT NOT NULL) WITHOUT ROWID")
        db.execSQL("CREATE TABLE IF NOT EXISTS telegram_business_page_receipt (singleton INTEGER PRIMARY KEY CHECK(singleton=1), page_key TEXT NOT NULL, completions_json TEXT NOT NULL)")
        db.execSQL(TelegramDatabaseSql.CREATE_DELIVERY_RECEIPT_INDEX)
        db.execSQL(TelegramDatabaseSql.CREATE_DELIVERY_OWNER_TABLE)
        db.execSQL(TelegramDatabaseSql.CREATE_DELIVERY_ATTEMPT_TABLE)
        db.execSQL(TelegramDatabaseSql.CREATE_CONFLICT_RECOVERY_TABLE)
        db.execSQL(TelegramDatabaseSql.CREATE_BUSINESS_RECOVERY_TABLE)
        db.execSQL(TelegramDatabaseSql.CREATE_PAGE_RECEIPTS_TABLE)
        db.execSQL(TelegramDatabaseSql.CREATE_COMPLETION_RECEIPTS_TABLE)
        db.execSQL(
            """
            INSERT OR IGNORE INTO telegram_migration_state(id, main_import_complete)
            VALUES (1, 0)
            """.trimIndent()
        )
        addColumn(db, "telegram_migration_state", "automatic_epoch", "TEXT")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 11) TelegramCommandStore.create(db)
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE telegram_outbox ADD COLUMN waits_for_summary_key TEXT")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE telegram_outbox ADD COLUMN failure_count INTEGER NOT NULL DEFAULT 0")
            db.execSQL("UPDATE telegram_outbox SET failure_count = attempt_count")
        }
        if (oldVersion < 5) db.execSQL(TelegramDatabaseSql.MIGRATE_V4_TO_V5)
        onCreate(db)
        if (oldVersion < 9) {
            addColumn(db, "telegram_delivery_attempt", "reconciled_outcome", "TEXT")
            addColumn(db, "telegram_conflicting_delivery", "recovered_at_ms", "INTEGER")
            addColumn(db, "telegram_conflicting_delivery", "resolution", "TEXT NOT NULL DEFAULT 'pending'")
            addColumn(db, "telegram_conflicting_delivery", "last_error", "TEXT")
            addColumn(db, "telegram_conflicting_delivery", "reconciled_outcome", "TEXT")
            addColumn(db, "telegram_unconfirmed_business_recovery", "before_state_json", "TEXT")
            addColumn(db, "telegram_unconfirmed_business_recovery", "sources_json", "TEXT")
            addColumn(db, "telegram_unconfirmed_business_recovery", "messages_json", "TEXT")
            addColumn(db, "telegram_unconfirmed_business_recovery", "status", "TEXT NOT NULL DEFAULT 'pending'")
            addColumn(db, "telegram_unconfirmed_business_recovery", "next_attempt_at_ms", "INTEGER NOT NULL DEFAULT 0")
            addColumn(db, "telegram_unconfirmed_business_recovery", "updated_at_ms", "INTEGER NOT NULL DEFAULT 0")
            addColumn(db, "telegram_unconfirmed_business_recovery", "last_error", "TEXT")
            db.execSQL("INSERT OR IGNORE INTO telegram_completion_receipts(sequence, identity, created_at_ms) " +
                "SELECT sequence, identity, 0 FROM telegram_trip_completion_receipt")
        }
        if (oldVersion < 3) seedLegacyRateLimitCooldown(db)
        if (oldVersion < 10) {
            addColumn(db, "telegram_unconfirmed_business_recovery", "attempt_count", "INTEGER NOT NULL DEFAULT 0")
            addColumn(db, "telegram_unconfirmed_business_recovery", "repeat_count", "INTEGER NOT NULL DEFAULT 0")
            addColumn(db, "telegram_unconfirmed_business_recovery", "first_failed_at_ms", "INTEGER")
            addColumn(db, "telegram_unconfirmed_business_recovery", "last_failed_at_ms", "INTEGER")
            addColumn(db, "telegram_unconfirmed_business_recovery", "waiting_outbox_count", "INTEGER")
            // Preserve old evidence, including the distinction between unknown and a proved empty batch.
            db.execSQL("ALTER TABLE telegram_page_receipts RENAME TO telegram_page_receipts_v9")
            db.execSQL(TelegramDatabaseSql.CREATE_PAGE_RECEIPTS_TABLE)
            db.execSQL("INSERT INTO telegram_page_receipts SELECT * FROM telegram_page_receipts_v9")
            db.execSQL("DROP TABLE telegram_page_receipts_v9")
            db.execSQL("INSERT OR IGNORE INTO telegram_completion_receipts(sequence, identity, created_at_ms) " +
                "SELECT sequence, identity, 0 FROM telegram_trip_completion_receipt")
            db.rawQuery("SELECT page_key, completions_json FROM telegram_business_page_receipt WHERE singleton=1", null).use { c ->
                if (c.moveToFirst()) {
                    val completions = org.json.JSONArray(c.getString(1))
                    for (i in 0 until completions.length()) {
                        val entry = completions.getJSONObject(i)
                        val sequence = entry.getLong("sequence"); val identity = entry.getString("identity")
                        require(sequence > 0 && identity.isNotBlank())
                        db.insertWithOnConflict("telegram_completion_receipts", null, ContentValues().apply {
                            put("sequence", sequence); put("identity", identity); put("created_at_ms", 0)
                        }, SQLiteDatabase.CONFLICT_IGNORE)
                        db.rawQuery("SELECT identity FROM telegram_completion_receipts WHERE sequence=?",
                            arrayOf(sequence.toString())).use { check(it.moveToFirst() && it.getString(0) == identity) }
                    }
                    db.insertWithOnConflict("telegram_page_receipts", null, ContentValues().apply {
                        put("page_key", c.getString(0)); put("completions_json", c.getString(1)); put("created_at_ms", 0)
                    }, SQLiteDatabase.CONFLICT_IGNORE)
                }
            }
        }
        if (oldVersion < 12) {
            // A prior failed handoff without saved detector results cannot prove activation.
            db.execSQL("UPDATE telegram_command_inbox SET template=NULL,payload=NULL,last_error=NULL " +
                "WHERE state='delivered' AND (template IS NOT NULL OR payload IS NOT NULL OR last_error IS NOT NULL)")
            db.execSQL("UPDATE telegram_unconfirmed_business_recovery SET status='unconfirmed' " +
                "WHERE status IN ('pending','waiting_capacity') AND messages_json IS NULL")
        }
    }

    private fun addColumn(db: SQLiteDatabase, table: String, column: String, declaration: String) {
        val exists = db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            var found = false
            while (cursor.moveToNext()) if (cursor.getString(1) == column) found = true
            found
        }
        if (!exists) db.execSQL("ALTER TABLE $table ADD COLUMN $column $declaration")
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Telegram database downgrade $oldVersion->$newVersion is not supported")
    }

    fun databaseFile() = context.getDatabasePath(databaseName)

    companion object {
        const val DATABASE_NAME = "bydcollector_telegram.db"
        const val DATABASE_VERSION = 13
        const val MAX_PENDING = 1_000L
        const val RETENTION_MS = 30L * 24L * 60L * 60L * 1_000L
        const val LEGACY_UNCLAIMED_BOT_SCOPE = "__legacy_unclaimed__"
        const val MAX_SERVER_GATE_HISTORY = 32

        private fun seedLegacyRateLimitCooldown(db: SQLiteDatabase) {
            db.rawQuery(
                """
                SELECT MAX(next_attempt_at_ms)
                FROM telegram_outbox
                WHERE last_error = 'rate_limited' OR last_error LIKE 'rate_limited:%'
                """.trimIndent(),
                emptyArray()
            ).use { cursor ->
                if (!cursor.moveToFirst() || cursor.isNull(0)) return
                val deadline = cursor.getLong(0)
                val updated = db.update(
                    "telegram_sender_gate",
                    ContentValues().apply { put("not_before_ms", deadline) },
                    "bot_scope = ? AND not_before_ms < ?",
                    arrayOf(LEGACY_UNCLAIMED_BOT_SCOPE, deadline.toString())
                )
                if (updated == 0) {
                    db.insertWithOnConflict(
                        "telegram_sender_gate",
                        null,
                        ContentValues().apply {
                            put("bot_scope", LEGACY_UNCLAIMED_BOT_SCOPE)
                            put("not_before_ms", deadline)
                        },
                        SQLiteDatabase.CONFLICT_IGNORE
                    )
                }
            }
        }
    }
}
