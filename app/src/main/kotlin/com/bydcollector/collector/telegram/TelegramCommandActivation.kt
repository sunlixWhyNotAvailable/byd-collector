package com.bydcollector.collector.telegram

import android.content.SharedPreferences
import com.bydcollector.collector.service.CollectorSettings
import org.json.JSONArray
import org.json.JSONObject

/** Telegram dates use wall-clock seconds; retain disabled gaps across process/network outages. */
internal object TelegramCommandActivation {
    const val PERIODS = "telegramCommandsPeriods"
    private const val AUTOMATIC = "telegramAutomaticPeriods"

    /** Committed together with the switch. Old spool events must use acquisition time. */
    @Synchronized fun bindBoot(prefs: SharedPreferences) {
        val boot = com.bydcollector.collector.data.polling.LivePollSource.liveBootId
        val periods = JSONArray(prefs.getString(AUTOMATIC, "[]"))
        val previous = periods.optJSONObject(periods.length() - 1)
        if (previous?.getString("boot") == boot) return
        val enabled = prefs.getBoolean(CollectorSettings.KEY_TELEGRAM_ENABLED, false)
        val at = if (previous == null) android.os.SystemClock.elapsedRealtime() else 0L
        val epoch = if (!enabled) "off" else previous?.optString("epoch")?.takeUnless { it == "off" } ?: "$boot:$at"
        periods.put(JSONObject().put("boot", boot).put("at", at).put("epoch", epoch))
        check(prefs.edit().putString(AUTOMATIC, periods.toString()).commit()) { "Cannot persist Telegram boot boundary" }
    }

    fun timeline(prefs: SharedPreferences): (com.bydcollector.collector.data.input.BusinessInputRef) -> String? {
        val periods = JSONArray(prefs.getString(AUTOMATIC, "[]"))
        return { ref ->
            (periods.length() - 1 downTo 0).firstNotNullOfOrNull { i ->
                val period = periods.getJSONObject(i)
                period.getString("epoch").takeIf {
                    period.getString("boot") == ref.bootId && (ref.acquiredElapsedMs ?: -1) >= period.getLong("at")
                }
            }
        }
    }

    @Synchronized fun set(prefs: SharedPreferences, key: String, value: Boolean) {
        if (prefs is com.bydcollector.collector.runtime.RuntimePreferences) {
            prefs.setOwnerSwitch(key, value)
            return
        }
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
        val editor = prefs.edit().putBoolean(key, value).putString(PERIODS, retained.toString())
        if (key == CollectorSettings.KEY_TELEGRAM_ENABLED && value != prefs.getBoolean(key, false)) {
            bindBoot(prefs)
            val boot = com.bydcollector.collector.data.polling.LivePollSource.liveBootId
            val at = android.os.SystemClock.elapsedRealtime()
            val automatic = JSONArray(prefs.getString(AUTOMATIC, "[]"))
            automatic.put(JSONObject().put("boot", boot).put("at", at)
                .put("epoch", if (value) "$boot:$at:${automatic.length()}" else "off"))
            editor.putString(AUTOMATIC, automatic.toString())
        }
        check(editor.commit()) {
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
