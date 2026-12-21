package com.bydcollector.collector.adb

import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow

/** Owner only. The UI receives an opaque, single-use ID, never the key identity. */
internal object AdbReminder {
    val pending = MutableStateFlow<String?>(null)
    var onChange: (Boolean) -> Unit = {}
    var reportFailure: (String, Exception) -> Unit = { stage, error ->
        java.util.logging.Logger.getLogger("AdbReminder").log(java.util.logging.Level.WARNING, stage, error)
    }
    private var rejection: String? = null
    val rejected get() = rejection != null
    private var handled = false
    private var requests = 0
    private var confirmation: String? = null

    @Synchronized
    fun observe(history: AdbKeyHistory?) {
        val current = history?.takeIf { it.rejected }?.fingerprint
        if (current == rejection) return
        rejection = current
        confirmation = null
        // Even another one-time approval must not reopen the reminder in the same visit.
        publish(rejectionChanged = true)
    }

    @Synchronized
    fun begin(manual: Boolean, id: String? = null): Boolean {
        if (id != null && (!manual || id != pending.value || requests != 0)) return false
        if (manual) {
            confirmation = id
            if (rejected) handled = true
        }
        requests++
        publish()
        return true
    }

    @Synchronized
    fun stillCurrent(id: String) = id == confirmation && rejection != null

    @Synchronized
    fun end() {
        requests--
        if (requests == 0) confirmation = null
        publish()
    }

    @Synchronized
    fun leftApplication(userInitiated: Boolean = false) {
        // Android can stop the caller for RSA. Home after Cancel can precede the socket timeout.
        if (requests != 0 && !userInitiated) return
        handled = false
        publish()
    }

    private fun publish(rejectionChanged: Boolean = false) {
        val previous = pending.value
        pending.value = if (rejection != null && !handled && requests == 0) UUID.randomUUID().toString() else null
        if (rejectionChanged || previous != pending.value) onChange(rejection != null)
    }
}
