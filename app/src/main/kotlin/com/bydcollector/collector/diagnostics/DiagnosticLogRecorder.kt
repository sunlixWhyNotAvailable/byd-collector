package com.bydcollector.collector.diagnostics

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.BuildConfig
import com.bydcollector.collector.adb.AdbLocalClient
import com.bydcollector.collector.data.local.TelemetryDatabaseHelper
import com.bydcollector.collector.data.local.TelegramDiagnosticRow
import com.bydcollector.collector.data.local.TelegramDiagnosticSnapshot
import com.bydcollector.collector.data.trips.TripCompression
import com.bydcollector.collector.data.trips.TripDatabaseHelper
import com.bydcollector.collector.data.trips.TripRouteDiagnosticEvidence
import com.bydcollector.collector.data.trips.TripSession
import com.bydcollector.collector.maintenance.ArchiveStorageItemState
import com.bydcollector.collector.maintenance.ArchiveStorageItemsRead
import com.bydcollector.collector.maintenance.ArchiveStorageJobStatus
import com.bydcollector.collector.maintenance.ArchiveShareLeaseRegistry
import com.bydcollector.collector.maintenance.DbMaintenanceRuntimeStatus
import com.bydcollector.collector.ha.HaIntegrationCategories
import com.bydcollector.collector.influx.InfluxConfig
import com.bydcollector.collector.influx.InfluxRuntimeDiagnostics
import com.bydcollector.collector.influx.InfluxRuntimeDiagnosticsProcess
import com.bydcollector.collector.influx.safeInfluxDiagnosticHost
import com.bydcollector.collector.keepalive.KeepAliveProtocol
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.util.sharedOperationalEventExecutor
import com.bydcollector.collector.util.dispatchOperationalEvent
import com.bydcollector.collector.util.diagnosticDetail
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

data class DiagnosticShutdownLogcatResult(val runToken: String?, val closeError: String?)

enum class DiagnosticShareStage { COLLECTING, SANITIZING, ZIPPING, PREPARING_SHARE }

internal fun ownedLogcatCommand(runToken: String): String {
    require(runToken.matches(Regex("[a-f0-9]{32}"))) { "Invalid logcat ownership token" }
    return "export ${DiagnosticLogRecorder.LOGCAT_OWNER_ENV} BYDCOLLECTOR_LOGCAT_RUN=$runToken; " +
        "exec logcat -b all -v threadtime"
}

internal data class DiagnosticTripSelection(
    val selection: String,
    val session: TripSession?
)

internal fun selectDiagnosticTrip(
    pendingTripId: String?,
    pendingPowerSessionId: String?,
    findByPowerSessionId: (String) -> TripSession?,
    findNewestClosed: () -> TripSession?
): DiagnosticTripSelection {
    val pending = pendingTripId?.takeIf(String::isNotBlank)
    if (pending != null) {
        val parent = pendingPowerSessionId?.takeIf(String::isNotBlank)
            ?: return DiagnosticTripSelection("pending_unlinked", null)
        return findByPowerSessionId(parent)?.let { DiagnosticTripSelection("pending", it) }
            ?: DiagnosticTripSelection("pending_missing", null)
    }
    return findNewestClosed()?.let { DiagnosticTripSelection("newest_closed", it) }
        ?: DiagnosticTripSelection("none", null)
}

//captures a small support bundle without making dashboard refresh perform zip work
object DiagnosticLogRecorder {
    private const val DIAGNOSTICS_DIR = "diagnostics"
    private const val DIAGNOSTIC_SHARES_DIR = "diagnostic_shares"
    private const val LATEST_ZIP_NAME = "bydcollector_diagnostics_latest.zip"
    private const val EVENTS_SNAPSHOT_NAME = "collector_events_snapshot.txt"
    internal const val INFLUX_EVIDENCE_NAME = "influx_evidence.txt"
    internal const val INFLUX_EVIDENCE_MAX_BYTES = 128 * 1024
    private const val TRIPS_TELEGRAM_EVIDENCE_NAME = "trips_telegram_evidence.txt"
    internal const val TRIPS_TELEGRAM_EVIDENCE_MAX_BYTES = 64 * 1024
    private const val TELEGRAM_EVIDENCE_ROW_LIMIT = 64
    private const val KEEP_ALIVE_LOG_PATH = "/data/local/tmp/bydcollector_keepalive.log"
    private const val KEEP_ALIVE_LOG_SNAPSHOT_NAME = "bydcollector_keepalive.log"
    private const val KEEP_ALIVE_LOG_STATUS_NAME = "bydcollector_keepalive_status.txt"
    private const val KEEP_ALIVE_LOG_TAIL_BYTES = 512 * 1024
    private const val SHARE_PREPARE_HEADROOM_BYTES = 16L * 1024L * 1024L
    private const val OPERATIONAL_JOURNAL_BARRIER_TIMEOUT_MS = 5_000L
    private const val LOGCAT_COMMAND = "logcat -b all -v threadtime"
    val LOGCAT_OWNER_ENV = "BYDCOLLECTOR_LOGCAT_OWNER=${BuildConfig.APPLICATION_ID}"
    internal const val LOGCAT_SEGMENT_BYTES = 16L * 1024L * 1024L
    internal const val LOGCAT_SEGMENT_COUNT = 8
    internal const val SHARE_HANDOFF_RETENTION_MS = ArchiveShareLeaseRegistry.LEASE_TTL_MS

    private val workLock = Any()
    private val mutableShareStage = MutableStateFlow<DiagnosticShareStage?>(null)
    val shareStage = mutableShareStage.asStateFlow()
    internal fun displayShareStage(value: DiagnosticShareStage?) {
        check(BuildConfig.RUNTIME_CLIENT)
        mutableShareStage.value = value
    }
    private val stateLock = Any()
    @Volatile private var adbStream: AdbLocalClient.AdbShellStream? = null
    @Volatile private var activeRunDir: File? = null
    @Volatile private var activeContext: Context? = null
    private var activeRunToken: String? = null
    private var captureGeneration = 0L

    fun isRecording(): Boolean {
        if (BuildConfig.RUNTIME_CLIENT) return com.bydcollector.collector.runtime.RuntimeClient.state.getBoolean("recording")
        synchronized(stateLock) {
            val current = adbStream
            if (current?.isAlive == true) return true
            if (current != null || activeRunDir != null || activeContext != null) {
                adbStream = null
                activeRunDir = null
                activeContext = null
                activeRunToken = null
            }
            return false
        }
    }

    fun start(context: Context): File {
        synchronized(workLock) {
            val settings = CollectorSettings(context.applicationContext)
            check(!settings.isUserShutdownRequested()) { "Collector is shutting down" }
            val current = captureState()
            if (current.stream?.isAlive == true) return current.runDir ?: logRoot(context)

            val appContext = context.applicationContext
            val generation = synchronized(stateLock) { ++captureGeneration }
            val runToken = UUID.randomUUID().toString().replace("-", "")
            //creates one run directory per recording so logs, events, and notes describe the same incident window
            val runDir = createDiagnosticRunDirectory(logRoot(appContext), timestamp())
            try {
                File(runDir, "diagnostic_info.txt").writeText(
                    buildString {
                        appendLine("started_at=${timestamp()}")
                        appendLine("package=${BuildConfig.APPLICATION_ID}")
                        appendLine("log_dir=${runDir.absolutePath}")
                        appendLine("logcat_run=$runToken")
                    },
                    Charsets.UTF_8
                )
                writeCollectorEventsSnapshot(appContext, runDir)
                writeKeepAliveLogNote(runDir)
                //updates latest zip only at explicit diagnostics lifecycle points, never from passive ui state loading
                writeLatestZip(appContext, runDir)

                check(!settings.isUserShutdownRequested()) { "Collector is shutting down" }
                val output = DiagnosticLogcatOutputStream(runDir)
                val stream = try {
                    AdbLocalClient(File(appContext.filesDir, "adb_keys")).openShellStream(
                        command = ownedLogcatCommand(runToken),
                        output = output
                    )
                } catch (error: Throwable) {
                    runCatching { output.close() }
                    throw error
                }
                val accepted = synchronized(stateLock) {
                    if (generation != captureGeneration || settings.isUserShutdownRequested()) false else {
                        adbStream = stream
                        activeRunDir = runDir
                        activeContext = appContext
                        activeRunToken = runToken
                        true
                    }
                }
                if (!accepted) {
                    stream.close()
                    error("Logcat start cancelled by Shutdown")
                }
            } catch (error: Throwable) {
                File(runDir, "logcat_error.txt").writeText(
                    "full_system_logcat_unavailable=${error::class.java.simpleName}: ${error.message ?: "no message"}\n" +
                        "command=$LOGCAT_COMMAND\n",
                    Charsets.UTF_8
                )
                if (!settings.isUserShutdownRequested()) writeLatestZip(context, runDir)
                throw IllegalStateException("Full system logcat unavailable: ${error.message ?: error::class.java.simpleName}", error)
            }
            return runDir
        }
    }

