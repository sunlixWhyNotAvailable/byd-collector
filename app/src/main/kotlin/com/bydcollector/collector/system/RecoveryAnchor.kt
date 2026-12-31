package com.bydcollector.collector.system

import android.app.Service
import android.content.ComponentName
import android.content.Context
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.runtime.RuntimeUiInstaller
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.util.dispatchOperationalEvent
import com.bydcollector.collector.util.sharedOperationalEventExecutor

/** Services that Android binds to start the app process. Both lead to the same recovery. */
internal enum class RecoveryAnchor(
    private val source: String,
    private val label: String,
    private val service: Class<out Service>
) {
    NOTIFICATION_LISTENER("notification_listener", "Notification listener",
        CollectorNotificationListenerService::class.java),
    ACCESSIBILITY_SERVICE("accessibility_service", "Accessibility service",
        CollectorAccessibilityService::class.java);

    fun component(context: Context) = ComponentName(context, service)

    fun created(context: Context) {
        RuntimeUiInstaller.recover(context as BydCollectorApplication)
        if (CollectorSettings(context).isUserShutdownRequested()) return
        context.updateRuntime.start(source)
        AccessHealthRefreshMonitor.start(context, this)
        requestRuntimeRecovery(context, "${source}_create")
    }

    fun connected(context: Context) {
        if (CollectorSettings(context).isUserShutdownRequested()) {
            AccessHealthRefreshMonitor.pause(this)
            return
        }
        AccessHealthRefreshMonitor.start(context, this)
        requestRuntimeRecovery(context, "${source}_connected")
    }

    private fun requestRuntimeRecovery(context: Context, trigger: String) {
        dispatchOperationalEvent(sharedOperationalEventExecutor) {
            if (CollectorSettings(context).isUserShutdownRequested()) return@dispatchOperationalEvent
            if (CollectorSettings.isDbMaintenanceRunning(context)) return@dispatchOperationalEvent
            val store = BydCollectorApplication.store(context)
            store.recordEvent(
                "${source}_recovery_requested",
                "$label requested collector recovery",
                "trigger=$trigger"
            )
            CollectorAutoStart.recoverFromForeground(
                context = context,
                settings = CollectorSettings(context, store),
                store = store
            )
        }
    }
}
