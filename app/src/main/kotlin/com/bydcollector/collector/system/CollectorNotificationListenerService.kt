package com.bydcollector.collector.system

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import com.bydcollector.collector.adb.AdbAuthorizationManager
import com.bydcollector.collector.service.CollectorSettings

/** Android system anchor for ordinary app-process and post-boot recovery. */
class CollectorNotificationListenerService : NotificationListenerService() {
    override fun onCreate() {
        super.onCreate()
        RecoveryAnchor.NOTIFICATION_LISTENER.created(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        RecoveryAnchor.NOTIFICATION_LISTENER.connected(applicationContext)
    }

    override fun onListenerDisconnected() {
        AccessHealthRefreshMonitor.pause(RecoveryAnchor.NOTIFICATION_LISTENER)
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        AccessHealthRefreshMonitor.stop(RecoveryAnchor.NOTIFICATION_LISTENER)
        super.onDestroy()
    }
}

internal object AccessHealthRefreshMonitor {
    private const val REFRESH_INTERVAL_MS = 5 * 60_000L
    private val handler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var preferences: SharedPreferences? = null
    private var shutdownListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var callbackScheduled = false
    // Main thread only. One connected service is enough to keep the checks running.
    private val connected = mutableSetOf<RecoveryAnchor>()

    private val refreshTask = Runnable {
        callbackScheduled = false
        val context = appContext ?: return@Runnable
        if (connected.isEmpty() || userShutdownRequested(context)) return@Runnable
        AdbAuthorizationManager.requestObservation(context)
        scheduleNext(context)
    }

    fun start(context: Context, anchor: RecoveryAnchor) {
        val applicationContext = context.applicationContext
        appContext = applicationContext
        connected += anchor
        watchShutdown(applicationContext)
        scheduleNow(applicationContext)
    }

    /** Stops work once no service is connected; the listener is removed only when the last one is destroyed. */
    fun pause(anchor: RecoveryAnchor) {
        connected -= anchor
        if (connected.isEmpty()) stopScheduledWork()
    }

    private fun pauseForShutdown() {
        stopScheduledWork()
    }

    private fun stopScheduledWork() {
        callbackScheduled = false
        handler.removeCallbacks(refreshTask)
        AdbAuthorizationManager.cancelObservation()
    }

    fun stop(anchor: RecoveryAnchor) {
        pause(anchor)
        if (connected.isNotEmpty()) return
        preferences?.let { prefs -> shutdownListener?.let(prefs::unregisterOnSharedPreferenceChangeListener) }
        preferences = null
        shutdownListener = null
        appContext = null
    }

    private fun watchShutdown(context: Context) {
        if (preferences != null) return
        val prefs = context.getSharedPreferences(CollectorSettings.PREFS_NAME, Context.MODE_PRIVATE)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { changed, key ->
            if (key == CollectorSettings.KEY_USER_SHUTDOWN) {
                handler.post {
                    val current = appContext ?: return@post
                    if (changed.getBoolean(CollectorSettings.KEY_USER_SHUTDOWN, false)) {
                        pauseForShutdown()
                    } else if (connected.isNotEmpty()) {
                        scheduleNow(current)
                    }
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        preferences = prefs
        shutdownListener = listener
    }

    private fun scheduleNow(context: Context) {
        if (connected.isEmpty() || userShutdownRequested(context) || callbackScheduled) return
        callbackScheduled = true
        handler.post(refreshTask)
    }

    private fun scheduleNext(context: Context) {
        if (connected.isEmpty() || userShutdownRequested(context) || callbackScheduled) return
        callbackScheduled = true
        handler.postDelayed(refreshTask, REFRESH_INTERVAL_MS)
    }

    private fun userShutdownRequested(context: Context): Boolean = context
        .getSharedPreferences(CollectorSettings.PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(CollectorSettings.KEY_USER_SHUTDOWN, false)
}