    fun stop(): File? {
        synchronized(workLock) {
            val state = captureState()
            try {
                state.stream?.close()
                state.runDir?.let {
                    File(it, "stopped.txt").writeText("stopped_at=${timestamp()}\n", Charsets.UTF_8)
                    state.context?.let { appContext -> writeCollectorEventsSnapshot(appContext, it) }
                    writeKeepAliveLogNote(it)
                    writeLatestZipFromRunDir(it)
                }
                return state.runDir
            } finally {
                synchronized(stateLock) {
                    if (adbStream === state.stream) {
                        adbStream = null
                        activeRunDir = null
                        activeContext = null
                        activeRunToken = null
                    }
                }
            }
        }
    }

    // Local close is not proof of remote exit. The shutdown finalizer checks the
    // exact ownership environment and process start time before stopping logcat.
    // Do not wait for workLock: Share/Stop may currently be building a large ZIP.
    fun stopForShutdown(): DiagnosticShutdownLogcatResult {
        val state = synchronized(stateLock) {
            captureGeneration++
            val state = CaptureState(adbStream, activeRunDir, activeContext, activeRunToken)
            adbStream = null
            activeRunDir = null
            activeContext = null
            activeRunToken = null
            state
        }
        val closeError = runCatching { state.stream?.close() }.exceptionOrNull()?.let {
            "${it::class.java.simpleName}: ${diagnosticSafeText(it.message)}"
        }
        return DiagnosticShutdownLogcatResult(state.runToken, closeError)
    }

