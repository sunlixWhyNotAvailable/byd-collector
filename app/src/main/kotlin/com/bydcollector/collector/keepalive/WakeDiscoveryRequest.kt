package com.bydcollector.collector.keepalive

import android.content.SharedPreferences
import com.bydcollector.collector.service.CollectorSettings

/** Only the APP settings owner increments; a quick off/on cannot disappear between heartbeats. */
object WakeDiscoveryRequest {
    const val KEY = "wakeDiscoveryRequest"
    fun stage(prefs: SharedPreferences, editor: SharedPreferences.Editor, enabled: Boolean) {
        val wasEnabled = CollectorSettings.cellularMode(prefs) == CollectorSettings.CELLULAR_APN2
        if (enabled && !wasEnabled) editor.putLong(KEY, Math.addExact(prefs.getLong(KEY, 0L), 1L))
    }
}
