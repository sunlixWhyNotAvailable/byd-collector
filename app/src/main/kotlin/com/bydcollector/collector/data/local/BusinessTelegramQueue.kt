package com.bydcollector.collector.data.local

import android.database.sqlite.SQLiteDatabase
import com.bydcollector.collector.data.input.BusinessPage
import com.bydcollector.collector.data.trips.TripCompletionIntent
import com.bydcollector.collector.data.trips.TripCompletionIntentCodec
import org.json.JSONArray

/** BUSINESS owns source references until the detector transaction is durable in Telegram. */
internal class BusinessTelegramQueue(private val database: () -> SQLiteDatabase) {
    data class Work(val page: BusinessPage, val completions: List<TripCompletionIntent>, val activation: String?)

    fun prepare() {
        val db = database()
        db.execSQL("CREATE TABLE IF NOT EXISTS business_telegram_pages (" +
            "page_key TEXT PRIMARY KEY, first_input INTEGER NOT NULL UNIQUE, last_input INTEGER NOT NULL," +
            "payload TEXT NOT NULL, completions TEXT NOT NULL, activation TEXT)")
        db.execSQL("CREATE INDEX IF NOT EXISTS business_telegram_ready ON business_telegram_pages(first_input) WHERE activation IS NOT NULL")
        db.execSQL("CREATE TABLE IF NOT EXISTS business_telegram_frontier (singleton INTEGER PRIMARY KEY CHECK(singleton=1), page_key TEXT NOT NULL)")
    }

    fun stage(db: SQLiteDatabase, work: Work) {
        check(db.inTransaction())
        val page = work.page
        if (work.activation != OFF || work.completions.isNotEmpty()) {
            val encoded = JSONArray().apply { work.completions.forEach { put(TripCompletionIntentCodec.encode(it)) } }
            db.execSQL("INSERT INTO business_telegram_pages VALUES(?,?,?,?,?,?)",
                arrayOf(page.key, page.entries.first().inputId, page.entries.last().inputId,
                    page.encode(), encoded.toString(), work.activation?.takeUnless { it == OFF }))
        }
        db.execSQL("INSERT OR REPLACE INTO business_telegram_frontier VALUES(1,?)", arrayOf(page.key))
    }

    fun owns(key: String) = database().rawQuery(
        "SELECT 1 FROM business_telegram_frontier WHERE page_key=?", arrayOf(key)
    ).use { it.moveToFirst() }

    fun retainLegacy(work: Work) {
        val db = database()
        db.beginTransaction()
        try {
            if (!owns(work.page.key)) stage(db, work.copy(activation = null))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun hasPending() = database().rawQuery(
        "SELECT 1 FROM business_telegram_pages WHERE activation IS NOT NULL LIMIT 1", null
    ).use { it.moveToFirst() }

    // Ordered pages never overlap. No need to decode the backlog to bound its energy dependencies.
    fun lastPendingInput(): Long? = database().rawQuery(
        "SELECT last_input FROM business_telegram_pages WHERE activation IS NOT NULL ORDER BY first_input DESC LIMIT 1", null
    ).use { if (it.moveToFirst()) it.getLong(0) else null }

    fun next(): Work? = database().rawQuery(
        "SELECT page_key,payload,completions,activation FROM business_telegram_pages " +
            "WHERE activation IS NOT NULL ORDER BY first_input LIMIT 1", null
    ).use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val page = BusinessPage.decode(cursor.getString(1))
        check(page.key == cursor.getString(0))
        val items = JSONArray(cursor.getString(2))
        Work(page, List(items.length()) { TripCompletionIntentCodec.decode(items.getString(it)) }, cursor.getString(3))
    }

    fun acknowledge(key: String) {
        check(database().delete("business_telegram_pages", "page_key=? AND activation IS NOT NULL", arrayOf(key)) == 1)
    }

    companion object { const val OFF = "off" }
}