    fun prepareShareBundle(context: Context): File {
        synchronized(workLock) {
            val appContext = context.applicationContext
            val root = logRoot(appContext)
            val captureStamp = timestamp()
            val application = appContext as BydCollectorApplication
            val sourceSize = diagnosticShareSourceBytes(
                diagnosticLogcatSourceBytes(root, captureState().runDir),
                application.operationalEventJournal.retainedBytes(),
                application.maintenanceEventJournal.retainedBytes()
            )
            val shareRoot = shareRoot(appContext)
            check(
                hasDiagnosticShareSpace(
                    usableBytes = shareRoot.usableSpace,
                    sourceBytes = sourceSize,
                    headroomBytes = SHARE_PREPARE_HEADROOM_BYTES
                )
            ) { "Insufficient storage for diagnostics share" }
            val snapshotDir = createDiagnosticSnapshotDirectory(root, captureStamp)
            val startedAt = System.nanoTime()
            var phaseStartedAt = startedAt
            val timings = linkedMapOf<DiagnosticShareStage, Long>()
            var outcome = "failed"
            var zipBytes = 0L
            fun finishPhase() {
                val now = System.nanoTime()
                mutableShareStage.value?.let { timings[it] = TimeUnit.NANOSECONDS.toMillis(now - phaseStartedAt) }
                phaseStartedAt = now
            }
            fun nextPhase(stage: DiagnosticShareStage) {
                finishPhase()
                mutableShareStage.value = stage
            }
            mutableShareStage.value = DiagnosticShareStage.COLLECTING
            return try {
                val logcatStatus = writeLogcatSnapshot(root, snapshotDir)
                val journalStatus = writeOperationalJournalSnapshot(appContext, snapshotDir)
                val archiveStateStatus = writeArchiveStorageStateSnapshot(appContext, snapshotDir)
                val databaseStatus = writeCollectorEventsSnapshot(appContext, snapshotDir)
                val helperStatus = writeKeepAliveLogSnapshot(appContext, snapshotDir)
                val usbStateStatus = writeUsbStateSnapshot(appContext, snapshotDir)
                val wakeDiscoveryStatus = writeWakeDiscoverySnapshot(appContext, snapshotDir)
                val telemetryHelperStatus = writeTelemetryHelperSnapshot(appContext, snapshotDir)
                val tripsTelegramStatus = writeTripsTelegramEvidence(appContext, snapshotDir)
                val businessStatus = writeBusinessRuntimeEvidence(appContext, snapshotDir)
                val influxStatus = writeInfluxEvidence(appContext, snapshotDir)
                File(snapshotDir, "diagnostic_info.txt").writeText(
                    buildString {
                        appendLine("captured_at=${timestampIso()}")
                        appendLine("package=${BuildConfig.APPLICATION_ID}")
                        appendLine("version=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                        appendLine("snapshot=${snapshotDir.name}")
                        appendLine("logcat=$logcatStatus")
                        appendLine("operational_journal=$journalStatus")
                        appendLine("archive_storage_state=$archiveStateStatus")
                        appendLine("collector_events=$databaseStatus")
                        appendLine("keep_alive_log=$helperStatus")
                        appendLine("keep_alive_usb_state=$usbStateStatus")
                        appendLine("wake_discovery=$wakeDiscoveryStatus")
                        appendLine("telemetry_helper=$telemetryHelperStatus")
                        appendLine("trips_telegram_evidence=$tripsTelegramStatus")
                        appendLine("business_runtime=$businessStatus")
                        appendLine("influx_evidence=$influxStatus")
                    },
                    Charsets.UTF_8
                )
                nextPhase(DiagnosticShareStage.SANITIZING)
                val sanitized = sanitizeDiagnosticSnapshot(snapshotDir)
                val journalTimeBoundsStatus = writeJournalTimeBounds(snapshotDir, sanitized.journalBounds)
                nextPhase(DiagnosticShareStage.ZIPPING)
                File(snapshotDir, "diagnostic_info.txt").appendText(
                    "privacy=${sanitized.privacyStatus}\njournal_time_bounds=$journalTimeBoundsStatus\n" +
                        "source_bytes=$sourceSize\n" +
                        timings.entries.joinToString("") { "${it.key.name.lowercase(Locale.ROOT)}_ms=${it.value}\n" },
                    Charsets.UTF_8
                )
                val latestZip = latestZip(appContext).also { writeLatestZip(it, snapshotDir) }
                zipBytes = latestZip.length()
                nextPhase(DiagnosticShareStage.PREPARING_SHARE)
                val handedOff = createDiagnosticShareCopy(latestZip, shareRoot, captureStamp)
                pruneExpiredDiagnosticShareFiles(
                    shareRoot,
                    System.currentTimeMillis(),
                    SHARE_HANDOFF_RETENTION_MS,
                    protectedFile = handedOff
                )
                outcome = "ready"
                handedOff
            } finally {
                try {
                    snapshotDir.deleteRecursively()
                } finally {
                    finishPhase()
                    val lastStage = mutableShareStage.value
                    mutableShareStage.value = null
                    val detail = "outcome=$outcome last_stage=$lastStage source_bytes=$sourceSize zip_bytes=$zipBytes " +
                        "total_ms=${TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)} " +
                        timings.entries.joinToString(" ") { "${it.key.name.lowercase(Locale.ROOT)}_ms=${it.value}" }
                    val at = timestampIso()
                    val elapsed = android.os.SystemClock.elapsedRealtime()
                    // The completed ZIP cannot contain its own compression timing; retain it for the next share.
                    dispatchOperationalEvent(sharedOperationalEventExecutor) {
                        application.operationalEventJournal.append(at, elapsed, "diagnostics", "share_timing", detail)
                    }
                }
            }
        }
    }

    fun clearCompleted(context: Context): DiagnosticClearResult {
        synchronized(workLock) {
            val appContext = context.applicationContext
            val active = captureState().runDir?.takeIf { isRecording() }
            var removed = 0
            val warnings = mutableListOf<String>()
            runCatching { clearCompletedDiagnosticFiles(logRoot(appContext), active) }
                .onSuccess { removed += it }
                .onFailure { warnings += "diagnostic_files=${it::class.java.simpleName}: ${it.message ?: "no message"}" }
            runCatching {
                pruneExpiredDiagnosticShareFiles(
                    File(appContext.cacheDir, DIAGNOSTIC_SHARES_DIR),
                    System.currentTimeMillis(),
                    SHARE_HANDOFF_RETENTION_MS
                )
            }.onSuccess { removed += it }
                .onFailure { warnings += "share_cache=${it::class.java.simpleName}: ${it.message ?: "no message"}" }
            runCatching { InfluxRuntimeDiagnosticsProcess.instance.flushSummary("clear") }
                .onFailure { warnings += "influx_summary_flush=${it::class.java.simpleName}" }
            runCatching {
                val application = appContext as BydCollectorApplication
                clearDiagnosticJournalsOnExecutor(
                    executor = sharedOperationalEventExecutor,
                    timeoutMs = OPERATIONAL_JOURNAL_BARRIER_TIMEOUT_MS,
                    clearOperational = application.operationalEventJournal::clear,
                    clearMaintenance = application.maintenanceEventJournal::clear
                )
            }.onSuccess { execution ->
                execution.result?.let { result ->
                    removed += result.removed
                    warnings += result.warnings
                }
                execution.warning?.let { warnings += "diagnostic_journal_clear=$it" }
            }.onFailure { error ->
                warnings += "diagnostic_journal_clear=${error::class.java.simpleName}: ${diagnosticSafeText(error.message)}"
            }
            val helperResult = runCatching {
                AdbLocalClient(File(appContext.filesDir, "adb_keys")).execShell(
                    command = ": > $KEEP_ALIVE_LOG_PATH",
                    timeoutMs = 10_000,
                    allowAuthorizationPrompt = false
                )
            }.getOrElse { error ->
                warnings += "keep_alive_log=${error::class.java.simpleName}: ${error.message ?: "no message"}"
                null
            }
            if (helperResult != null && !helperResult.ok) {
                warnings += "keep_alive_log=${helperResult.error ?: "truncate failed"}"
            }
            runCatching { HelperDiagnosticTransport.clear(appContext) }
                .onSuccess { warning -> warning?.let(warnings::add) }
                .onFailure { warnings += "helper_diagnostics=${it::class.java.simpleName}: ${diagnosticSafeText(it.message)}" }
            return DiagnosticClearResult(removed = removed, warnings = warnings)
        }
    }

    private data class CaptureState(
        val stream: AdbLocalClient.AdbShellStream?,
        val runDir: File?,
        val context: Context?,
        val runToken: String?
    )

    private fun captureState(): CaptureState = synchronized(stateLock) {
        CaptureState(adbStream, activeRunDir, activeContext, activeRunToken)
    }

    private fun logRoot(context: Context): File {
        val root = File(context.filesDir, DIAGNOSTICS_DIR)
        check(root.isDirectory || root.mkdirs()) { "Failed to create diagnostics directory: ${root.absolutePath}" }
        return root
    }

    private fun latestZip(context: Context): File = File(logRoot(context), LATEST_ZIP_NAME)

    private fun shareRoot(context: Context): File {
        val root = File(context.cacheDir, DIAGNOSTIC_SHARES_DIR)
        check(root.isDirectory || root.mkdirs()) { "Failed to create diagnostic share directory: ${root.absolutePath}" }
        return root
    }

    private fun writeKeepAliveLogNote(runDir: File) {
        File(runDir, KEEP_ALIVE_LOG_SNAPSHOT_NAME).writeText(
            "source_path=$KEEP_ALIVE_LOG_PATH\n",
            Charsets.UTF_8
        )
    }

    private fun writeOperationalJournalSnapshot(context: Context, runDir: File): String {
        val application = context.applicationContext as BydCollectorApplication
        val flushStatus = runCatching {
            InfluxRuntimeDiagnosticsProcess.instance.flushSummary("share")
        }.fold({ "ok" }, { "error=${it::class.java.simpleName}" })
        val barrierStatus = awaitOperationalEventBarrier(
            sharedOperationalEventExecutor,
            OPERATIONAL_JOURNAL_BARRIER_TIMEOUT_MS
        )
        val statuses = listOf(
            snapshotJournal("operational_journal", application.operationalEventJournal, runDir),
            snapshotJournal("maintenance_journal", application.maintenanceEventJournal, runDir)
        )
        val complete = flushStatus == "ok" && barrierStatus == "ok" && statuses.all { it.startsWith("ok") }
        return buildString {
            append(if (complete) "ok" else "partial")
            append(" influx_flush=$flushStatus event_barrier=$barrierStatus")
            statuses.forEach { append(' ').append(it) }
        }
    }

    private fun snapshotJournal(name: String, journal: OperationalEventJournal, runDir: File): String {
        val output = File(runDir, name)
        return runCatching {
            val count = journal.snapshotTo(output)
            val bytes = output.listFiles().orEmpty().filter(File::isFile).sumOf(File::length)
            File(output, "status.txt").writeText(
                "status=ok\nsegments=$count\nbytes=$bytes\n",
                Charsets.UTF_8
            )
            "ok name=$name segments=$count bytes=$bytes"
        }.getOrElse { error ->
            runCatching {
                check(output.isDirectory || output.mkdirs())
                File(output, "status.txt").writeText(
                    "status=error\nerror=${error::class.java.simpleName}: ${diagnosticSafeText(error.message)}\n",
                    Charsets.UTF_8
                )
            }
            "error name=$name type=${error::class.java.simpleName}"
        }
    }

    private fun writeArchiveStorageStateSnapshot(context: Context, runDir: File): String {
        val output = File(runDir, "archive_storage_state.json")
        return runCatching {
            val settings = CollectorSettings(context.applicationContext)
            val job = settings.archiveStorageJobStatus()
            val items = settings.archiveStorageItemsRead()
            val maintenance = settings.dbMaintenanceStatus()
            val json = buildArchiveStorageStateJson(
                job,
                items,
                settings.archiveStorageAuditOperationId(),
                maintenance
            )
            output.writeText(json.toString() + "\n", Charsets.UTF_8)
            when (items) {
                ArchiveStorageItemsRead.Missing -> "ok items=0 state=missing"
                is ArchiveStorageItemsRead.Valid -> "ok items=${items.items.size} state=valid"
                is ArchiveStorageItemsRead.Corrupt -> "partial items=unavailable state=corrupt"
            }
        }.getOrElse { error ->
            runCatching {
                File(runDir, "archive_storage_state_status.txt").writeText(
                    "status=error\nerror=${error::class.java.simpleName}: ${diagnosticSafeText(error.message)}\n",
                    Charsets.UTF_8
                )
            }
            "error type=${error::class.java.simpleName}"
        }
    }

    private fun writeJournalTimeBounds(snapshotDir: File, bounds: Map<String, DiagnosticJournalTimeBounds>): String {
        return runCatching {
            val operational = bounds.getValue("operational_journal")
            val maintenance = bounds.getValue("maintenance_journal")
            val partial = listOf(operational, maintenance).any {
                it.invalidRecords > 0 || it.failedFiles > 0
            }
            val present = operational.records > 0 || maintenance.records > 0
            val status = when {
                partial -> "partial"
                present -> "ok"
                else -> "empty"
            }
            File(snapshotDir, "journal_time_bounds.txt").writeText(
                buildString {
                    appendLine("status=$status")
                    appendJournalBounds("operational", operational)
                    appendJournalBounds("maintenance", maintenance)
                },
                Charsets.UTF_8
            )
            status
        }.getOrElse { "error=${it.javaClass.simpleName}" }
    }

    private fun StringBuilder.appendJournalBounds(name: String, bounds: DiagnosticJournalTimeBounds) {
        appendLine("${name}_first_timestamp=${bounds.firstTimestamp ?: "none"}")
        appendLine("${name}_last_timestamp=${bounds.lastTimestamp ?: "none"}")
        appendLine("${name}_records=${bounds.records}")
        appendLine("${name}_invalid_records=${bounds.invalidRecords}")
        appendLine("${name}_failed_files=${bounds.failedFiles}")
    }

    private fun writeLogcatSnapshot(root: File, runDir: File): String {
        val stateSnapshot = captureState()
        val active = stateSnapshot.runDir?.takeIf { stateSnapshot.stream?.isAlive == true && it.isDirectory }
        val source = active ?: latestCompletedDiagnosticRun(root)
        val state = when {
            source == null -> "none"
            source == active -> "active"
            File(source, "logcat_error.txt").isFile -> "failed"
            File(source, "stopped.txt").isFile -> "stopped"
            else -> "orphaned"
        }
        val destination = File(runDir, "logcat")
        var copiedFiles = 0
        var copiedBytes = 0L
        var errorText: String? = null
        if (source != null) {
            runCatching {
                check(destination.isDirectory || destination.mkdirs()) {
                    "Failed to create logcat snapshot directory: ${destination.absolutePath}"
                }
                source.listFiles().orEmpty()
                    .filter { file ->
                        file.isFile && (
                            file.name.startsWith("logcat_") ||
                                file.name == "diagnostic_info.txt" ||
                                file.name == "logcat_error.txt" ||
                                file.name == "stopped.txt"
                            )
                    }
                    .forEach { file ->
                        val copy = File(destination, file.name)
                        file.copyTo(copy, overwrite = true)
                        copiedFiles += 1
                        copiedBytes += copy.length()
                    }
            }.onFailure { error ->
                errorText = "${error::class.java.simpleName}: ${error.message ?: "no message"}"
            }
        }
        File(runDir, "logcat_provenance.txt").writeText(
            buildString {
                appendLine("captured_at=${timestampIso()}")
                appendLine("state=$state")
                appendLine("source_run=${source?.name ?: "none"}")
                appendLine("copied_files=$copiedFiles")
                appendLine("copied_bytes=$copiedBytes")
                errorText?.let { appendLine("copy_error=$it") }
                if (state == "active") appendLine("note=point-in-time best-effort copy of a live stream")
            },
            Charsets.UTF_8
        )
        return if (errorText == null) "$state files=$copiedFiles" else "$state partial"
    }

    private fun writeKeepAliveLogSnapshot(context: Context, runDir: File): String {
        val output = File(runDir, KEEP_ALIVE_LOG_SNAPSHOT_NAME)
        val status = File(runDir, KEEP_ALIVE_LOG_STATUS_NAME)
        return runCatching {
            val result = AdbLocalClient(File(context.filesDir, "adb_keys")).execShell(
                command = "tail -c $KEEP_ALIVE_LOG_TAIL_BYTES $KEEP_ALIVE_LOG_PATH 2>/dev/null",
                timeoutMs = 10_000,
                allowAuthorizationPrompt = false
            )
            if (!result.ok) {
                status.writeText(
                    "status=unavailable\nsource_path=$KEEP_ALIVE_LOG_PATH\nlimit_bytes=$KEEP_ALIVE_LOG_TAIL_BYTES\n" +
                        "error=${result.error ?: "read failed"}\nelapsed_ms=${result.elapsedMs}\n",
                    Charsets.UTF_8
                )
                "unavailable"
            } else {
                output.writeText(result.output, Charsets.UTF_8)
                status.writeText(
                    "status=ok\nsource_path=$KEEP_ALIVE_LOG_PATH\nlimit_bytes=$KEEP_ALIVE_LOG_TAIL_BYTES\n" +
                        "captured_bytes=${output.length()}\nelapsed_ms=${result.elapsedMs}\n",
                    Charsets.UTF_8
                )
                "ok bytes=${output.length()}"
            }
        }.getOrElse { error ->
            runCatching {
                status.writeText(
                    "status=error\nsource_path=$KEEP_ALIVE_LOG_PATH\nlimit_bytes=$KEEP_ALIVE_LOG_TAIL_BYTES\n" +
                        "error=${error::class.java.simpleName}: ${error.message ?: "no message"}\n",
                    Charsets.UTF_8
                )
            }
            "error"
        }
    }

    private fun writeWakeDiscoverySnapshot(context: Context, runDir: File): String {
        val source = "/data/local/tmp/bydcollector_wake_discovery.json"
        return try {
            val result = AdbLocalClient(File(context.filesDir, "adb_keys")).execShell(
                "head -c 65537 $source", timeoutMs = 5_000, allowAuthorizationPrompt = false)
            check(result.ok) { "Discovery snapshot failed: ${result.error}; output=${result.output}" }
            check(result.output.toByteArray(Charsets.UTF_8).size <= 65_536) { "Discovery snapshot exceeds size limit" }
            File(runDir, "bydcollector_wake_discovery.json").writeText(result.output, Charsets.UTF_8)
            "ok"
        } catch (error: Exception) {
            val detail = error.diagnosticDetail("stage=wake_discovery_snapshot")
            File(runDir, "bydcollector_wake_discovery_status.txt").writeText(detail, Charsets.UTF_8)
            "error=$detail"
        }
    }

    private fun writeUsbStateSnapshot(context: Context, runDir: File): String {
        val statusFile = File(runDir, "bydcollector_keepalive_usb_state_status.txt")
        val status = runCatching {
            val result = AdbLocalClient(File(context.filesDir, "adb_keys")).execShell(
                command = "head -c 16385 ${KeepAliveProtocol.USB_STATE_PATH} 2>/dev/null",
                timeoutMs = 5_000,
                allowAuthorizationPrompt = false
            )
            when {
                !result.ok -> "unavailable error=${diagnosticSafeText(result.error)}"
                result.output.toByteArray(Charsets.UTF_8).size > 16_384 -> "error=state_size_limit"
                else -> {
                    // Copy evidence even if corrupt; never rewrite or clear the helper's dedupe state.
                    File(runDir, "bydcollector_keepalive_usb_state.json").writeText(result.output, Charsets.UTF_8)
                    "ok elapsed_ms=${result.elapsedMs}"
                }
            }
        }.getOrElse { "error=${it.javaClass.simpleName}: ${diagnosticSafeText(it.message)}" }
        statusFile.writeText("captured_at=${timestampIso()}\nsource=${KeepAliveProtocol.USB_STATE_PATH}\nstatus=$status\n", Charsets.UTF_8)
        return status
    }

    private fun businessQueueSnapshot(db: SQLiteDatabase): List<String> {
        // One read-only statement ties the checkpoint, totals and sample to one SQLite snapshot.
        // LEFT JOIN retains the checkpoint and zero count even when the queue is empty.
        val sql = """
            SELECT m.*, totals.pending_count, totals.oldest_pending_wall_ms,
                   j.id, j.input_kind, j.source_identity, j.acquired_wall_ms,
                   j.acquired_elapsed_ms, j.quality, j.error_category, j.error_message
            FROM business_input_meta m
            CROSS JOIN (
                SELECT COUNT(*) AS pending_count, COALESCE(MIN(acquired_wall_ms), 0) AS oldest_pending_wall_ms
                FROM business_input_journal
                WHERE id > (SELECT completed_input_id FROM business_input_meta WHERE singleton = 1)
            ) totals
            LEFT JOIN (
                SELECT id, input_kind, source_identity, acquired_wall_ms, acquired_elapsed_ms,
                       quality, error_category, error_message
                FROM business_input_journal
                WHERE id > (SELECT completed_input_id FROM business_input_meta WHERE singleton = 1)
                ORDER BY id LIMIT 64
            ) j ON 1
            WHERE m.singleton = 1
            ORDER BY j.id
        """.trimIndent()
        return db.rawQuery(sql, null).use { cursor ->
            check(cursor.moveToFirst()) { "Missing BUSINESS queue checkpoint" }
            // A CursorWindow refill would re-execute the statement against a newer queue.
            val window = (cursor as? android.database.CrossProcessCursor)?.window
            check(window == null || window.numRows == cursor.count) { "BUSINESS sample exceeds one cursor window" }
            val columns = cursor.columnNames
            val count = cursor.getColumnIndexOrThrow("pending_count")
            val oldest = cursor.getColumnIndexOrThrow("oldest_pending_wall_ms")
            val id = cursor.getColumnIndexOrThrow("id")
            fun row(indices: IntRange) = JSONObject().apply {
                for (i in indices) put(columns[i], if (cursor.isNull(i)) JSONObject.NULL else cursor.getString(i))
            }
            buildList {
                add("pending_count=${cursor.getLong(count)} oldest_pending_wall_ms=${cursor.getLong(oldest)}")
                add("business_input_meta=${row(0 until count)}")
                do {
                    if (!cursor.isNull(id)) add("pending_input=${row(id until columns.size)}")
                } while (cursor.moveToNext())
            }
        }
    }

    private fun writeBusinessRuntimeEvidence(context: Context, runDir: File): String {
        val output = File(runDir, "business_runtime.txt")
        val lines = mutableListOf("captured_at=${timestampIso()}")
        val status = try {
            val settings = com.bydcollector.collector.service.CollectorSettings(context)
            lines += com.bydcollector.collector.service.CollectorService.businessWorkerDiagnostic()
            lines += "trips_enabled=${settings.isTripHistoryEnabled()} telegram_enabled=${settings.isTelegramEnabled()} shutdown=${settings.isUserShutdownRequested()}"
            lines += "main_recording=${settings.isPollingEnabled()} secondary_recording=${settings.isDebugPollingEnabled()}"
            lines += "source_keys=${com.bydcollector.collector.data.input.BusinessSourceCatalog.keys.sorted().joinToString(",")}"
            val queue = com.bydcollector.collector.data.direct.DirectVehicleHelperClient().callbackSpoolStatus(
                com.bydcollector.collector.direct.CollectorHelperProtocol.STREAM_BUSINESS)
            lines += "helper_status=${queue.status} ready_batches=${queue.readyBatches} disk_bytes=${queue.footprintBytes} ram_bytes=${queue.liveRetainedBytes} capture_pending=${queue.capturePending} source_epoch=${queue.sourceEpoch} frontier_elapsed_ms=${queue.frontierElapsedMs}"
            queue.error?.let { lines += "helper_error=$it" }
            val file = context.getDatabasePath(com.bydcollector.collector.data.local.BusinessRuntimeStorage.DATABASE_NAME)
            if (!file.isFile) {
                lines += "database_status=missing"
                "missing"
            } else SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                fun count(sql: String) = db.rawQuery(sql, null).use { check(it.moveToFirst()); it.getLong(0) }
                val pages = count("PRAGMA page_count")
                val free = count("PRAGMA freelist_count")
                val size = count("PRAGMA page_size")
                val wal = File(file.absolutePath + "-wal").length()
                lines += "db_bytes=${file.length()} wal_bytes=$wal combined_bytes=${file.length()+wal} available_bytes=${file.usableSpace}"
                lines += "pages=$pages free_pages=$free page_size=$size used_bytes=${(pages-free)*size}"
                lines += businessQueueSnapshot(db)
                if (count("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='business_usage'") > 0L) {
                    db.rawQuery("SELECT scanned,removed FROM business_retention", null).use { c ->
                        if (c.moveToFirst()) lines += "retention_scanned=${c.getLong(0)} retired_rows=${c.getLong(1)} ttl_hours=48"
                    }
                    db.rawQuery("SELECT at_ms,mode,db_bytes,wal_bytes,used_bytes,free_pages,completed,dependency FROM business_usage ORDER BY id", null).use { c ->
                        var previous: Long? = null
                        while (c.moveToNext()) {
                            val used = c.getLong(4)
                            lines += "sample_ms=${c.getLong(0)} mode=${c.getString(1)} db=${c.getLong(2)} wal=${c.getLong(3)} " +
                                "used=$used growth=${previous?.let { used-it }} free_pages=${c.getLong(5)} checkpoint=${c.getLong(6)} pin=${c.getString(7)}"
                            previous = used
                        }
                    }
                    db.rawQuery("SELECT min(CASE WHEN activation IS NOT NULL THEN first_input END), " +
                        "COUNT(activation), COUNT(*)-COUNT(activation) FROM business_telegram_pages", null).use { c ->
                        if (c.moveToFirst()) lines += "telegram_pages=${c.getLong(1)} oldest_dependency=${c.getString(0)} " +
                            "isolated_telegram_pages=${c.getLong(2)}"
                    }
                }
                val tables = listOf(
                    "business_runtime_cutover", "business_legacy_replay",
                    "business_input_source_checkpoints", "business_input_source_continuity"
                )
                for (table in tables) db.rawQuery("SELECT * FROM $table LIMIT 128", null).use { cursor ->
                    while (cursor.moveToNext()) lines += "$table=" + JSONObject().apply {
                        cursor.columnNames.forEachIndexed { index, column ->
                            put(column, if (cursor.isNull(index)) JSONObject.NULL else cursor.getString(index))
                        }
                    }.toString()
                }
                val projectionsExist = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='business_main_projections'", null).use { it.moveToFirst() }
                if (projectionsExist) db.rawQuery("SELECT page_key,destination_generation FROM business_main_projections ORDER BY rowid LIMIT 64", null).use { cursor ->
                    val archived = CollectorSettings(context).archivedMainGenerations()
                    while (cursor.moveToNext()) lines += "pending_main_projection=${cursor.getString(0)} destination=${cursor.getString(1)} archived=${cursor.getString(1) in archived}"
                }
                "ok"
            }
        } catch (error: Exception) {
            lines += error.diagnosticDetail("business runtime evidence")
            "unavailable"
        }
        output.writeText(lines.joinToString("\n"), Charsets.UTF_8)
        return status
    }

