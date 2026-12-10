package com.bydcollector.collector.system

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.BuildConfig
import com.bydcollector.collector.adb.AdbAuthorizationManager
import com.bydcollector.collector.adb.AccessCheckMode
import com.bydcollector.collector.data.local.TelemetryStore
import com.bydcollector.collector.service.CollectorService
import com.bydcollector.collector.service.CollectorServiceController
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.service.DatabaseMaintenanceService
import com.bydcollector.collector.service.RuntimeDemand
import com.bydcollector.collector.service.RuntimeRecoveryAction
import com.bydcollector.collector.util.diagnosticDetail
import com.bydcollector.collector.util.sharedOperationalEventExecutor
import java.io.File
import java.io.IOException
import java.time.Instant

//restores collector service intent after boot, task removal, ui close, or keep-alive recovery broadcasts
object CollectorAutoStart {
    val ACTION_RETRY_AUTO_START: String = "${BuildConfig.ACTION_PREFIX}.action.RETRY_AUTO_START"
    val ACTION_WATCHDOG_AUTO_START: String = "${BuildConfig.ACTION_PREFIX}.action.WATCHDOG_AUTO_START"
    val ACTION_KEEP_ALIVE_RECOVERY: String = "${BuildConfig.ACTION_PREFIX}.action.KEEP_ALIVE_RECOVERY"
    val ACTION_KEEP_ALIVE_STOP_RETRY: String = "${BuildConfig.ACTION_PREFIX}.action.KEEP_ALIVE_STOP_RETRY"
    val ACTION_ARCHIVE_STORAGE_RETRY: String = "${BuildConfig.ACTION_PREFIX}.action.ARCHIVE_STORAGE_RETRY"
    const val EXTRA_RETRY_ATTEMPT = "retry_attempt"
    const val EXTRA_KEEP_ALIVE_STOP_RETRY_ATTEMPT = "keep_alive_stop_retry_attempt"
    const val RETRY_DELAY_MS = 30_000L
    const val WATCHDOG_DELAY_MS = 60_000L
    const val TASK_REMOVED_RETRY_DELAY_MS = 5_000L
    const val KEEP_ALIVE_MAINTENANCE_DEFER_MS = 60_000L
    const val MAX_RETRY_ATTEMPTS = 20
    private val keepAliveStopRetryAlarmLock = Any()
    private val archiveRetryAlarmLock = Any()
    private val watchdogAlarmLock = Any()
    private var watchdogDueElapsedMs = 0L

    fun scheduleArchiveRetry(context: Context, minimumDelayMs: Long = 0L) {
        if (BuildConfig.RUNTIME_CLIENT) return
        val appContext = context.applicationContext
        try {
            sharedOperationalEventExecutor.execute { scheduleArchiveRetryNow(appContext, minimumDelayMs) }
        } catch (error: RuntimeException) {
            recordArchiveRetryFailure(appContext, "archive_retry_schedule_dispatch", error)
        }
    }

    fun cancelArchiveRetry(context: Context) = synchronized(archiveRetryAlarmLock) {
        if (BuildConfig.RUNTIME_CLIENT) return@synchronized
        try {
            context.getSystemService(AlarmManager::class.java).cancel(archiveRetryIntent(context))
        } catch (error: Exception) {
            recordArchiveRetryFailure(context, "archive_retry_cancel", error)
        }
    }

