package com.bydcollector.collector.adb

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.data.direct.DirectHelperOwnerMode
import com.bydcollector.collector.data.direct.DirectVehicleHelper
import com.bydcollector.collector.data.direct.DirectVehicleHelperClient
import com.bydcollector.collector.data.local.TelemetryStore
import com.bydcollector.collector.data.remote.DirectBridgeManager
import com.bydcollector.collector.diagnostics.redactAccessibilityComponents
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.system.RequiredAccessChecker
import com.bydcollector.collector.util.dispatchOperationalEvent
import com.bydcollector.collector.util.sharedOperationalEventExecutor
import com.bydcollector.collector.util.diagnosticDetail
import java.io.File
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class AccessCheckMode {
    NORMAL,
    COLD_START,
    FORCE,
    OBSERVE
}

data class AccessRuntimeSnapshot(
    val permissionsGranted: Boolean = false,
    val adbAuthorized: Boolean = false
)

internal fun grantLogDetail(command: String, result: AdbShellResult? = null): String {
    val accessibility = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES in command
    val operation = if (accessibility) "accessibility_service" else command
    if (result == null) return "command=$operation"
    // A failed settings command can echo the value it was asked to write.
    fun safe(value: String) = if (accessibility) redactAccessibilityComponents(value) else value
    val output = safe(result.output)
    return "command=$operation ok=${result.ok} elapsed_ms=${result.elapsedMs} error=${safe(result.error.orEmpty())} " +
        "output=${if (output.length > 500) output.take(500) + " [truncated]" else output}"
}

//coordinates local access checks and guarantees that a force request replaces all older work
object AdbAuthorizationManager {
    private val coordinator = AdbPipelineCoordinator()
    private val repairThrottle = AccessRepairThrottle(REPAIR_COOLDOWN_MS)
    private val automaticPrompt = AutomaticRsaPromptOnce()

    @Volatile
    private var runtimeSnapshot = AccessRuntimeSnapshot()

    internal fun initializeReminder(app: BydCollectorApplication) {
        AdbReminder.reportFailure = { stage, error ->
            recordObservation(app, "adb_history_$stage", error.diagnosticDetail())
        }
        AdbReminder.onChange = { rejected ->
            if (rejected && runtimeSnapshot.adbAuthorized) {
                runtimeSnapshot = runtimeSnapshot.copy(adbAuthorized = false)
                BydCollectorApplication.dashboardUiStateStore(app).publishAccessStatus(
                    permissionsGranted = runtimeSnapshot.permissionsGranted, adbAuthorized = false)
            }
            com.bydcollector.collector.runtime.RuntimeEndpoint.changed(app)
        }
    }

    fun currentSnapshot(): AccessRuntimeSnapshot = if (com.bydcollector.collector.BuildConfig.RUNTIME_CLIENT) {
        val snapshot = com.bydcollector.collector.runtime.RuntimeClient.state
        AccessRuntimeSnapshot(snapshot.getBoolean("accessPermissions"), snapshot.getBoolean("accessAdb"))
    } else runtimeSnapshot

    /** Bootstrap must not open telemetry databases or depend on the separate UI APK. */
    fun requestStartupAccess(context: Context, manual: Boolean, confirmation: String? = null, onTerminal: (Boolean) -> Unit) {
        val app = context.applicationContext
        if (!AdbReminder.begin(manual, confirmation)) return onTerminal(false)
        val terminalDelivered = AtomicBoolean(false)
        val connected = AtomicBoolean(false)
        val terminal = {
            if (terminalDelivered.compareAndSet(false, true)) {
                AdbReminder.end()
                onTerminal(connected.get())
            }
        }
        val submitted = coordinator.submit(AccessCheckMode.FORCE, onTerminal = terminal) { lease ->
            try {
                val client = AdbLocalClient(File(app.filesDir, "adb_keys"), cancellation = lease.cancellation,
                    eventSink = { category, message, detail -> recordObservation(app, category, "$message ${detail.orEmpty()}") },
                    manualPriority = manual, confirmation = confirmation)
                val result = automaticPrompt.startup(client, manual)
                lease.cancellation.throwIfCancelled()
                val authorized = result.category == "adb_authorization_connected"
                recordObservation(app, "startup_authorization", "manual=$manual category=${result.category} ${result.detail.orEmpty()}")
                if (authorized) {
                    RequiredAccessChecker.missingShellGrantCommands(app).forEach { command ->
                        lease.cancellation.throwIfCancelled()
                        val grant = client.execShell(command, timeoutMs = 10_000)
                        recordObservation(app, "startup_grant", grantLogDetail(command, grant))
                    }
                }
                lease.cancellation.throwIfCancelled()
                publishSnapshot(app, lease, AccessRuntimeSnapshot(!RequiredAccessChecker.hasMissingRequiredAccess(app), authorized)) {
                    connected.set(it.adbAuthorized)
                }
            } catch (error: Exception) {
                recordObservation(app, "startup_error", error.diagnosticDetail())
                publishSnapshot(app, lease, AccessRuntimeSnapshot(
                    runCatching { !RequiredAccessChecker.hasMissingRequiredAccess(app) }.getOrDefault(false), false))
            }
        }
        if (!submitted) terminal()
    }