    private fun writeTelemetryHelperSnapshot(context: Context, runDir: File): String {
        return runCatching { HelperDiagnosticTransport.snapshot(context, runDir) }.getOrElse { error ->
            // Discard incomplete helper copies only; the rest of the support bundle remains shareable.
            val component = File(runDir, "helper-diagnostics")
            check(!component.exists() || component.deleteRecursively()) { "Cannot remove partial helper snapshot" }
            check(component.mkdirs()) { "Cannot create helper status directory" }
            File(component, "status.txt").writeText(
                "status=unavailable\nreason=${error::class.java.simpleName}: ${diagnosticSafeText(error.message)}\n",
                Charsets.UTF_8
            )
            "unavailable"
        }
    }

    private fun writeCollectorEventsSnapshot(context: Context, runDir: File): String {
        val output = File(runDir, EVENTS_SNAPSHOT_NAME)
        return runCatching {
            (context.applicationContext as BydCollectorApplication).tryDatabaseRead {
                val dbFile = context.getDatabasePath(TelemetryDatabaseHelper.DATABASE_NAME)
                if (!dbFile.exists()) {
                    output.writeText("collector_events_snapshot: database missing at ${dbFile.absolutePath}\n", Charsets.UTF_8)
                    return@tryDatabaseRead "missing"
                }
                //opens sqlite read-only so diagnostics cannot mutate live telemetry while copying recent events
                SQLiteDatabase.openDatabase(
                    dbFile.absolutePath,
                    null,
                    SQLiteDatabase.OPEN_READONLY
                ).use { db ->
                    db.rawQuery(
                        """
                        SELECT id, ts, category, message, detail
                        FROM collector_events
                        ORDER BY id DESC
                        LIMIT 200
                        """.trimIndent(),
                        emptyArray()
                    ).use { cursor ->
                        val text = buildString {
                            while (cursor.moveToNext()) {
                                append(cursor.getLong(0))
                                    .append('\t')
                                    .append(cursor.getString(1))
                                    .append('\t')
                                    .append(cursor.getString(2))
                                    .append('\t')
                                    .append(cursor.getString(3))
                                    .append('\t')
                                    .append(cursor.getString(4).orEmpty())
                                    .append('\n')
                            }
                        }
                        output.writeText(text, Charsets.UTF_8)
                        "ok"
                    }
                }
            } ?: "maintenance_busy".also {
                output.writeText("collector_events_status=maintenance_busy\n", Charsets.UTF_8)
            }
        }.getOrElse { error ->
            output.writeText(
                "collector_events_snapshot_error=${error::class.java.simpleName}: ${error.message ?: "no message"}\n",
                Charsets.UTF_8
            )
            "error"
        }
    }

