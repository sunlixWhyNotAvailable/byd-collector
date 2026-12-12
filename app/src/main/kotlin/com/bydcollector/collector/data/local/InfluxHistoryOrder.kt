package com.bydcollector.collector.data.local

import android.content.Context
import com.bydcollector.collector.influx.InfluxPendingHistoryRow

/**
 * Within Main the immutable history prefix fixes the ordinal, even after cursor advance.
 * Reserve disjoint offsets for successive archives so the same millisecond may straddle
 * cutover. Only a new generation or a larger group requires a durable reservation.
 */
internal class InfluxHistoryOrder(context: Context, private val generation: String) {
    private val prefs = context.getSharedPreferences("influx_history_order", Context.MODE_PRIVATE)

    fun reserve(rows: List<InfluxPendingHistoryRow>): List<InfluxPendingHistoryRow> {
        if (rows.isEmpty()) return rows
        val needed = rows.maxOf { it.nanoOffset } + 1L
        val base = synchronized(lock) {
            val next = prefs.getLong("next", 0L)
            val first = prefs.getLong("base.$generation", next)
            val end = Math.addExact(first, needed)
            check(end <= 1_000_000L) { "Influx nanosecond space exhausted. History is retained" }
            val previous = prefs.getLong("end.$generation", first)
            if (end > previous || persistencePending) {
                check(previous == next) { "Cannot extend an archived Influx timestamp range" }
                persistencePending = true
                check(prefs.edit().putLong("base.$generation", first)
                    .putLong("end.$generation", maxOf(end, next)).putLong("next", maxOf(end, next))
                    .putLong("write", prefs.getLong("write", 0L) + 1L).commit()) {
                    "Cannot persist Influx nanosecond reservation"
                }
                persistencePending = false
            }
            first
        }
        return if (base == 0L) rows else rows.map { it.copy(nanoOffset = base + it.nanoOffset) }
    }

    private companion object {
        val lock = Any()
        var persistencePending = false
    }
}