    fun request(
        context: Context,
        store: TelemetryStore,
        source: String,
        mode: AccessCheckMode,
        helperOwnerMode: DirectHelperOwnerMode = DirectHelperOwnerMode.APP,
        onComplete: ((AccessRuntimeSnapshot) -> Unit)? = null,
        onTerminal: (() -> Unit)? = null
    ): Boolean {
        val appContext = context.applicationContext
        val terminalDelivered = AtomicBoolean(false)
        val interactive = mode == AccessCheckMode.COLD_START || mode == AccessCheckMode.FORCE
        if (interactive) AdbReminder.begin(mode == AccessCheckMode.FORCE)
        val deliverTerminal = {
            if (terminalDelivered.compareAndSet(false, true)) {
                if (interactive) AdbReminder.end()
                onTerminal?.invoke()
            }
        }
        val submitted = coordinator.submit(mode, onTerminal = deliverTerminal) { lease ->
            runCheck(appContext, store, source, mode, helperOwnerMode, lease, onComplete)
        }
        if (!submitted) {
            deliverTerminal()
            store.recordEvent(
                "adb_self_check_in_progress",
                "ADB access self-check is already running",
                "source=$source mode=${mode.name.lowercase()}"
            )
        }
        return submitted
    }

    /** Refreshes OS permissions without opening ADB or changing its last observed status. */
    fun requestObservation(context: Context): Boolean {
        val appContext = context.applicationContext
        if (isUserShutdownRequested(appContext)) return false
        return coordinator.submit(AccessCheckMode.OBSERVE) { lease ->
            runObservation(appContext, lease)
        }
    }

    fun cancelObservation() {
        coordinator.cancel(AccessCheckMode.OBSERVE)
    }