    private fun writeInfluxEvidence(context: Context, runDir: File): String {
        val lines = mutableListOf(
            "schema_version=1", "captured_at=${timestampIso()}",
            "limit_bytes=$INFLUX_EVIDENCE_MAX_BYTES export_event_limit=200 cursor_limit=512"
        )
        var partial = false
        runCatching {
            // Read only the named nonsecret preferences; constructing settings can run migrations.
            val prefs = context.getSharedPreferences(CollectorSettings.PREFS_NAME, Context.MODE_PRIVATE)
            listOf(
                "configured_enabled" to CollectorSettings.KEY_INFLUX_ENABLED,
                "configured_autostart" to CollectorSettings.KEY_INFLUX_AUTO_START,
                "configured_manual_stop" to CollectorSettings.KEY_INFLUX_MANUAL_STOP,
                "user_shutdown" to CollectorSettings.KEY_USER_SHUTDOWN
            ).forEach { (label, key) -> lines += "$label=${prefs.getBoolean(key, false)}" }
            val primaryHost = prefs.getString(CollectorSettings.KEY_INFLUX_HOST, "").orEmpty()
            val alternativeHost = prefs.getString(CollectorSettings.KEY_INFLUX_ALTERNATIVE_HOST, "").orEmpty()
            lines += "configured_primary_host=${safeInfluxDiagnosticHost(primaryHost)}"
            lines += "configured_primary_port=${prefs.getInt(CollectorSettings.KEY_INFLUX_PORT, InfluxConfig.DEFAULT_PORT)}"
            lines += "configured_alternative_host=${safeInfluxDiagnosticHost(alternativeHost)}"
            val alternativePort = if (prefs.contains(CollectorSettings.KEY_INFLUX_ALTERNATIVE_PORT)) {
                prefs.getInt(CollectorSettings.KEY_INFLUX_ALTERNATIVE_PORT, 0).toString()
            } else "none"
            lines += "configured_alternative_port=$alternativePort"
            val sharedCategories = prefs.getBoolean(CollectorSettings.KEY_HA_SHARED_CATEGORIES, true)
            val categoryKey = if (sharedCategories) CollectorSettings.KEY_MQTT_CATEGORIES else CollectorSettings.KEY_INFLUX_CATEGORIES
            val categories = prefs.getStringSet(categoryKey, HaIntegrationCategories.defaults) ?: HaIntegrationCategories.defaults
            lines += "configured_shared_categories=$sharedCategories"
            lines += "configured_categories=${categories.sorted().joinToString(",")}"
        }.onFailure {
            partial = true
            lines += "configured_status=unavailable error=${it::class.java.simpleName}"
        }
        runCatching { lines += InfluxRuntimeDiagnostics.snapshotLines() }
        .onFailure {
            partial = true
            lines += "runtime_status=unavailable error=${it::class.java.simpleName}"
        }
        runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
            val network = manager?.activeNetwork
            val caps = network?.let { manager?.getNetworkCapabilities(it) }
            lines += "network_active=${network != null}"
            lines += "network_capabilities_available=${caps != null}"
            if (caps != null) {
                lines += "network_validated=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}"
                lines += "network_internet=${caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)}"
                lines += "network_vpn=${caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)}"
                lines += "network_wifi=${caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)}"
                lines += "network_cellular=${caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)}"
                lines += "network_ethernet=${caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)}"
            }
        }.onFailure {
            partial = true
            lines += "network_status=unavailable error=${it::class.java.simpleName}"
        }
        val databaseStatus = runCatching {
            (context.applicationContext as BydCollectorApplication).tryDatabaseRead {
                val file = context.getDatabasePath(TelemetryDatabaseHelper.DATABASE_NAME)
                if (!file.isFile) return@tryDatabaseRead "missing"
                SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    val results = listOf(
                        appendInfluxTable(db, lines, "influx_export_state",
                            "id, status, mode, pending_rows, oldest_pending_at, next_retry_at, last_success_at, last_error_at, last_error, exported_rows_total, updated_at", "id", 1),
                        appendInfluxTable(db, lines, "influx_export_cursor",
                            "field_key, last_exported_history_id, last_success_at, last_error_at, last_error", "field_key", 512),
                        appendInfluxTable(db, lines, "influx_export_events",
                            "id, ts, event_type, message, batch_count, from_history_id, to_history_id", "id DESC", 200)
                    )
                    if (results.all { it }) "ok" else "partial"
                }
            } ?: "maintenance_busy"
        }.getOrElse {
            lines += "database_error=${it::class.java.simpleName}"
            "unavailable"
        }
        partial = partial || databaseStatus != "ok"
        // Keep availability ahead of possibly truncated rows.
        lines.add(2, "database_status=$databaseStatus")
        lines.add(3, "snapshot_status=${if (partial) "partial" else "ok"}")
        val output = File(runDir, INFLUX_EVIDENCE_NAME)
        return runCatching {
            output.writeBytes(boundedDiagnosticUtf8(lines, INFLUX_EVIDENCE_MAX_BYTES))
            "${if (partial) "partial" else "ok"} bytes=${output.length()}"
        }.getOrElse { "unavailable error=${it::class.java.simpleName}" }
    }

    private fun appendInfluxTable(
        db: SQLiteDatabase,
        lines: MutableList<String>,
        table: String,
        columns: String,
        order: String,
        limit: Int
    ): Boolean = runCatching {
        // All names/order/limits above are fixed; no telemetry rows or cursor-creation helpers are read.
        db.rawQuery("SELECT $columns FROM $table ORDER BY $order LIMIT ${limit + 1}", emptyArray()).use { cursor ->
            var count = 0
            var rowsTruncated = false
            while (cursor.moveToNext()) {
                if (count == limit) {
                    rowsTruncated = true
                    break
                }
                val row = JSONObject()
                var textTruncated = false
                cursor.columnNames.forEachIndexed { index, name ->
                    val value = if (cursor.isNull(index)) null else cursor.getString(index)
                    if (value != null && value.length > 4_096) textTruncated = true
                    row.put(name, value?.take(4_096) ?: JSONObject.NULL)
                }
                if (textTruncated) row.put("diagnostic_text_truncated", true)
                lines += "$table=$row"
                count += 1
            }
            lines += "${table}_rows=$count rows_truncated=$rowsTruncated"
        }
        true
    }.getOrElse {
        lines += "${table}_status=unavailable error=${it::class.java.simpleName}"
        false
    }

    internal fun recentClosedTripEvidence(file: File, sessionRefs: MutableSet<String>? = null): List<String> {
        if (TripCompression.needsRecoveryForRead(file)) return listOf("recent_closed_status=compression_recovery_pending")
        if (!file.exists()) return listOf("recent_closed_status=missing")
        return SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("""
                SELECT trip_id, started_at, ended_at, discharged_kwh, regenerated_kwh, net_kwh,
                       energy_covered_ms, energy_uncovered_ms, energy_partial, quality
                FROM trip_sessions WHERE state = ?
                ORDER BY julianday(COALESCE(ended_at, started_at)) DESC, trip_id DESC LIMIT 10
            """.trimIndent(), arrayOf(TripSession.STATE_CLOSED)).use { cursor ->
                buildList {
                    add("recent_closed_status=ok")
                    add("recent_closed_count=${cursor.count}")
                    val names = cursor.columnNames
                    while (cursor.moveToNext()) {
                        val row = JSONObject()
                        names.forEachIndexed { i, name ->
                            if (name == "trip_id") {
                                sessionRefs?.add(diagnosticSha256(cursor.getString(i)))
                                return@forEachIndexed
                            }
                            row.put(name, when (cursor.getType(i)) {
                                Cursor.FIELD_TYPE_NULL -> JSONObject.NULL
                                Cursor.FIELD_TYPE_INTEGER -> if (name == "energy_partial") cursor.getInt(i) != 0 else cursor.getLong(i)
                                Cursor.FIELD_TYPE_FLOAT -> cursor.getDouble(i)
                                else -> cursor.getString(i)
                            })
                        }
                        add("recent_closed_trip=$row")
                    }
                }
            }
        }
    }

    private fun writeTripsTelegramEvidence(context: Context, runDir: File): String {
        return runCatching {
            (context.applicationContext as BydCollectorApplication).tryDatabaseRead {
                writeTripsTelegramEvidenceUnderReadGate(context, runDir)
            } ?: writeTripsEvidenceUnavailable(runDir, "maintenance_busy")
        }.getOrElse { writeTripsEvidenceUnavailable(runDir, "read_unavailable") }
    }

    private fun writeTripsEvidenceUnavailable(runDir: File, reason: String): String {
        File(runDir, TRIPS_TELEGRAM_EVIDENCE_NAME).writeText(
            "schema_version=3\ntrips_status=$reason\nrecent_closed_status=$reason\ntelegram_status=$reason\ntruncated=0\n",
            Charsets.UTF_8
        )
        return "partial $reason"
    }

    private fun writeTripsTelegramEvidenceUnderReadGate(context: Context, runDir: File): String {
        val output = File(runDir, TRIPS_TELEGRAM_EVIDENCE_NAME)
        val lines = mutableListOf<String>(
            "schema_version=3",
            "captured_at=${timestampIso()}",
            "redaction=trip_telegram_metadata_only"
        )
        val app = context.applicationContext as BydCollectorApplication
        var telegram: TelegramDiagnosticSnapshot? = null
        val closedSessionRefs = mutableSetOf<String>()
        if (app.tripsFileOperationLock.tryLock()) {
            try {
                lines += recentClosedTripEvidence(context.getDatabasePath(TripDatabaseHelper.DATABASE_NAME), closedSessionRefs)
            } catch (error: Exception) {
                lines += "recent_closed_status=error"
                lines += "recent_closed_error=${error.diagnosticDetail("read closed trip energy")}"
            } finally {
                app.tripsFileOperationLock.unlock()
            }
        } else lines += "recent_closed_status=maintenance_busy"
        var telegramStatus = "not_initialized"
        var telegramError: Throwable? = null
        runCatching {
            val store = app.telegramStoreOrNull()
            if (store == null) {
                telegramStatus = if (app.telegramStorageError() == null) "not_initialized" else "error"
            } else {
                lines += runCatching { store.tripReportDiagnosticLines(closedSessionRefs) }.getOrElse {
                    listOf("trip_report_status=error", "trip_report_error=${it.diagnosticDetail("read trip report evidence")}")
                }
                lines += runCatching { store.recoveryDiagnosticLines() }.getOrElse {
                    listOf("telegram_recovery_status=error", "telegram_recovery_error=${it.diagnosticDetail("read recovery evidence")}")
                }
                lines += store.commands.diagnostics()
                telegram = store.diagnosticSnapshot(TELEGRAM_EVIDENCE_ROW_LIMIT)
                telegramStatus = telegram?.status ?: "error"
            }
        }.onFailure {
            telegramStatus = "error"
            telegramError = it
        }

        var selectedSession: TripSession? = null
        var route: TripRouteDiagnosticEvidence? = null
        var tripSelection = "none"
        var tripCorrelation = "not_requested"
        var tripError: Throwable? = null
        val pendingTripId = telegram?.pendingPowerOffLocationTripId
            ?.takeIf(String::isNotBlank)
        val pendingPowerSessionId = telegram?.pendingPowerOffLocationPowerSessionId
            ?.takeIf(String::isNotBlank)
        if (pendingTripId != null && pendingPowerSessionId == null) {
            tripSelection = "pending_unlinked"
            tripCorrelation = "unavailable"
        } else {
            val trips = app.tripsStoreOrNull()
            if (trips == null) {
                tripSelection = "not_initialized"
                if (pendingTripId != null) tripCorrelation = "unavailable"
            } else if (!trips.databaseFile.isFile || trips.databaseFile.length() == 0L) {
                tripSelection = "missing"
                if (pendingTripId != null) tripCorrelation = "unavailable"
            } else runCatching {
                if (!app.tripsFileOperationLock.tryLock()) {
                    tripSelection = "maintenance_busy"
                    if (pendingTripId != null) tripCorrelation = "unavailable"
                } else try {
                    trips.withLease {
                        lines += trips.durabilityDiagnosticLines()
                        val selection = selectDiagnosticTrip(
                            pendingTripId = pendingTripId,
                            pendingPowerSessionId = pendingPowerSessionId,
                            findByPowerSessionId = trips::session,
                            findNewestClosed = trips::diagnosticLatestClosedSession
                        )
                        tripSelection = selection.selection
                        selectedSession = selection.session
                        tripCorrelation = when (tripSelection) {
                            "pending" -> "linked"
                            "pending_missing" -> "missing"
                            else -> "not_requested"
                        }
                        selectedSession?.let { session ->
                            route = trips.diagnosticRouteEvidence(session.tripId)
                        }
                    }
                } finally { app.tripsFileOperationLock.unlock() }
            }.onFailure {
                tripSelection = "error"
                if (pendingTripId != null) tripCorrelation = "error"
                tripError = it
            }
        }

        lines += "trips_status=${when (tripSelection) {
            "not_initialized" -> "not_initialized"
            "missing" -> "missing"
            "maintenance_busy" -> "maintenance_busy"
            "pending_unlinked" -> "not_queried"
            "error" -> "error"
            else -> "ok"
        }}"
        lines += "trip_selection=$tripSelection"
        lines += "trip_correlation=$tripCorrelation"
        tripError?.let { lines += "trips_error=${it::class.java.simpleName}" }
        selectedSession?.let { session ->
            lines += "trip_ref=${diagnosticSha256(session.tripId)}"
            lines += "trip_state=${diagnosticSafeText(session.state, 32)}"
            lines += "trip_started_at=${diagnosticSafeText(session.startedAt, 64)}"
            lines += "trip_ended_at=${diagnosticSafeText(session.endedAt, 64).ifBlank { "none" }}"
            lines += "trip_termination=${diagnosticSafeText(session.termination, 64).ifBlank { "none" }}"
            lines += "trip_quality=${diagnosticSafeText(session.quality, 128)}"
        }
        route?.let { evidence ->
            lines += "route_storage=${evidence.storage}"
            lines += "route_point_count=${evidence.pointCount}"
            lines += "route_valid_count=${evidence.validCount}"
            lines += "route_gap_count=${evidence.gapCount}"
            lines += "route_untrusted_count=${evidence.untrustedCount}"
            lines += "route_final_marker_count=${evidence.finalMarkerCount}"
            lines += "route_sequence_contiguous=${evidence.sequenceContiguous}"
            lines += "route_final_is_latest_valid=${evidence.finalIsLatestValid}"
            evidence.finalPoint?.let { point ->
                lines += "route_final_sequence=${point.sequence}"
                lines += "route_final_observed_at=${diagnosticSafeText(point.observedAt, 64)}"
                lines += "route_final_quality=${diagnosticSafeText(point.quality, 128)}"
                lines += "route_final_has_coordinate=${point.hasCoordinate}"
            } ?: lines.add("route_final=none")
            evidence.latestValidPoint?.let { point ->
                lines += "route_latest_valid_sequence=${point.sequence}"
                lines += "route_latest_valid_observed_at=${diagnosticSafeText(point.observedAt, 64)}"
                lines += "route_latest_valid_quality=${diagnosticSafeText(point.quality, 128)}"
                lines += "route_latest_valid_has_coordinate=${point.hasCoordinate}"
            } ?: lines.add("route_latest_valid=none")
        }

        lines += "telegram_status=$telegramStatus"
        telegramError?.let { lines += "telegram_error=${it::class.java.simpleName}" }
        telegram?.let { snapshot ->
            lines += "telegram_runtime_state=${when {
                !snapshot.runtimeStatePresent -> "missing"
                snapshot.runtimeStateValid -> "valid"
                else -> "invalid"
            }}"
            lines += "telegram_runtime_updated_at_ms=${snapshot.runtimeStateUpdatedAtMs ?: "none"}"
            lines += "telegram_pending_trip_ref=${snapshot.pendingPowerOffLocationTripId
                ?.takeIf(String::isNotBlank)?.let(::diagnosticSha256) ?: "none"}"
            lines += "telegram_pending_power_session_ref=${snapshot.pendingPowerOffLocationPowerSessionId
                ?.takeIf { snapshot.pendingPowerOffLocationTripId?.isNotBlank() == true }
                ?.takeIf(String::isNotBlank)?.let(::diagnosticSha256) ?: "none"}"
            lines += "telegram_pending_summary_delivered=${snapshot.pendingPowerOffLocationSummaryDelivered}"
            lines += "telegram_outbox_total=${snapshot.outboxTotal}"
            lines += "telegram_relevant_rows_total=${snapshot.relevantRowsTotal}"
            lines += "telegram_rows_returned=${snapshot.rows.size}"
            lines += "telegram_rows_truncated=${snapshot.rowsTruncated}"
            lines += "telegram_location_obligation=${telegramLocationObligation(snapshot)}"
            snapshot.rows.forEach { row -> appendTelegramDiagnosticRow(lines, row) }
        }

        val encoded = boundedDiagnosticUtf8(lines, TRIPS_TELEGRAM_EVIDENCE_MAX_BYTES)
        return runCatching {
            output.writeBytes(encoded)
            "ok bytes=${output.length()}"
        }.getOrElse { error ->
            runCatching {
                output.writeText(
                    "schema_version=3\nstatus=error\nerror=${error::class.java.simpleName}\n",
                    Charsets.UTF_8
                )
            }
            "error"
        }
    }

    private fun appendTelegramDiagnosticRow(lines: MutableList<String>, row: TelegramDiagnosticRow) {
        val tripId = telegramTripIdForDiagnostic(row.dedupeKey)
        lines += "telegram_event=${diagnosticSafeText(row.eventType, 64)}"
        lines += "telegram_delivery_kind=${when {
            row.dedupeKey.endsWith(":location") -> "location_follow_up"
            row.dedupeKey.endsWith(":summary") -> "summary"
            else -> "other"
        }}"
        if (row.dedupeKey.endsWith(":location")) lines += "telegram_location=only"
        lines += "telegram_trip_ref=${tripId?.let(::diagnosticSha256) ?: "none"}"
        lines += "telegram_dedupe_ref=${diagnosticSha256(row.dedupeKey)}"
        lines += "telegram_dependency_ref=${row.waitsForSummaryKey?.let(::diagnosticSha256) ?: "none"}"
        lines += "telegram_created_at_ms=${row.createdAtMs}"
        lines += "telegram_next_attempt_at_ms=${row.nextAttemptAtMs}"
        lines += "telegram_attempt_count=${row.attemptCount}"
        lines += "telegram_blocked=${row.blocked}"
    }

    private fun telegramLocationObligation(snapshot: TelegramDiagnosticSnapshot): String {
        val pending = snapshot.pendingPowerOffLocationTripId
            ?.takeIf(String::isNotBlank)
        val locationRows = snapshot.rows.filter { it.dedupeKey.endsWith(":location") }
        val pendingLocation = pending?.let { id -> locationRows.firstOrNull { it.dedupeKey == "$id:location" } }
        return when {
            pendingLocation?.blocked == true -> "blocked"
            pendingLocation != null -> "queued"
            pending != null && !snapshot.pendingPowerOffLocationSummaryDelivered -> "waiting_summary"
            pending != null -> "pending_follow_up"
            locationRows.isNotEmpty() -> "queued"
            else -> "none_or_delivered"
        }
    }

    private fun telegramTripIdForDiagnostic(dedupeKey: String): String? = when {
        dedupeKey.endsWith(":summary") -> dedupeKey.removeSuffix(":summary")
        dedupeKey.endsWith(":location") -> dedupeKey.removeSuffix(":location")
        else -> null
    }

    private fun writeLatestZip(context: Context, runDir: File) {
        writeLatestZip(latestZip(context), runDir)
    }

    private fun writeLatestZipFromRunDir(runDir: File) {
        val root = runDir.parentFile ?: return
        writeLatestZip(File(root, LATEST_ZIP_NAME), runDir)
    }

    private fun writeLatestZip(zipFile: File, runDir: File) {
        DiagnosticZipWriter.writeLatestZip(zipFile, runDir)
    }

    private fun timestamp(): String {
        return SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    }

    private fun timestampIso(): String {
        return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())
    }
}