    private fun scheduleArchiveRetryNow(context: Context, minimumDelayMs: Long) = synchronized(archiveRetryAlarmLock) {
        try {
            val settings = CollectorSettings(context)
            if (settings.isUserShutdownRequested()) {
                cancelArchiveRetry(context)
                return@synchronized
            }
            val now = System.currentTimeMillis()
            val due = nextArchiveRetry(context, settings, now)
            if (due == null) {
                cancelArchiveRetry(context)
                return@synchronized
            }
            context.getSystemService(AlarmManager::class.java).set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + maxOf(1_000L, minimumDelayMs, due - now),
                archiveRetryIntent(context)
            )
        } catch (error: Exception) {
            cancelArchiveRetry(context)
            recordArchiveRetryFailure(context, "archive_retry_schedule", error)
        }
    }

    /** Alarm delivery is independent of auto-start switches and never starts collection. */
    internal fun handleArchiveRetry(context: Context) {
        if (BuildConfig.RUNTIME_CLIENT) return
        try {
            val settings = CollectorSettings(context)
            if (settings.isUserShutdownRequested()) {
                cancelArchiveRetry(context)
                return
            }
            val now = System.currentTimeMillis()
            val due = nextArchiveRetry(context, settings, now)
            if (due == null) {
                cancelArchiveRetry(context)
                return
            }
            val busy = CollectorService.isArchiveStorageActive() || CollectorService.isMaintenanceRunningInProcess() ||
                DatabaseMaintenanceService.isRunning()
            if (due > now || busy) {
                scheduleArchiveRetryNow(context, if (busy) 60_000L else 0L)
                return
            }
            // Keep a wakeup if service admission fails; accepted work rearms/cancels it on settlement.
            scheduleArchiveRetryNow(context, 60_000L)
            if (!settings.isUserShutdownRequested()) CollectorServiceController.reconcileArchiveStorage(context)
        } catch (error: Exception) {
            recordArchiveRetryFailure(context, "archive_retry_delivery", error)
            scheduleArchiveRetryNow(context, 60_000L)
        }
    }

    private fun nextArchiveRetry(context: Context, settings: CollectorSettings, now: Long): Long? {
        if (settings.hasUnfinishedArchiveStorageWork()) return now
        val root = File(context.filesDir, "db_archive").canonicalFile
        val ids = if (!root.exists()) emptySet() else {
            val entries = root.listFiles() ?: throw IOException("Cannot list archive retry directory: $root")
            entries.filter { it.isDirectory && it.canonicalFile.parentFile == root }.mapTo(hashSetOf()) { it.name }
        }
        return settings.nextAutomaticArchiveStorageRetryAtMs(now, ids)
    }

    internal fun recordArchiveRetryFailure(context: Context, stage: String, error: Throwable) {
        val detail = error.diagnosticDetail("stage=$stage")
        try {
            val saved = (context.applicationContext as BydCollectorApplication).operationalEventJournal.tryAppend(
                Instant.now().toString(), SystemClock.elapsedRealtime(),
                "archive_retry_error", "Archive retry operation failed", detail
            )
            if (!saved) android.util.Log.e("CollectorArchive", "Journal unavailable; $detail")
        } catch (journalError: Exception) {
            if (journalError !== error) error.addSuppressed(journalError)
            android.util.Log.e("CollectorArchive", error.diagnosticDetail("stage=$stage journal_write_failed"))
        }
    }

    fun handleBroadcast(context: Context, action: String, retryAttempt: Int = 0) {
        if (action == ACTION_WATCHDOG_AUTO_START) synchronized(watchdogAlarmLock) { watchdogDueElapsedMs = 0L }
        val appContext = context.applicationContext
        val preflightSettings = CollectorSettings(appContext)
        if (preflightSettings.isUserShutdownRequested()) {
            cancelRuntimeRecovery(appContext)
            return
        }
        if (CollectorSettings.isDbMaintenanceRunning(appContext)) return
        val store = BydCollectorApplication.store(appContext)
        val settings = CollectorSettings(appContext, store)
        if (clearsManualStops(action)) {
            settings.clearRuntimeManualStops(includeCollection = false)
        }
        val demand = prepareRuntimeDemand(settings)
        if (!demand.any) {
            (appContext.applicationContext as BydCollectorApplication).startDashboardMetrics()
            if (settings.hasPendingWifiPolicy()) {
                CollectorServiceController.reconcileKeepAlive(appContext)
                scheduleWatchdog(appContext, settings, store)
                return
            }
            store.recordEvent("boot_auto_start_skipped", "No runtime channel is eligible for recovery", action)
            cancelRetry(appContext)
            cancelWatchdog(appContext)
            return
        }
        if (clearsManualStops(action) && (demand.main || demand.debug) && settings.hasActiveAccessWork()) {
            AdbAuthorizationManager.request(
                context = appContext,
                store = store,
                source = "broadcast_${action.substringAfterLast('.')}",
                mode = AccessCheckMode.NORMAL,
                helperOwnerMode = settings.mainHelperOwnerMode()
            )
        }
        if (CollectorService.isRunning()) {
            //reconciles an already-running service instead of assuming its previous flags are still correct
            requestServiceReconcile(appContext, demand, store, action)
            cancelRetry(appContext)
            scheduleWatchdog(appContext, settings, store)
            return
        }

        attemptStart(
            context = appContext,
            store = store,
            demand = demand,
            category = if (action == ACTION_RETRY_AUTO_START) "boot_auto_start_retry" else "boot_auto_start_attempt",
            successCategory = "boot_auto_start_requested",
            failureCategory = "boot_auto_start_failure",
            message = "Attempting collector auto-start",
            detail = "action=$action attempt=$retryAttempt"
        )
        scheduleRetryIfNeeded(appContext, store, retryAttempt)
        scheduleWatchdog(appContext, settings, store)
    }

    fun handleKeepAliveRecovery(context: Context, action: String) {
        val appContext = context.applicationContext
        if (CollectorSettings(appContext).isUserShutdownRequested()) {
            cancelRuntimeRecovery(appContext)
            return
        }
        if (CollectorSettings.isDbMaintenanceRunning(appContext)) return
        val store = BydCollectorApplication.store(appContext)
        val settings = CollectorSettings(appContext, store)
        store.recordEvent(
            "keep_alive_recovery_broadcast",
            "Keep-alive recovery broadcast received",
            "action=$action"
        )
        recoverFromForeground(appContext, settings, store)
    }

    fun handleRecoveryRequest(context: Context, action: String, retryAttempt: Int = 0) {
        val appContext = context.applicationContext
        if (CollectorSettings(appContext).isUserShutdownRequested()) {
            cancelRuntimeRecovery(appContext)
            return
        }
        if (action == ACTION_KEEP_ALIVE_RECOVERY) {
            handleKeepAliveRecovery(appContext, action)
        } else if (action == ACTION_KEEP_ALIVE_STOP_RETRY) {
            if (
                CollectorSettings.isDbMaintenanceRunning(appContext) ||
                CollectorService.isMaintenanceRunningInProcess()
            ) {
                deferKeepAliveStopRetry(appContext, retryAttempt)
            } else {
                CollectorServiceController.retryKeepAliveStop(appContext, retryAttempt)
            }
        } else {
            handleBroadcast(appContext, action, retryAttempt)
        }
    }

    fun scheduleKeepAliveStopRetry(context: Context, store: TelemetryStore, retryAttempt: Int) {
        val delayMs = KeepAliveStopRetrySchedule.delayMs(retryAttempt)
        if (delayMs == null) {
            cancelKeepAliveStopRetry(context)
            store.recordEvent(
                "keep_alive_stop_retry_exhausted",
                "Keep-alive stop retry limit reached",
                "attempt=$retryAttempt"
            )
            return
        }
        val appContext = context.applicationContext
        val nextAttempt = retryAttempt + 1
        val scheduled = synchronized(keepAliveStopRetryAlarmLock) {
            if (CollectorSettings(appContext).isUserShutdownRequested()) {
                cancelKeepAliveStopRetryLocked(appContext)
                null
            } else {
                runCatching {
                    appContext.getSystemService(AlarmManager::class.java).set(
                        AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + delayMs,
                        keepAliveStopRetryIntent(appContext, nextAttempt)
                    )
                }
            }
        }
        scheduled?.onSuccess {
            store.recordEvent(
                "keep_alive_stop_retry_scheduled",
                "Scheduled keep-alive stop retry",
                "attempt=$nextAttempt delay_ms=$delayMs"
            )
        }?.onFailure { error ->
            store.recordEvent(
                "keep_alive_stop_retry_schedule_failed",
                "Keep-alive stop retry scheduling failed",
                "${error::class.java.simpleName}: ${error.message ?: "no message"}"
            )
        }
    }

    fun cancelKeepAliveStopRetry(context: Context) {
        val appContext = context.applicationContext
        synchronized(keepAliveStopRetryAlarmLock) { cancelKeepAliveStopRetryLocked(appContext) }
    }

    fun deferKeepAliveStopRetry(context: Context, retryAttempt: Int) {
        val appContext = context.applicationContext
        synchronized(keepAliveStopRetryAlarmLock) {
            if (CollectorSettings(appContext).isUserShutdownRequested()) {
                cancelKeepAliveStopRetryLocked(appContext)
                return
            }
            runCatching {
                appContext.getSystemService(AlarmManager::class.java).set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + KEEP_ALIVE_MAINTENANCE_DEFER_MS,
                    keepAliveStopRetryIntent(appContext, retryAttempt)
                )
            }.onFailure { error ->
                android.util.Log.e("CollectorAutoStart", "Failed to defer keep-alive stop retry", error)
            }
        }
    }

    private fun cancelKeepAliveStopRetryLocked(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(keepAliveStopRetryIntent(context, 0))
    }

    fun recoverFromForeground(context: Context, settings: CollectorSettings, store: TelemetryStore) {
        val appContext = context.applicationContext
        if (settings.isUserShutdownRequested()) {
            cancelRuntimeRecovery(appContext)
            return
        }
        if (CollectorSettings.isDbMaintenanceRunning(appContext)) return
        val demand = prepareRuntimeDemand(settings)
        if (!demand.any) {
            (appContext.applicationContext as BydCollectorApplication).startDashboardMetrics()
            if (settings.hasPendingWifiPolicy()) {
                CollectorServiceController.reconcileKeepAlive(appContext)
                scheduleWatchdog(appContext, settings, store)
            }
            return
        }
        if (CollectorService.isRunning()) {
            requestServiceReconcile(appContext, demand, store, "foreground_auto_start_recovery")
            return
        }

        attemptStart(
            context = appContext,
            store = store,
            demand = demand,
            category = "foreground_auto_start_recovery",
            successCategory = "foreground_auto_start_requested",
            failureCategory = "foreground_auto_start_failure",
            message = "Attempting collector auto-start from foreground",
            detail = null
        )
    }

    fun scheduleRestartAfterTaskRemoved(
        context: Context,
        settings: CollectorSettings,
        store: TelemetryStore
    ) {
        val appContext = context.applicationContext
        if (settings.isUserShutdownRequested()) {
            cancelRuntimeRecovery(appContext)
            return
        }
        if (CollectorSettings.isDbMaintenanceRunning(appContext)) return
        val demand = prepareRuntimeDemand(settings)
        if (!demand.any) {
            store.recordEvent(
                "task_removed_no_autostart",
                "Collector restart ignored after task removal because no runtime channel is eligible"
            )
            return
        }
        scheduleRetry(
            context = appContext,
            store = store,
            retryAttempt = 0,
            delayMs = TASK_REMOVED_RETRY_DELAY_MS,
            category = "task_removed_restart_scheduled"
        )
    }

    fun scheduleRestartAfterUiClosed(
        context: Context,
        settings: CollectorSettings,
        store: TelemetryStore
    ) {
        val appContext = context.applicationContext
        if (settings.isUserShutdownRequested()) {
            cancelRuntimeRecovery(appContext)
            return
        }
        if (CollectorSettings.isDbMaintenanceRunning(appContext)) return
        val demand = prepareRuntimeDemand(settings)
        if (!demand.any) return
        if (CollectorService.isRunning()) {
            requestServiceReconcile(appContext, demand, store, "ui_closed_restart")
            scheduleWatchdog(appContext, settings, store)
            return
        }

        scheduleRetry(
            context = appContext,
            store = store,
            retryAttempt = 0,
            delayMs = TASK_REMOVED_RETRY_DELAY_MS,
            category = "ui_closed_restart_scheduled"
        )
    }

    fun scheduleWatchdog(context: Context, settings: CollectorSettings, store: TelemetryStore) {
        val appContext = context.applicationContext
        if (settings.isUserShutdownRequested()) {
            cancelRuntimeRecovery(appContext)
            return
        }
        if (CollectorSettings.isDbMaintenanceRunning(appContext)) return
        if (!shouldRunService(settings)) {
            cancelWatchdog(appContext)
            return
        }

        synchronized(watchdogAlarmLock) {
            val now = SystemClock.elapsedRealtime()
            if (watchdogDueElapsedMs > now) return
            val due = now + WATCHDOG_DELAY_MS
            appContext.getSystemService(AlarmManager::class.java).set(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, due, watchdogIntent(appContext))
            watchdogDueElapsedMs = due
        }
        store.recordEvent(
            "watchdog_restart_scheduled",
            "Scheduled collector watchdog restart check",
            "delay_ms=$WATCHDOG_DELAY_MS"
        )
    }

    fun cancelScheduled(context: Context) {
        val appContext = context.applicationContext
        cancelRuntimeRecovery(appContext)
        cancelKeepAliveStopRetry(appContext)
    }

    fun cancelRuntimeRecovery(context: Context) {
        val appContext = context.applicationContext
        cancelRetry(appContext)
        cancelWatchdog(appContext)
    }

    private fun ensurePollingEnabled(settings: CollectorSettings) {
        if (!settings.isPollingEnabled()) {
            settings.setPollingEnabled(true)
        }
    }

    private fun clearsManualStops(action: String): Boolean {
        return action != ACTION_RETRY_AUTO_START &&
            action != ACTION_WATCHDOG_AUTO_START &&
            action != ACTION_KEEP_ALIVE_RECOVERY
    }

    private fun prepareRuntimeDemand(settings: CollectorSettings): RuntimeDemand {
        val demand = settings.runtimeDemand()
        if (demand.main) {
            ensurePollingEnabled(settings)
        }
        // Cold recovery includes same-boot work retained after task removal; live work is unchanged.
        if (!CollectorService.isRunning()) {
            settings.setPollingEnabled(demand.main)
            settings.setDebugPollingEnabled(demand.debug)
        }
        return demand
    }

    private fun shouldRunService(settings: CollectorSettings): Boolean {
        return settings.runtimeDemand().any || settings.hasPendingWifiPolicy()
    }

    private fun attemptStart(
        context: Context,
        store: TelemetryStore,
        demand: RuntimeDemand,
        category: String,
        successCategory: String,
        failureCategory: String,
        message: String,
        detail: String?
    ) {
        try {
            store.recordEvent(category, message, detail)
            dispatchRuntimeRecovery(context, demand)
            store.recordEvent(successCategory, "Collector service start requested", detail)
        } catch (error: RuntimeException) {
            store.recordEvent(
                failureCategory,
                "Foreground service start failed",
                "${error::class.java.simpleName}: ${error.message ?: "no message"}"
            )
        }
    }

    private fun requestServiceReconcile(
        context: Context,
        demand: RuntimeDemand,
        store: TelemetryStore,
        action: String
    ) {
        val appContext = context.applicationContext
        try {
            store.recordEvent(
                "auto_start_reconcile_requested",
                "Collector already running; requested service reconcile",
                "action=$action channels=${demand.recoveryActions().joinToString(",") { it.name }}"
            )
            CollectorServiceController.checkRuntime(appContext, action == ACTION_WATCHDOG_AUTO_START)
        } catch (error: RuntimeException) {
            store.recordEvent(
                "auto_start_reconcile_failure",
                "Foreground service reconcile request failed",
                "${error::class.java.simpleName}: ${error.message ?: "no message"}"
            )
        }
    }

    private fun dispatchRuntimeRecovery(
        context: Context,
        demand: RuntimeDemand,
        forceKeepAliveStatusCheck: Boolean = false
    ) {
        demand.recoveryActions().forEach { action ->
            when (action) {
                RuntimeRecoveryAction.MAIN -> CollectorServiceController.start(context, forceKeepAliveStatusCheck)
                RuntimeRecoveryAction.BUSINESS -> CollectorServiceController.reconcileTelegram(context, unblockBlocked = false)
                RuntimeRecoveryAction.DEBUG -> CollectorServiceController.reconcileDebug(context)
                RuntimeRecoveryAction.MQTT -> CollectorServiceController.reconcileMqttExport(context)
                RuntimeRecoveryAction.INFLUX -> CollectorServiceController.reconcileInfluxExport(context)
                RuntimeRecoveryAction.TELEGRAM -> CollectorServiceController.reconcileTelegram(context)
                RuntimeRecoveryAction.KEEP_ALIVE -> CollectorServiceController.reconcileKeepAlive(
                    context,
                    forceKeepAliveStatusCheck
                )
            }
        }
    }

    private fun scheduleRetryIfNeeded(context: Context, store: TelemetryStore, retryAttempt: Int) {
        if (retryAttempt >= MAX_RETRY_ATTEMPTS) {
            store.recordEvent(
                "auto_start_retry_exhausted",
                "Collector auto-start retry limit reached",
                "attempt=$retryAttempt"
            )
            return
        }

        scheduleRetry(
            context = context,
            store = store,
            retryAttempt = retryAttempt,
            delayMs = RETRY_DELAY_MS,
            category = "auto_start_retry_scheduled"
        )
    }

    private fun scheduleRetry(
        context: Context,
        store: TelemetryStore,
        retryAttempt: Int,
        delayMs: Long,
        category: String
    ) {
        if (CollectorSettings(context.applicationContext).isUserShutdownRequested()) return
        val nextAttempt = retryAttempt + 1
        val alarmManager = context.getSystemService(AlarmManager::class.java)
        alarmManager.set(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + delayMs,
            retryIntent(context, nextAttempt)
        )
        store.recordEvent(
            category,
            "Scheduled collector auto-start retry",
            "attempt=$nextAttempt delay_ms=$delayMs"
        )
    }

    private fun cancelRetry(context: Context) {
        context.getSystemService(AlarmManager::class.java).cancel(retryIntent(context, 0))
    }

    private fun cancelWatchdog(context: Context) {
        synchronized(watchdogAlarmLock) {
            context.getSystemService(AlarmManager::class.java).cancel(watchdogIntent(context))
            watchdogDueElapsedMs = 0L
        }
    }

    private fun retryIntent(context: Context, retryAttempt: Int): PendingIntent {
        val intent = Intent(context, InternalAutoStartReceiver::class.java).apply {
            action = ACTION_RETRY_AUTO_START
            putExtra(EXTRA_RETRY_ATTEMPT, retryAttempt)
        }
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun watchdogIntent(context: Context): PendingIntent {
        val intent = Intent(context, InternalAutoStartReceiver::class.java).apply {
            action = ACTION_WATCHDOG_AUTO_START
        }
        return PendingIntent.getBroadcast(
            context,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun keepAliveStopRetryIntent(context: Context, retryAttempt: Int): PendingIntent {
        val intent = Intent(context, InternalAutoStartReceiver::class.java).apply {
            action = ACTION_KEEP_ALIVE_STOP_RETRY
            putExtra(EXTRA_KEEP_ALIVE_STOP_RETRY_ATTEMPT, retryAttempt)
        }
        return PendingIntent.getBroadcast(
            context,
            2,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun archiveRetryIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context, 3,
        Intent(context, InternalAutoStartReceiver::class.java).setAction(ACTION_ARCHIVE_STORAGE_RETRY),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )
}

internal object KeepAliveStopRetrySchedule {
    fun delayMs(retryAttempt: Int): Long? = when (retryAttempt) {
        0 -> 60_000L
        1 -> 5 * 60_000L
        2 -> 15 * 60_000L
        else -> null
    }
}