    private fun runCheck(
        appContext: Context,
        store: TelemetryStore,
        source: String,
        mode: AccessCheckMode,
        helperOwnerMode: DirectHelperOwnerMode,
        lease: AdbPipelineLease,
        onComplete: ((AccessRuntimeSnapshot) -> Unit)?
    ) {
        store.recordEvent(
            "adb_self_check_started",
            "ADB access self-check started",
            "source=$source mode=${mode.name.lowercase()}"
        )

        var permissionsGranted = runtimeSnapshot.permissionsGranted
        var adbAuthorized = runtimeSnapshot.adbAuthorized
        try {
            val cancellation = lease.cancellation
            permissionsGranted = !RequiredAccessChecker.hasMissingRequiredAccess(appContext)
            var helperReady = helperReadyAfterRebind(cancellation)
            val repairNeeded = !permissionsGranted || !helperReady
            val repairAllowed = repairNeeded && (
                mode == AccessCheckMode.FORCE || repairThrottle.tryAcquire(SystemClock.elapsedRealtime())
            )

            val needsAuthorization = mode == AccessCheckMode.FORCE ||
                mode == AccessCheckMode.COLD_START || repairAllowed
            if (repairNeeded && !repairAllowed) {
                store.recordEvent(
                    "adb_repair_rate_limited",
                    "ADB access repair skipped by cooldown",
                    "source=$source cooldown_ms=$REPAIR_COOLDOWN_MS"
                )
            }
            if (needsAuthorization) {
                val client = adbClient(appContext, store, cancellation, manualPriority = mode == AccessCheckMode.FORCE)
                adbAuthorized = false
                val authorization = authorize(store, client, source, mode)
                cancellation.throwIfCancelled()
                adbAuthorized = authorization.category == "adb_authorization_connected"
                store.recordEvent(
                    "adb_self_check_result",
                    authorization.message,
                    "source=$source mode=${mode.name.lowercase()} category=${authorization.category} ${authorization.detail.orEmpty()}".trim()
                )

                if (adbAuthorized && repairAllowed) {
                    runRepair(
                        appContext = appContext,
                        store = store,
                        client = client,
                        source = source,
                        helperReady = helperReady,
                        helperOwnerMode = helperOwnerMode,
                        cancellation = cancellation
                    )
                    permissionsGranted = !RequiredAccessChecker.hasMissingRequiredAccess(appContext)
                    helperReady = DirectVehicleHelperClient().isAlive()
                }
            }

            cancellation.throwIfCancelled()
            val completed = AccessRuntimeSnapshot(
                permissionsGranted = permissionsGranted,
                adbAuthorized = adbAuthorized
            )
            if (!publishSnapshot(appContext, lease, completed) {
                    onComplete?.invoke(it)
                }
            ) return

            store.recordEvent(
                "required_access_self_check_result",
                "Required access self-check completed",
                "source=$source permissions=${completed.permissionsGranted} adb=${completed.adbAuthorized} " +
                    "helper=$helperReady adb_handshake=$needsAuthorization " +
                    "missing=${RequiredAccessChecker.missingDetail(appContext)}"
            )
        } catch (_: AdbOperationCancelledException) {
            store.recordEvent(
                "adb_self_check_cancelled",
                "ADB access self-check cancelled",
                "source=$source mode=${mode.name.lowercase()}"
            )
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            store.recordEvent(
                "adb_self_check_cancelled",
                "ADB access self-check interrupted",
                "source=$source mode=${mode.name.lowercase()}"
            )
        } catch (error: Exception) {
            val failed = AccessRuntimeSnapshot(
                permissionsGranted = permissionsGranted,
                adbAuthorized = adbAuthorized
            )
            if (publishSnapshot(appContext, lease, failed) {
                    onComplete?.invoke(it)
                }
            ) {
                store.recordEvent(
                    "adb_self_check_error",
                    "ADB access self-check failed",
                    error.diagnosticDetail("source=$source")
                )
            }
        }
    }

    private fun runObservation(appContext: Context, lease: AdbPipelineLease) {
        try {
            if (isUserShutdownRequested(appContext)) return
            lease.cancellation.throwIfCancelled()
            val permissionsGranted = !RequiredAccessChecker.hasMissingRequiredAccess(appContext)
            lease.cancellation.throwIfCancelled()
            val completed = AccessRuntimeSnapshot(
                permissionsGranted,
                runtimeSnapshot.adbAuthorized
            )
            if (publishSnapshot(
                appContext,
                lease,
                completed
            )) {
                recordObservation(
                    appContext,
                    "permissions_completed",
                    "permissions=${completed.permissionsGranted} adb=${completed.adbAuthorized} " +
                        "adb_source=last_observation adb_handshake=false " +
                        "missing=${RequiredAccessChecker.missingDetail(appContext)}"
                )
            }
        } catch (_: AdbOperationCancelledException) {
            // Cancellation is expected when an interactive check takes ownership.
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            coordinator.publishIfCurrent(lease) {
                recordObservation(
                    appContext,
                    "permissions_error",
                    error.diagnosticDetail("permissions=last_observation adb=last_observation adb_handshake=false")
                )
            }
        }
    }

    private fun publishSnapshot(
        appContext: Context,
        lease: AdbPipelineLease,
        snapshot: AccessRuntimeSnapshot,
        onPublished: ((AccessRuntimeSnapshot) -> Unit)? = null
    ): Boolean = coordinator.publishIfCurrent(lease) {
        // A stream can reject the key while this check is still collecting Android permissions.
        val current = synchronized(AdbReminder) {
            runtimeSnapshot = if (AdbReminder.rejected) snapshot.copy(adbAuthorized = false) else snapshot
            BydCollectorApplication.dashboardUiStateStore(appContext).publishAccessStatus(
                permissionsGranted = runtimeSnapshot.permissionsGranted,
                adbAuthorized = runtimeSnapshot.adbAuthorized
            )
            runtimeSnapshot
        }
        try {
            onPublished?.invoke(current)
        } catch (error: RuntimeException) {
            Log.w(TAG, "Access status callback failed", error)
        }
    }