data class DiagnosticClearResult(
    val removed: Int,
    val warnings: List<String>
)

internal fun boundedDiagnosticUtf8(lines: List<String>, maxBytes: Int): ByteArray {
    require(maxBytes > 0) { "Diagnostic evidence limit must be positive" }
    val notTruncated = "truncated=0\n".toByteArray(StandardCharsets.UTF_8)
    val truncated = "truncated=1\n".toByteArray(StandardCharsets.UTF_8)
    require(truncated.size < maxBytes) { "Diagnostic evidence limit is too small" }
    val output = StringBuilder()
    var bytes = 0
    var wasTruncated = false
    lines.forEach { line ->
        if (wasTruncated) return@forEach
        val encoded = (line.replace('\r', ' ').replace('\n', ' ') + "\n")
            .toByteArray(StandardCharsets.UTF_8)
        val markerBytes = if (bytes + encoded.size + notTruncated.size <= maxBytes) notTruncated else truncated
        if (bytes + encoded.size + markerBytes.size > maxBytes) {
            wasTruncated = true
        } else {
            output.append(String(encoded, StandardCharsets.UTF_8))
            bytes += encoded.size
        }
    }
    val marker = if (wasTruncated) truncated else notTruncated
    if (bytes + marker.size > maxBytes) {
        return output.toString().toByteArray(StandardCharsets.UTF_8)
            .copyOf(maxBytes - marker.size) + marker
    }
    return output.toString().toByteArray(StandardCharsets.UTF_8) + marker
}

