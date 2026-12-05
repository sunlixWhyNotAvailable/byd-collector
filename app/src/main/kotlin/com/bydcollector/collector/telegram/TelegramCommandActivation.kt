package com.bydcollector.collector.telegram

import android.content.SharedPreferences
import com.bydcollector.collector.service.CollectorSettings
import org.json.JSONArray
import org.json.JSONObject

/** Telegram dates use wall-clock seconds; retain disabled gaps across process/network outages. */
internal object TelegramCommandActivation {
    const val PERIODS = "telegramCommandsPeriods"
    @Synchronized fun set(prefs: SharedPreferences, key: String, value: Boolean) {
        val now = System.currentTimeMillis() / 1000 * 1000
        val before = prefs.getBoolean(CollectorSettings.KEY_TELEGRAM_ENABLED, false) &&
            prefs.getBoolean(CollectorSettings.KEY_TELEGRAM_COMMANDS_ENABLED, false)
        val after = (if (key == CollectorSettings.KEY_TELEGRAM_ENABLED) value else prefs.getBoolean(CollectorSettings.KEY_TELEGRAM_ENABLED, false)) &&
            (if (key == CollectorSettings.KEY_TELEGRAM_COMMANDS_ENABLED) value else prefs.getBoolean(CollectorSettings.KEY_TELEGRAM_COMMANDS_ENABLED, false))
        val periods = JSONArray(prefs.getString(PERIODS, "[]"))
        val retained = JSONArray()
        for (i in 0 until periods.length()) {
            val period = periods.getJSONObject(i)
            if (period.optLong("end", Long.MAX_VALUE) >= now - 48 * 3600_000L) retained.put(period)
        }
        if (before && !after && retained.length() > 0) retained.getJSONObject(retained.length() - 1).put("end", now)
        if (!before && after) retained.put(JSONObject().put("start", now))
        check(prefs.edit().putBoolean(key, value).putString(PERIODS, retained.toString()).commit()) {
            "Telegram command activation was not persisted"
        }
    }

    fun allowed(periods: String, atMs: Long): Boolean {
        val array = JSONArray(periods)
        return (0 until array.length()).any { index -> array.getJSONObject(index).let {
            atMs >= it.getLong("start") && atMs < it.optLong("end", Long.MAX_VALUE)
        } }
    }

    fun latestStart(periods: String): Long = JSONArray(periods).let {
        if (it.length() == 0) Long.MAX_VALUE else it.getJSONObject(it.length() - 1).getLong("start")
    }

    fun firstStart(periods: String): Long = JSONArray(periods).let {
        if (it.length() == 0) Long.MAX_VALUE else it.getJSONObject(0).getLong("start")
    }
}