    private fun recordObservation(context: Context, result: String, detail: String) {
        val app = context.applicationContext as BydCollectorApplication
        dispatchOperationalEvent(sharedOperationalEventExecutor) {
            app.operationalEventJournal.append(
                Instant.now().toString(),
                SystemClock.elapsedRealtime(),
                "adb_access_observation",
                result,
            detail.take(32_768)
            )
        }
    }

    private fun isUserShutdownRequested(context: Context): Boolean = context
        .getSharedPreferences(CollectorSettings.PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(CollectorSettings.KEY_USER_SHUTDOWN, false)

    private const val TAG = "AdbAuthorization"

    private fun authorize(
        store: TelemetryStore,
        client: AdbLocalClient,
        source: String,
        mode: AccessCheckMode
    ): AdbAuthorizationResult {
        if (mode == AccessCheckMode.FORCE) return client.requestAuthorization()

        val check = client.checkAuthorization()
        if (check.category != "adb_authorization_required" || check.reauthorizationRequired || mode != AccessCheckMode.COLD_START) {
            return check
        }

        return automaticPrompt.automatic(client) {
            store.recordEvent(
                "adb_auto_prompt_once_started",
                "Sending one automatic RSA public key prompt",
                "source=$source key=${client.keyFingerprint().take(16)}"
            )
        } ?: check.also {
            store.recordEvent(
                "adb_auto_prompt_skipped",
                "ADB automatic RSA prompt already sent or in progress in this app process",
                "source=$source"
            )
        }
    }

    private fun runRepair(
        appContext: Context,
        store: TelemetryStore,
        client: AdbLocalClient,
        source: String,
        helperReady: Boolean,
        helperOwnerMode: DirectHelperOwnerMode,
        cancellation: AdbCancellation
    ) {
        RequiredAccessChecker.missingShellGrantCommands(appContext).forEachIndexed { index, command ->
            cancellation.throwIfCancelled()
            store.recordEvent(
                "adb_permission_grant_started",
                "Granting missing required access through local ADB",
                "source=$source index=$index ${grantLogDetail(command)}"
            )
            val result = client.execShell(command, timeoutMs = 10_000)
            store.recordEvent(
                if (result.ok) "adb_permission_grant_success" else "adb_permission_grant_failed",
                if (result.ok) "Required access grant command completed" else "Required access grant command failed",
                "source=$source ${grantLogDetail(command, result)}"
            )
        }

        if (!helperReady) {
            val bridge = DirectBridgeManager.ensureRunning(
                context = appContext,
                adbClient = client,
                ownerMode = helperOwnerMode,
                cancellation = cancellation
            )
            store.recordEvent(
                if (bridge.ok) "direct_helper_ready" else "direct_helper_unavailable",
                if (bridge.ok) "Direct autoservice helper is ready" else "Direct autoservice helper is unavailable",
                "source=$source ${bridge.message}"
            )
        }
    }

    internal fun helperReadyAfterRebind(
        cancellation: AdbCancellation,
        helper: DirectVehicleHelper = DirectVehicleHelperClient(),
        pause: (Long) -> Unit = Thread::sleep
    ): Boolean {
        cancellation.throwIfCancelled()
        // isAlive includes the current protocol handshake. APP/GAP is a policy label, not readiness.
        if (helper.isAlive()) return true
        try {
            pause(HELPER_REBIND_WAIT_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AdbOperationCancelledException()
        }
        cancellation.throwIfCancelled()
        return helper.isAlive()
    }

    private fun adbClient(
        appContext: Context,
        store: TelemetryStore?,
        cancellation: AdbCancellation,
        manualPriority: Boolean
    ): AdbLocalClient {
        return AdbLocalClient(
            keyDir = File(appContext.filesDir, "adb_keys"),
            eventSink = store?.let { sink -> { category, message, detail -> sink.recordEvent(category, message, detail) } },
            cancellation = cancellation,
            manualPriority = manualPriority
        )
    }

    private const val HELPER_REBIND_WAIT_MS = 1_000L
    private const val REPAIR_COOLDOWN_MS = 60_000L
}

/** AUTO_ONCE is spent only when the public-key write begins; failures before it keep the prompt available. */
internal class AutomaticRsaPromptOnce {
    private val state = AtomicInteger(AVAILABLE)

    fun startup(client: AdbLocalClient, manual: Boolean): AdbAuthorizationResult {
        val check = client.checkAuthorizationReadOnly()
        if (check.category != "adb_authorization_required" || (!manual && check.reauthorizationRequired)) return check
        return if (manual) manualPrompt(client) else automatic(client) ?: check
    }

    /** Null when this process already sent its automatic prompt or another attempt holds it. */
    fun automatic(client: AdbLocalClient, onClaimed: () -> Unit = {}): AdbAuthorizationResult? {
        if (!state.compareAndSet(AVAILABLE, CLAIMED)) return null
        return try {
            onClaimed()
            client.requestAuthorization()
        } finally {
            if (client.publicKeySendStarted) state.set(SPENT) else state.compareAndSet(CLAIMED, AVAILABLE)
        }
    }

    /** Manual Grant is never gated; a prompt it sends also covers the automatic one. */
    fun manualPrompt(client: AdbLocalClient): AdbAuthorizationResult = try {
        client.requestAuthorization()
    } finally {
        if (client.publicKeySendStarted) state.set(SPENT)
    }

    private companion object {
        const val AVAILABLE = 0
        const val CLAIMED = 1
        const val SPENT = 2
    }
}

internal class AccessRepairThrottle(private val intervalMs: Long) {
    private var lastAttemptAtMs: Long? = null

    @Synchronized
    fun tryAcquire(nowMs: Long): Boolean {
        val last = lastAttemptAtMs
        if (last != null && nowMs - last < intervalMs) return false
        lastAttemptAtMs = nowMs
        return true
    }
}

internal class AdbPipelineCoordinator {
    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bydcollector-adb-access").apply { isDaemon = true }
    }
    private val replacementExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "bydcollector-adb-replace").apply { isDaemon = true }
    }
    private var generation = 0L
    private var active: AdbPipelineLease? = null

    fun submit(
        mode: AccessCheckMode,
        onTerminal: (() -> Unit)? = null,
        block: (AdbPipelineLease) -> Unit
    ): Boolean {
        synchronized(lock) {
            val previous = active
            val replace = mode == AccessCheckMode.FORCE ||
                (mode != AccessCheckMode.OBSERVE && previous?.mode == AccessCheckMode.OBSERVE) ||
                (mode == AccessCheckMode.COLD_START && previous?.mode == AccessCheckMode.NORMAL)
            if (previous != null && !replace) return false

            val lease = AdbPipelineLease(++generation, mode, onTerminal)
            val task = FutureTask<Unit> {
                try {
                    val shouldRun = synchronized(lock) {
                        active === lease && !lease.cancellation.isCancelled
                    }
                    if (shouldRun) block(lease)
                } finally {
                    synchronized(lock) {
                        if (active === lease) active = null
                    }
                    lease.terminal()
                }
            }
            lease.task = task
            active = lease
            if (previous == null) {
                runCatching { executor.execute(task) }.onFailure {
                    if (active === lease) active = null
                    lease.terminal()
                    return false
                }
            } else {
                runCatching {
                    replacementExecutor.execute {
                        previous.cancel()
                        synchronized(lock) {
                            if (active === lease) {
                                runCatching { executor.execute(task) }.onFailure {
                                    active = null
                                    lease.terminal()
                                }
                            } else {
                                lease.terminal()
                            }
                        }
                    }
                }.onFailure {
                    synchronized(lock) {
                        if (active === lease) active = null
                    }
                    lease.terminal()
                    return false
                }
            }
            return true
        }
    }

    fun publishIfCurrent(lease: AdbPipelineLease, publish: () -> Unit): Boolean {
        synchronized(lock) {
            if (active !== lease || lease.cancellation.isCancelled) return false
            publish()
            return true
        }
    }

    fun cancel(mode: AccessCheckMode) {
        val lease = synchronized(lock) {
            active?.takeIf { it.mode == mode }?.also { active = null }
        }
        lease?.cancel()
    }
}

internal class AdbPipelineLease(
    val generation: Long,
    val mode: AccessCheckMode,
    private val onTerminal: (() -> Unit)? = null
) {
    val cancellation = AdbCancellation()
    lateinit var task: FutureTask<Unit>
    private val terminalDelivered = AtomicBoolean(false)

    fun terminal() {
        if (terminalDelivered.compareAndSet(false, true)) onTerminal?.invoke()
    }

    fun cancel() {
        cancellation.cancel()
        task.cancel(true)
        terminal()
    }

}