internal fun createDiagnosticRunDirectory(root: File, timestamp: String): File {
    return createUniqueDiagnosticDirectory(root, "logcat", timestamp)
}

internal fun diagnosticLogcatSourceBytes(root: File, activeRunDir: File? = null): Long {
    val source = activeRunDir?.takeIf { it.isDirectory } ?: latestCompletedDiagnosticRun(root)
    return source?.listFiles().orEmpty()
        .filter { it.isFile && it.name.startsWith("logcat_") }
        .sumOf(File::length)
}

internal fun diagnosticShareSourceBytes(
    logcatBytes: Long,
    operationalJournalBytes: Long,
    maintenanceJournalBytes: Long
): Long {
    require(logcatBytes >= 0L && operationalJournalBytes >= 0L && maintenanceJournalBytes >= 0L)
    return Math.addExact(Math.addExact(logcatBytes, operationalJournalBytes), maintenanceJournalBytes)
}

internal fun awaitOperationalEventBarrier(executor: Executor, timeoutMs: Long): String {
    require(timeoutMs >= 0L)
    val barrier = FutureTask<Unit>(Callable { Unit })
    return try {
        executor.execute(barrier)
        barrier.get(timeoutMs, TimeUnit.MILLISECONDS)
        "ok"
    } catch (_: TimeoutException) {
        barrier.cancel(false)
        "timeout"
    } catch (_: InterruptedException) {
        barrier.cancel(false)
        Thread.currentThread().interrupt()
        "interrupted"
    } catch (error: ExecutionException) {
        "failed=${error.cause?.javaClass?.simpleName ?: error.javaClass.simpleName}"
    } catch (error: RuntimeException) {
        "rejected=${error.javaClass.simpleName}"
    }
}

internal data class DiagnosticJournalClearResult(val removed: Int, val warnings: List<String>)

internal fun clearDiagnosticJournalHistory(
    clearOperational: () -> Int,
    clearMaintenance: () -> Int
): DiagnosticJournalClearResult {
    var removed = 0
    val warnings = mutableListOf<String>()
    listOf(
        "operational_journal" to clearOperational,
        "maintenance_journal" to clearMaintenance
    ).forEach { (name, clear) ->
        runCatching(clear).onSuccess { removed += it }.onFailure { error ->
            warnings += "$name=${error.javaClass.simpleName}: ${diagnosticSafeText(error.message)}"
        }
    }
    return DiagnosticJournalClearResult(removed, warnings)
}

internal data class DiagnosticJournalClearExecutionResult(
    val result: DiagnosticJournalClearResult? = null,
    val warning: String? = null
)

internal fun clearDiagnosticJournalsOnExecutor(
    executor: Executor,
    timeoutMs: Long,
    clearOperational: () -> Int,
    clearMaintenance: () -> Int
): DiagnosticJournalClearExecutionResult {
    require(timeoutMs >= 0L)
    val phase = AtomicInteger(CLEAR_QUEUED)
    val task = FutureTask(Callable {
        if (phase.compareAndSet(CLEAR_QUEUED, CLEAR_STARTED)) {
            clearDiagnosticJournalHistory(clearOperational, clearMaintenance)
        } else {
            DiagnosticJournalClearResult(0, emptyList())
        }
    })
    return try {
        executor.execute(task)
        DiagnosticJournalClearExecutionResult(result = task.get(timeoutMs, TimeUnit.MILLISECONDS))
    } catch (_: TimeoutException) {
        val cancelledBeforeStart = phase.compareAndSet(CLEAR_QUEUED, CLEAR_CANCELLED)
        task.cancel(false)
        DiagnosticJournalClearExecutionResult(
            warning = if (cancelledBeforeStart) {
                "timeout started=false outcome=cancelled_before_start"
            } else "timeout started=true outcome=unknown"
        )
    } catch (_: InterruptedException) {
        val cancelledBeforeStart = phase.compareAndSet(CLEAR_QUEUED, CLEAR_CANCELLED)
        task.cancel(false)
        Thread.currentThread().interrupt()
        DiagnosticJournalClearExecutionResult(
            warning = if (cancelledBeforeStart) {
                "interrupted started=false outcome=cancelled_before_start"
            } else "interrupted started=true outcome=unknown"
        )
    } catch (error: ExecutionException) {
        val cause = error.cause ?: error
        DiagnosticJournalClearExecutionResult(warning = "failed=${cause.javaClass.simpleName}")
    } catch (error: RuntimeException) {
        DiagnosticJournalClearExecutionResult(warning = "rejected=${error.javaClass.simpleName}")
    }
}

private const val CLEAR_QUEUED = 0
private const val CLEAR_STARTED = 1
private const val CLEAR_CANCELLED = 2

internal fun buildArchiveStorageStateJson(
    job: ArchiveStorageJobStatus,
    items: ArchiveStorageItemsRead,
    pendingAuditOperationId: String?,
    maintenance: DbMaintenanceRuntimeStatus
): JSONObject = JSONObject()
    .put("pending_audit_operation_id", pendingAuditOperationId ?: JSONObject.NULL)
    .put("archive_items_state", when (items) {
        ArchiveStorageItemsRead.Missing -> "missing"
        is ArchiveStorageItemsRead.Valid -> "valid"
        is ArchiveStorageItemsRead.Corrupt -> "corrupt"
    })
    .put("archive_items_available", items !is ArchiveStorageItemsRead.Corrupt)
    .put("archive_items_error", (items as? ArchiveStorageItemsRead.Corrupt)
        ?.error?.diagnosticDetail("stage=archive_storage_item_state_read") ?: JSONObject.NULL)
    .put("archive_job", JSONObject()
        .put("mode", job.mode?.name ?: "none")
        .put("running", job.running)
        .put("step_index", job.stepIndex)
        .put("step_count", job.stepCount)
        .put("message_uk", job.messageUk)
        .put("message_en", job.messageEn)
        .put("item_id", job.itemId ?: JSONObject.NULL)
        .put("operation_id", job.operationId ?: JSONObject.NULL)
        .put("phase", job.phase?.name ?: "none")
        .put("error", job.error ?: JSONObject.NULL)
        .put("errorDetail", job.errorDetail?.let(::diagnosticSafeText) ?: JSONObject.NULL)
        .put("updated_at_ms", job.updatedAtMs))
    .put("archive_items", when (items) {
        ArchiveStorageItemsRead.Missing -> JSONArray()
        is ArchiveStorageItemsRead.Valid -> JSONArray().apply {
            items.items.sortedBy { it.archiveId }.forEach { item ->
            put(JSONObject()
                .put("archive_id", item.archiveId)
                .put("operation_id", item.operationId)
                .put("phase", item.phase.name)
                .put("step_index", item.stepIndex)
                .put("step_count", item.stepCount)
                .put("started_at_ms", item.startedAtMs)
                .put("updated_at_ms", item.updatedAtMs)
                .put("completed_at_ms", item.completedAtMs ?: JSONObject.NULL)
                .put("error", item.error ?: JSONObject.NULL)
                .put("errorDetail", item.errorDetail?.let(::diagnosticSafeText) ?: JSONObject.NULL))
            }
        }
        is ArchiveStorageItemsRead.Corrupt -> JSONObject.NULL
    })
    .put("database_maintenance", JSONObject()
        .put("operation", maintenance.operation?.key ?: "none")
        .put("running", maintenance.running)
        .put("completed", maintenance.completed)
        .put("step_index", maintenance.stepIndex)
        .put("step_count", maintenance.stepCount)
        .put("message_uk", maintenance.messageUk)
        .put("message_en", maintenance.messageEn)
        .put("error", maintenance.error ?: JSONObject.NULL)
        .put("warning", maintenance.warning ?: JSONObject.NULL)
        .put("archive_basename", maintenance.archivePath?.let { File(it).name } ?: JSONObject.NULL)
        .put("started_at_ms", maintenance.startedAtMs)
        .put("updated_at_ms", maintenance.updatedAtMs)
        .put("cancel_available", maintenance.cancelAvailable))

internal data class DiagnosticJournalTimeBounds(
    val firstTimestamp: String?,
    val lastTimestamp: String?,
    val records: Int,
    val invalidRecords: Int,
    val failedFiles: Int
)

internal fun hasDiagnosticShareSpace(usableBytes: Long, sourceBytes: Long, headroomBytes: Long): Boolean {
    if (usableBytes < 0L || sourceBytes < 0L || headroomBytes < 0L) return false
    if (sourceBytes > (Long.MAX_VALUE - headroomBytes) / 4L) return false
    val required = sourceBytes * 4L + headroomBytes
    return usableBytes >= required
}

private fun createDiagnosticSnapshotDirectory(root: File, timestamp: String): File {
    return createUniqueDiagnosticDirectory(root, "snapshot", timestamp)
}

private fun createUniqueDiagnosticDirectory(root: File, prefix: String, timestamp: String): File {
    check(root.isDirectory || root.mkdirs()) { "Failed to create diagnostics directory: ${root.absolutePath}" }
    var suffix = 1
    while (true) {
        val name = if (suffix == 1) "${prefix}_$timestamp" else "${prefix}_${timestamp}_$suffix"
        val candidate = File(root, name)
        if (candidate.mkdir()) return candidate
        check(candidate.exists()) { "Failed to create diagnostic run directory: ${candidate.absolutePath}" }
        suffix += 1
    }
}

internal fun latestCompletedDiagnosticRun(root: File): File? {
    return root.listFiles().orEmpty()
        .asSequence()
        .filter { it.isDirectory && it.name.startsWith("logcat_") }
        .maxByOrNull(File::lastModified)
}

internal fun clearCompletedDiagnosticFiles(root: File, activeRunDir: File?): Int {
    val active = activeRunDir?.canonicalFile
    var removed = 0
    root.listFiles().orEmpty().forEach { entry ->
        if (entry.canonicalFile == active) return@forEach
        check(entry.deleteRecursively() || !entry.exists()) {
            "Failed to delete diagnostic file: ${entry.absolutePath}"
        }
        removed += 1
    }
    return removed
}

internal fun createDiagnosticShareCopy(sourceZip: File, shareRoot: File, timestamp: String): File {
    check(shareRoot.isDirectory || shareRoot.mkdirs()) {
        "Failed to create diagnostic share directory: ${shareRoot.absolutePath}"
    }
    val shareFile = File.createTempFile("bydcollector_diagnostics_${timestamp}_", ".zip", shareRoot)
    return try {
        sourceZip.copyTo(shareFile, overwrite = true)
    } catch (error: Throwable) {
        shareFile.delete()
        throw error
    }
}

internal fun pruneExpiredDiagnosticShareFiles(
    root: File,
    nowMs: Long,
    retentionMs: Long,
    protectedFile: File? = null
): Int {
    if (!root.isDirectory) return 0
    val cutoff = nowMs - retentionMs
    val protectedCanonical = protectedFile?.canonicalFile
    var removed = 0
    root.listFiles().orEmpty()
        .filter { it.isFile && it.canonicalFile != protectedCanonical && it.lastModified() <= cutoff }
        .forEach { file ->
            check(file.delete() || !file.exists()) {
                "Failed to delete diagnostic share file: ${file.absolutePath}"
            }
            removed += 1
        }
    return removed
}
