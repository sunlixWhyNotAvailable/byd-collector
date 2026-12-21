package com.bydcollector.collector

import com.bydcollector.collector.runtime.RuntimeClient

import android.app.Application
import android.content.Context
import android.os.SystemClock
import com.bydcollector.collector.data.debug.DirectDebugDatabaseHelper
import com.bydcollector.collector.data.debug.DirectDebugDatabaseResolver
import com.bydcollector.collector.data.local.TelemetryDatabaseHelper
import com.bydcollector.collector.data.local.TelemetryStore
import com.bydcollector.collector.data.local.TelegramLegacyMigrationDecision
import com.bydcollector.collector.data.local.TelegramLegacySnapshot
import com.bydcollector.collector.data.local.TelegramStore
import com.bydcollector.collector.mqtt.MqttPublicationJournal
import com.bydcollector.collector.data.trips.TripDatabaseHelper
import com.bydcollector.collector.data.trips.TripStore
import com.bydcollector.collector.data.trips.TripCompression
import com.bydcollector.collector.data.trips.HistoricalEnergyBackfillRecord
import com.bydcollector.collector.data.energy.HistoricalEnergyAccumulator
import com.bydcollector.collector.data.energy.HistoricalBusinessEnergyAccumulator
import com.bydcollector.collector.data.energy.HistoricalEnergyResult
import com.bydcollector.collector.data.energy.HistoricalBackfillFinalizationGate
import com.bydcollector.collector.data.input.BusinessInputProjection
import com.bydcollector.collector.data.input.BusinessInputKind
import com.bydcollector.collector.data.local.HistoricalBusinessInputSource
import java.util.concurrent.locks.ReentrantLock
import com.bydcollector.collector.diagnostics.OperationalEventJournal
import com.bydcollector.collector.diagnostics.ProcessExitDiagnostics
import com.bydcollector.collector.diagnostics.DiagnosticShareSanitizer
import com.bydcollector.collector.maintenance.DatabaseMaintenanceGate
import com.bydcollector.collector.maintenance.DbMaintenanceOperation
import com.bydcollector.collector.maintenance.MaintenanceDiagnostics
import com.bydcollector.collector.maintenance.StorageFormatCutoverCoordinator
import com.bydcollector.collector.maintenance.StorageFormat
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.telegram.TelegramDeliveryRuntime
import com.bydcollector.collector.ui.ArchiveStorageSnapshotCache
import com.bydcollector.collector.ui.DashboardUiStateStore
import com.bydcollector.collector.ui.UiSessionState
import com.bydcollector.collector.update.UpdateRuntime
import com.bydcollector.collector.update.UpdateHintOverlay
import com.bydcollector.collector.update.UpdateChecker
import com.bydcollector.collector.update.UpdateCheckResult
import com.bydcollector.collector.update.UpdateCheckSession
import com.bydcollector.collector.util.dispatchOperationalEvent
import com.bydcollector.collector.util.namedSingleThreadExecutor
import com.bydcollector.collector.util.sharedOperationalEventExecutor
import com.bydcollector.collector.util.diagnosticDetail
import java.io.File
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock
import com.bydcollector.collector.data.local.HistoricalMainIdentity
import com.bydcollector.collector.data.local.HistoricalPollEndpoint

//starts process-scoped app bookkeeping before either CollectorService or MainActivity is created
class BydCollectorApplication : Application() {
    @Volatile private var telemetryStore: TelemetryStore? = null
    @Volatile private var independentBusinessStore: TelemetryStore? = null
    private val businessStoreLock = Any()
    internal val businessDatabaseGate = DatabaseMaintenanceGate()

    internal fun businessStore(): TelemetryStore {
        independentBusinessStore?.let { telemetryStore?.useExternalBusinessOwner(); return it }
        return synchronized(businessStoreLock) {
            independentBusinessStore ?: com.bydcollector.collector.data.local.BusinessRuntimeStorage.open(
                this, operationalEventJournal
            ) { target ->
                // Acquire Main only for the initial copy. Never ATTACH a missing/unopened file.
                withTelemetryStoreRead { source ->
                    com.bydcollector.collector.data.local.BusinessRuntimeStorage.invalidateMainHandoff(source)
                    com.bydcollector.collector.data.local.BusinessRuntimeStorage.migrate(
                        target, source.databaseFile().absolutePath)
                }
            }.also { independentBusinessStore = it; telemetryStore?.useExternalBusinessOwner() }
        }
    }
    internal fun <T> withBusinessDatabaseRead(action: () -> T): T = businessDatabaseGate.withRead(action)

    private var telegramStore: TelegramStore? = null
    val mqttPublicationJournal by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { MqttPublicationJournal(applicationContext) }
    private var telegramStorageError: String? = null
    private var telegramLegacyMigrationUnresolved = false
    private var tripsStore: TripStore? = null
    private var cutoverCoordinator: StorageFormatCutoverCoordinator? = null
    @Volatile private var debugStorageReady: Boolean? = null
    internal val databaseMaintenanceGate = DatabaseMaintenanceGate()
    internal val secondaryDatabaseMaintenanceGate = DatabaseMaintenanceGate()
    // The cutover journal is shared by both database families.
    private val storageCutoverLock = ReentrantLock(true)
    private val tripsStoreLock = ReentrantLock(true)
    // Only file barriers and archive's runtime-stop boundary share this lock, not ongoing collection.
    internal val tripsFileOperationLock = ReentrantLock(true)
    internal val operationalEventJournal by lazy { OperationalEventJournal(applicationContext) }
    internal val maintenanceEventJournal by lazy {
        OperationalEventJournal(
            File(filesDir, OperationalEventJournal.MAINTENANCE_DIR),
            maxFileBytes = OperationalEventJournal.MAINTENANCE_MAX_FILE_BYTES
        )
    }
    private val maintenanceDiagnosticsDelegate = lazy {
        MaintenanceDiagnostics(appendEvent = { event, detail ->
            recordMaintenanceEvent(event, detail)
        })
    }
    internal val maintenanceDiagnostics by maintenanceDiagnosticsDelegate

    // Stateless evidence also covers rejected work without replacing another owner's live phase.
    internal fun recordMaintenanceEvent(event: String, detail: String) {
        val timestamp = Instant.now().toString()
        val elapsed = SystemClock.elapsedRealtime()
        val journals = if (OperationalEventJournal.isMaintenanceEvent("database_maintenance", event))
            listOf(operationalEventJournal, maintenanceEventJournal) else listOf(operationalEventJournal)
        fun logFailure(stage: String, error: Throwable) {
            val originalDetail = runCatching { DiagnosticShareSanitizer().sanitizeText(detail) }
                .getOrDefault("[original event detail withheld; sanitization failed]")
            runCatching {
                android.util.Log.e(
                    "BydCollectorApplication",
                    "Could not persist maintenance event=$event stage=$stage original_detail=$originalDetail",
                    error
                )
            }
        }
        try {
            sharedOperationalEventExecutor.execute {
                journals.forEach { journal ->
                    try {
                        journal.append(timestamp, elapsed, "database_maintenance", event, detail)
                    } catch (error: Throwable) {
                        logFailure("journal_append", error)
                    }
                }
            }
        } catch (error: RuntimeException) {
            logFailure("dispatch", error)
        }
    }
    val dashboardUiStateStore by lazy { DashboardUiStateStore().apply {
        if (!BuildConfig.RUNTIME_CLIENT) onRuntimeChanged = {
            com.bydcollector.collector.runtime.RuntimeEndpoint.changed(this@BydCollectorApplication)
        }
    } }
    val navigationSession by lazy { UiSessionState() }
    private val updateCheckExecutorDelegate = lazy { namedSingleThreadExecutor("byd-update-check") }
    private val historicalEnergyExecutorDelegate = lazy { namedSingleThreadExecutor("byd-historical-energy") }
    private val dashboardMetricsWorkerDelegate = lazy(LazyThreadSafetyMode.SYNCHRONIZED) { DashboardMetricsWorker(this) }
    private val telegramDeliveryRuntimeDelegate = lazy { TelegramDeliveryRuntime() }
    private val telegramCommandRuntimeDelegate = lazy { com.bydcollector.collector.telegram.TelegramCommandRuntime(this) }
    private val historicalEnergyScheduled = AtomicBoolean(false)
    private val historicalEnergyFinished = AtomicBoolean(false)
    private val historicalEnergyRescanRequested = AtomicBoolean(false)
    private val historicalEnergyFinalization = HistoricalBackfillFinalizationGate()
    private var historicalEndpointIndex: HistoricalEndpointIndex? = null
    private val historicalBusinessScanLock = Any()
    private var historicalBusinessScanKey: String? = null
    private var historicalBusinessScanAfterTripId: String? = null
    private var historicalBusinessScanExhausted = false
    private var historicalBusinessScanEpoch = 0L
    private val historicalBusinessNoCoverageTrips = mutableSetOf<String>()
    private var historicalLastRetry: String? = null
    private var historicalLastRetryAtElapsedMs = Long.MIN_VALUE
    internal val updateChecks by lazy {
        UpdateCheckSession(updateCheckExecutorDelegate.value) {
            val startedAt = SystemClock.elapsedRealtime()
            recordUpdateEvent("check_started", "installed=${BuildConfig.VERSION_NAME}")
            UpdateChecker().check().also { result ->
                val detail = when (result) {
                    is UpdateCheckResult.Available -> "available=${result.info.version}"
                    UpdateCheckResult.UpToDate -> "up_to_date"
                    is UpdateCheckResult.Error -> "error=${result.message.replace('\n', ' ').take(256)}"
                }
                recordUpdateEvent("check_result", "$detail duration_ms=${SystemClock.elapsedRealtime() - startedAt}")
            }
        }
    }
    internal val updateRuntime by lazy { UpdateRuntime(this) }
    internal val releaseNotesHistory by lazy {
        com.bydcollector.collector.update.ReleaseNotesHistorySession(
            dispatch = { task -> updateCheckExecutorDelegate.value.execute(Runnable { task() }) },
            loader = { info, isCurrent ->
                com.bydcollector.collector.update.loadReleaseNotesHistory(BuildConfig.VERSION_NAME, info, isCurrent).also {
                    recordUpdateEvent("release_history_result", "target=${info.version} releases=${it.entries.size} incomplete=${it.incomplete}")
                }
            }
        )
    }
    val telegramDeliveryRuntime by telegramDeliveryRuntimeDelegate
    internal val telegramCommandRuntime by telegramCommandRuntimeDelegate
    internal val updateHints by lazy { UpdateHintOverlay(this) }
    private val archiveStorageSnapshotCacheDelegate = lazy {
        ArchiveStorageSnapshotCache(
            archiveRoot = File(filesDir, "db_archive"),
            mainDatabaseFile = getDatabasePath(TelemetryDatabaseHelper.DATABASE_NAME),
            debugDatabaseFile = getDatabasePath(DirectDebugDatabaseHelper.DATABASE_NAME),
            debugDatabaseFileProvider = { DirectDebugDatabaseResolver.databaseFile(this) },
            tripsDatabaseFile = getDatabasePath(TripDatabaseHelper.DATABASE_NAME)
        )
    }
    internal val archiveStorageSnapshotCache by archiveStorageSnapshotCacheDelegate

    override fun onCreate() {
        super.onCreate()
        // The separate UI UID is never a runtime recovery or storage owner.
        if (BuildConfig.RUNTIME_CLIENT) {
            com.bydcollector.collector.runtime.RuntimeClient.initialize(this)
            return
        }
        com.bydcollector.collector.adb.AdbAuthorizationManager.initializeReminder(this)
        com.bydcollector.collector.ha.tailscale.HaTailscaleRuntime.initialize(this)
        runCatching {
            ProcessExitDiagnostics.install(this, operationalEventJournal) {
                if (maintenanceDiagnosticsDelegate.isInitialized()) maintenanceDiagnostics.cachedSnapshot().detail else "maintenance=inactive"
            }
        }.onFailure { android.util.Log.w("BYDCollectorExit", "Exit evidence initialization failed", it) }
        CollectorSettings.resetCollectionAfterProcessDeath(this)
        com.bydcollector.collector.keepalive.WakeDiscoveryStatus.start(this)
        sharedOperationalEventExecutor.execute {
            runCatching { com.bydcollector.collector.runtime.RuntimeJobsService.recover(this) }
                .onFailure { android.util.Log.e("CollectorRuntime", "Background task recovery failed", it) }
        }
        com.bydcollector.collector.system.CollectorAutoStart.scheduleArchiveRetry(this)
        // A Messenger bind can create only this Application. Normal runtime entry
        // points start update timing explicitly; IPC must not start checks or collection.
    }

    override fun onTerminate() {
        if (dashboardMetricsWorkerDelegate.isInitialized()) dashboardMetricsWorkerDelegate.value.close()
        if (updateCheckExecutorDelegate.isInitialized()) updateCheckExecutorDelegate.value.shutdownNow()
        if (historicalEnergyExecutorDelegate.isInitialized()) historicalEnergyExecutorDelegate.value.shutdownNow()
        if (telegramCommandRuntimeDelegate.isInitialized()) telegramCommandRuntime.close()
        if (telegramDeliveryRuntimeDelegate.isInitialized()) telegramDeliveryRuntime.close()
        tripsFileOperationLock.withLock {
            tripsStoreLock.withLock {
                val current = tripsStore
                tripsStore = null
                current?.close()
            }
        }
        telemetryStore?.close()
        telegramStore?.close()
        if (archiveStorageSnapshotCacheDelegate.isInitialized()) {
            archiveStorageSnapshotCache.close()
        }
        super.onTerminate()
    }

    internal fun recordUpdateEvent(message: String, detail: String? = null) {
        if (BuildConfig.RUNTIME_CLIENT) {
            dispatchOperationalEvent(sharedOperationalEventExecutor) { store().recordEvent("update", message, detail) }
            return
        }
        val timestamp = Instant.now().toString()
        val elapsedMs = SystemClock.elapsedRealtime()
        dispatchOperationalEvent(sharedOperationalEventExecutor) {
            operationalEventJournal.append(timestamp, elapsedMs, "update", message, detail)
        }
    }

    internal fun beginHistoricalEnergyBackfillOwner(): Long = historicalEnergyFinalization.enable()

    /** Called only after a LIVE cycle proves helper replay has drained. */
    internal fun scheduleHistoricalEnergyBackfill(generation: Long) {
        if (!historicalEnergyCanContinue(generation)) return
        if (historicalEnergyFinished.get()) return
        if (!historicalEnergyScheduled.compareAndSet(false, true)) {
            historicalEnergyRescanRequested.set(true)
            if (!historicalEnergyScheduled.get() && historicalEnergyRescanRequested.getAndSet(false)) {
                historicalEnergyFinished.set(false)
                scheduleHistoricalEnergyBackfill(generation)
            }
            return
        }
        historicalEnergyExecutorDelegate.value.execute {
            val progressed = runCatching { runHistoricalEnergyBackfillTrip(generation) }
                .onFailure { recordHistoricalEnergyEvent("retry", it.diagnosticDetail("stage=historical_energy_backfill")) }
                .getOrDefault(false)
            historicalEnergyScheduled.set(false)
            val requested = historicalEnergyRescanRequested.getAndSet(false)
            if ((progressed || requested) && historicalEnergyCanContinue(generation)) {
                historicalEnergyFinished.set(false)
                scheduleHistoricalEnergyBackfill(generation)
            }
        }
    }

    /** Called after a Trip closes or the Main source set is rebound. */
    internal fun historicalEnergyCandidatesChanged(generation: Long) {
        if (!historicalEnergyCanContinue(generation)) return
        historicalEnergyFinished.set(false)
        synchronized(historicalBusinessScanLock) {
            historicalBusinessScanEpoch++
            historicalBusinessScanAfterTripId = null
            historicalBusinessScanExhausted = false
        }
        if (historicalEnergyScheduled.get()) {
            historicalEnergyRescanRequested.set(true)
            if (!historicalEnergyScheduled.get() && historicalEnergyRescanRequested.getAndSet(false)) {
                scheduleHistoricalEnergyBackfill(generation)
            }
        } else {
            scheduleHistoricalEnergyBackfill(generation)
        }
    }

    internal fun cancelHistoricalEnergyBackfill() {
        historicalEnergyFinalization.cancel()
    }

    private fun runHistoricalEnergyBackfillTrip(generation: Long): Boolean {
        if (!historicalEnergyCanContinue(generation)) return false
        val trips = tripsStoreOrNull() ?: return false
        val businessResult = businessDatabaseGate.tryRead {
            val businessSource = independentBusinessStore?.historicalBusinessInputSource()
            if (businessSource == null) StoreReadResult<Boolean?>(null)
            else StoreReadResult<Boolean?>(when (val search = findHistoricalBusinessEnergyCandidate(trips, generation, businessSource)) {
                is HistoricalBusinessCandidateSearch.Found ->
                    runHistoricalBusinessEnergyTrip(trips, generation, businessSource, search)
                is HistoricalBusinessCandidateSearch.Retry -> historicalEnergyRetry(search.reason)
                HistoricalBusinessCandidateSearch.None -> null
            })
        } ?: return historicalEnergyRetry("business_maintenance_busy")
        businessResult.value?.let { return it }
        if (!tripsFileOperationLock.tryLock()) return historicalEnergyRetry("trips_maintenance_busy")
        val candidate = try {
            trips.nextHistoricalEnergyCandidate()
        } finally {
            tripsFileOperationLock.unlock()
        }
        if (candidate == null) {
            historicalEnergyFinished.set(true)
            return false
        }
        val endpointIndex = historicalEndpointIndex?.takeIf { candidate.tripId in it.candidateIds }
            ?: buildHistoricalEndpointIndex(trips, generation)?.also { historicalEndpointIndex = it }
            ?: return if (historicalEnergyCanContinue(generation)) historicalEnergyRetry("endpoint_index_unavailable") else false
        val sourceKey = endpointIndex.sourceIdentity.stableKey
        val reject: (String) -> Boolean = { reason ->
            val record = HistoricalEnergyBackfillRecord(
                candidate.tripId, candidate.startedAt, candidate.endedAt!!, sourceKey,
                "rejected", reason.take(128), Instant.now().toString()
            )
            val committed = finalizeHistoricalEnergy(generation, trips, record, null)
            if (committed) recordHistoricalEnergyEvent("rejected", "trip=${candidate.tripId.take(80)} reason=$reason")
            committed
        }
        val startInstant = runCatching { Instant.parse(candidate.startedAt) }.getOrNull()
            ?: return reject("malformed_trip_bounds")
        val endInstant = runCatching { Instant.parse(candidate.endedAt!!) }.getOrNull()
            ?: return reject("malformed_trip_bounds")
        val starts = endpointIndex.endpoints[startInstant].orEmpty()
        val ends = endpointIndex.endpoints[endInstant].orEmpty()
        if (starts.size != 1) return reject("missing_or_ambiguous_start_bookend")
        if (ends.size != 1) return reject("missing_or_ambiguous_end_bookend")
        val first = starts.single()
        val last = ends.single()
        if (first.pollId >= last.pollId || first.sessionId != last.sessionId) return reject("invalid_bookend_session_or_order")

        var afterTripId: String? = null
        while (true) {
            if (!historicalEnergyCanContinue(generation)) return false
            val page = tryTripsRead(trips) { closedTripBoundsPage(afterTripId, HISTORICAL_TRIP_PAGE_SIZE) }
                ?: return historicalEnergyRetry("trips_maintenance_busy")
            if (page.any { HistoricalEnergyAccumulator.overlaps(candidate, it) }) return reject("ambiguous_overlapping_trip")
            if (page.size < HISTORICAL_TRIP_PAGE_SIZE) break
            afterTripId = page.last().tripId
        }

        val accumulator = HistoricalEnergyAccumulator(candidate, first.pollId, last.pollId, first.sessionId)
        var afterPollId = first.pollId - 1L
        while (afterPollId < last.pollId) {
            if (!historicalEnergyCanContinue(generation)) return false
            val page = try {
                tryDatabaseRead {
                    StoreReadResult(
                        telemetryStore?.historicalEnergyPollPage(first.pollId, last.pollId, afterPollId, HISTORICAL_POLL_PAGE_SIZE)
                    )
                }?.value ?: return historicalEnergyRetry("main_maintenance_busy")
            } catch (error: IllegalArgumentException) {
                if (error.message?.startsWith("historical_energy_") == true) return reject(error.message!!)
                throw error
            }
            if (page.sourceIdentity.stableKey != sourceKey) {
                historicalEndpointIndex = null
                return historicalEnergyRetry("active_main_replaced")
            }
            if (page.polls.isEmpty()) break
            page.polls.forEach(accumulator::accept)
            val next = page.polls.last().pollId
            if (next <= afterPollId) return false
            afterPollId = next
        }
        val result = accumulator.finish()
        val record = HistoricalEnergyBackfillRecord(
            candidate.tripId,
            candidate.startedAt,
            candidate.endedAt!!,
            sourceKey,
            if (result is HistoricalEnergyResult.Complete) "complete" else "rejected",
            when (result) {
                is HistoricalEnergyResult.Complete -> "complete"
                is HistoricalEnergyResult.Rejected -> result.reason
            },
            Instant.now().toString()
        )
        val snapshot = (result as? HistoricalEnergyResult.Complete)?.snapshot
        val committed = finalizeHistoricalEnergy(generation, trips, record, snapshot)
        if (committed) recordHistoricalEnergyEvent(record.outcome, "trip=${candidate.tripId.take(80)} reason=${record.reason}")
        return committed
    }

    private fun findHistoricalBusinessEnergyCandidate(
        trips: TripStore,
        generation: Long,
        source: HistoricalBusinessInputSource
    ): HistoricalBusinessCandidateSearch {
        val scanKey = "${source.sourceIdentity.stableKey}|${source.businessGeneration}"
        val scanState = synchronized(historicalBusinessScanLock) {
            if (historicalBusinessScanKey != scanKey) {
                historicalBusinessScanKey = scanKey
                historicalBusinessScanAfterTripId = null
                historicalBusinessScanExhausted = false
                historicalBusinessNoCoverageTrips.clear()
            }
            if (historicalBusinessScanExhausted) null
            else HistoricalBusinessScanState(historicalBusinessScanEpoch, historicalBusinessScanAfterTripId)
        } ?: return HistoricalBusinessCandidateSearch.None

        var afterTripId = scanState.afterTripId
        while (historicalEnergyCanContinue(generation)) {
            val page = tryTripsRead(trips) {
                historicalBusinessEnergyCandidatePage(
                    afterTripId, HISTORICAL_TRIP_PAGE_SIZE, source.businessGeneration
                )
            } ?: return HistoricalBusinessCandidateSearch.Retry("trips_maintenance_busy")
            if (page.isEmpty()) {
                markHistoricalBusinessScanExhausted(scanKey, scanState.epoch)
                return HistoricalBusinessCandidateSearch.None
            }
            for (candidate in page) {
                val alreadyUncovered = synchronized(historicalBusinessScanLock) {
                    historicalBusinessScanKey == scanKey && scanState.epoch == historicalBusinessScanEpoch &&
                        candidate.tripId in historicalBusinessNoCoverageTrips
                }
                if (alreadyUncovered) {
                    if (!advanceHistoricalBusinessScan(scanKey, scanState.epoch, candidate.tripId, false)) {
                        return HistoricalBusinessCandidateSearch.Retry("historical_candidates_changed")
                    }
                    afterTripId = candidate.tripId
                    continue
                }
                val bootId = candidate.startBootId ?: continue
                val startElapsed = candidate.startElapsedMs ?: continue
                val endElapsed = candidate.endElapsedMs ?: continue
                val coverage = businessDatabaseGate.tryRead {
                    StoreReadResult(independentBusinessStore?.historicalBusinessInputCoverage(bootId, startElapsed, endElapsed))
                }?.value ?: return HistoricalBusinessCandidateSearch.Retry("business_maintenance_busy")
                if (coverage.source != source) {
                    return HistoricalBusinessCandidateSearch.Retry("business_generation_replaced")
                }
                if (candidate.energyPartial == false || coverage.startCovered && coverage.endCovered) {
                    return HistoricalBusinessCandidateSearch.Found(candidate, scanKey, scanState.epoch)
                }
                if (!advanceHistoricalBusinessScan(scanKey, scanState.epoch, candidate.tripId, true)) {
                    return HistoricalBusinessCandidateSearch.Retry("historical_candidates_changed")
                }
                afterTripId = candidate.tripId
            }
            if (page.size < HISTORICAL_TRIP_PAGE_SIZE) {
                markHistoricalBusinessScanExhausted(scanKey, scanState.epoch)
                return HistoricalBusinessCandidateSearch.None
            }
        }
        return HistoricalBusinessCandidateSearch.None
    }

    private fun advanceHistoricalBusinessScan(
        scanKey: String,
        epoch: Long,
        tripId: String,
        noCoverage: Boolean
    ): Boolean = synchronized(historicalBusinessScanLock) {
        if (historicalBusinessScanKey != scanKey || historicalBusinessScanEpoch != epoch) return@synchronized false
        historicalBusinessScanAfterTripId = tripId
        if (noCoverage) historicalBusinessNoCoverageTrips += tripId
        true
    }

    internal fun businessHistoryReviewed(source: HistoricalBusinessInputSource): Boolean =
        synchronized(historicalBusinessScanLock) {
            historicalBusinessScanExhausted &&
                historicalBusinessScanKey == "${source.sourceIdentity.stableKey}|${source.businessGeneration}"
        }

    private fun markHistoricalBusinessScanExhausted(scanKey: String, epoch: Long) {
        synchronized(historicalBusinessScanLock) {
            if (historicalBusinessScanKey == scanKey && historicalBusinessScanEpoch == epoch) {
                historicalBusinessScanExhausted = true
            }
        }
    }

    private fun runHistoricalBusinessEnergyTrip(
        trips: TripStore,
        generation: Long,
        source: HistoricalBusinessInputSource,
        search: HistoricalBusinessCandidateSearch.Found
    ): Boolean {
        val candidate = search.trip
        val tripBoot = candidate.startBootId ?: return historicalEnergyRetry("missing_trip_boot")
        val tripStart = candidate.startElapsedMs ?: return historicalEnergyRetry("missing_trip_start_elapsed")
        val tripEnd = candidate.endElapsedMs ?: return historicalEnergyRetry("missing_trip_end_elapsed")
        val seedRead = businessDatabaseGate.tryRead {
            val store = independentBusinessStore
            StoreReadResult(store?.let {
                val before = it.historicalBusinessInputSource()
                val seed = it.loadBusinessInputInitialCheckpoint()
                val after = it.historicalBusinessInputSource()
                HistoricalBusinessSeedRead(before, after, seed, it.initialBusinessContinuity())
            })
        }?.value ?: return historicalEnergyRetry("business_maintenance_busy")
        if (seedRead.before != source || seedRead.after != source) {
            return historicalEnergyRetry("business_generation_replaced")
        }
        val accumulator = HistoricalBusinessEnergyAccumulator(candidate, source.businessGeneration,
            seedRead.seed, initialContinuity = seedRead.continuity)
        var afterInputId = 0L
        while (true) {
            if (!historicalEnergyCanContinue(generation)) return false
            val page = businessDatabaseGate.tryRead {
                StoreReadResult(
                    independentBusinessStore?.historicalBusinessInputPage(
                        tripBoot, 0L, tripEnd, afterInputId, HISTORICAL_BUSINESS_PAGE_SIZE
                    )
                )
            }?.value ?: return historicalEnergyRetry("business_maintenance_busy")
            if (page.sourceIdentity != source.sourceIdentity || page.businessGeneration != source.businessGeneration) {
                return historicalEnergyRetry("business_generation_replaced")
            }
            if (page.inputs.isEmpty()) break
            for (ref in page.inputs) {
                if (!historicalEnergyCanContinue(generation)) return false
                // Callback/boundary keys live in the payload, not necessarily in readingKeys.
                if (checkNotNull(ref.acquiredElapsedMs) < tripStart && ref.kind == BusinessInputKind.TIMER) continue
                val delta = businessDatabaseGate.tryRead {
                    StoreReadResult(independentBusinessStore?.loadBusinessInputDelta(ref))
                }?.value ?: return historicalEnergyRetry("business_maintenance_busy")
                accumulator.accept(ref, delta)
            }
            val next = page.inputs.last().id
            if (next <= afterInputId) return historicalEnergyRetry("non_monotonic_business_input_history")
            afterInputId = next
            if (page.inputs.size < HISTORICAL_BUSINESS_PAGE_SIZE) break
        }
        val finalSource = businessDatabaseGate.tryRead {
            StoreReadResult(independentBusinessStore?.historicalBusinessInputSource())
        }?.value ?: return historicalEnergyRetry("business_maintenance_busy")
        if (finalSource != source) return historicalEnergyRetry("business_generation_replaced")

        val result = accumulator.finish()
        val review = candidate.energyPartial == false
        val snapshot = (result as? HistoricalEnergyResult.Complete)?.snapshot
            ?: if (review) accumulator.evidencedPartialRepair() else null
        val record = HistoricalEnergyBackfillRecord(
            tripId = candidate.tripId,
            startedAt = candidate.startedAt,
            endedAt = candidate.endedAt ?: return historicalEnergyRetry("missing_trip_end_time"),
            sourceIdentity = source.businessGeneration,
            outcome = if (result is HistoricalEnergyResult.Complete) "complete" else "rejected",
            reason = when (result) {
                is HistoricalEnergyResult.Complete -> "complete"
                is HistoricalEnergyResult.Rejected -> snapshot?.reason ?: result.reason
            }.take(128),
            updatedAt = Instant.now().toString(),
            algorithmVersion = HistoricalEnergyBackfillRecord.EVENT_ALGORITHM_VERSION,
            reviewStatus = if (!review) null else when {
                snapshot == null -> "unverified"
                snapshot.energyPartial -> "repaired"
                else -> "verified"
            }
        )
        val committed = finalizeHistoricalEnergy(generation, trips, record, snapshot, candidate.takeIf { review })
        if (committed) {
            advanceHistoricalBusinessScan(search.scanKey, search.scanEpoch, candidate.tripId, false)
            recordHistoricalEnergyEvent(record.outcome, "trip=${candidate.tripId.take(80)} reason=${record.reason}")
        }
        return committed
    }

    private fun buildHistoricalEndpointIndex(trips: TripStore, generation: Long): HistoricalEndpointIndex? {
        val candidates = mutableListOf<com.bydcollector.collector.data.trips.TripSession>()
        var afterTripId: String? = null
        while (true) {
            if (!historicalEnergyCanContinue(generation)) return null
            val page = tryTripsRead(trips) { historicalEnergyCandidatePage(afterTripId, HISTORICAL_TRIP_PAGE_SIZE) } ?: return null
            candidates += page
            if (page.size < HISTORICAL_TRIP_PAGE_SIZE) break
            afterTripId = page.last().tripId
        }
        if (candidates.isEmpty()) return null
        val targets = candidates.flatMap { listOfNotNull(runCatching { Instant.parse(it.startedAt) }.getOrNull(), it.endedAt?.let { end -> runCatching { Instant.parse(end) }.getOrNull() }) }.toSet()
        val endpoints = targets.associateWith { mutableListOf<HistoricalPollEndpoint>() }.toMutableMap()
        var sourceIdentity: HistoricalMainIdentity? = null
        var afterPollId = 0L
        while (true) {
            if (!historicalEnergyCanContinue(generation)) return null
            val page = tryDatabaseRead {
                StoreReadResult(telemetryStore?.historicalPollHeaderPage(afterPollId, HISTORICAL_HEADER_PAGE_SIZE))
            }?.value ?: return null
            val expected = sourceIdentity
            if (expected != null && expected.stableKey != page.sourceIdentity.stableKey) return null
            sourceIdentity = page.sourceIdentity
            page.polls.forEach { endpoint ->
                val instant = runCatching { Instant.parse(endpoint.timestamp) }.getOrNull()
                endpoints[instant]?.let { matches -> if (matches.size < 2) matches += endpoint }
            }
            if (page.polls.size < HISTORICAL_HEADER_PAGE_SIZE) break
            val next = page.polls.last().pollId
            if (next <= afterPollId) return null
            afterPollId = next
        }
        return HistoricalEndpointIndex(
            sourceIdentity = sourceIdentity ?: return null,
            candidateIds = candidates.mapTo(mutableSetOf()) { it.tripId },
            endpoints = endpoints
        )
    }

    private fun historicalEnergyCanContinue(generation: Long): Boolean =
        historicalEnergyFinalization.isCurrent(generation)

    private fun finalizeHistoricalEnergy(
        generation: Long,
        store: TripStore,
        record: HistoricalEnergyBackfillRecord,
        snapshot: com.bydcollector.collector.data.energy.EnergySnapshot?,
        reviewedTrip: com.bydcollector.collector.data.trips.TripSession? = null
    ): Boolean {
        if (!tripsFileOperationLock.tryLock()) return false
        return try {
            historicalEnergyFinalization.finalizeIfCurrent(generation) {
                if (reviewedTrip == null) store.commitHistoricalEnergyBackfill(record, snapshot)
                else store.commitHistoricalEnergyReview(record, reviewedTrip, snapshot)
            } == true
        } finally {
            tripsFileOperationLock.unlock()
        }
    }

    private fun historicalEnergyRetry(reason: String): Boolean {
        recordHistoricalEnergyEvent("retry", reason)
        return false
    }

    private fun <T : Any> tryTripsRead(store: TripStore, action: TripStore.() -> T): T? {
        if (!tripsFileOperationLock.tryLock()) return null
        return try { store.action() } finally { tripsFileOperationLock.unlock() }
    }

    private fun recordHistoricalEnergyEvent(message: String, detail: String) {
        if (message == "retry") {
            val now = SystemClock.elapsedRealtime()
            if (detail == historicalLastRetry && now - historicalLastRetryAtElapsedMs < HISTORICAL_RETRY_LOG_INTERVAL_MS) return
            historicalLastRetry = detail
            historicalLastRetryAtElapsedMs = now
        }
        dispatchOperationalEvent(sharedOperationalEventExecutor) {
            operationalEventJournal.append(
                Instant.now().toString(), SystemClock.elapsedRealtime(), "historical_energy", message, detail
            )
        }
    }

    internal fun mainGenerationForMaintenance(): String? = telemetryStore?.businessInputGeneration()

    @Synchronized
    fun closeTelemetryStoreForMaintenance() {
        val current = telemetryStore
        telemetryStore = null
        current?.close()
    }

    fun <T> withDatabaseRead(action: () -> T): T = databaseMaintenanceGate.withRead(action)

    internal fun <T : Any> tryDatabaseRead(action: () -> T): T? = databaseMaintenanceGate.tryRead(action)

    internal fun <T : Any> tryTelemetryStoreRead(action: (TelemetryStore) -> T): T? =
        databaseMaintenanceGate.tryRead { StoreReadResult(telemetryStore?.let(action)) }?.value

    internal fun startDashboardMetrics() {
        if (!BuildConfig.RUNTIME_CLIENT) dashboardMetricsWorkerDelegate.value.start()
    }

    internal fun requestDashboardMetricsRefresh() {
        if (!BuildConfig.RUNTIME_CLIENT && dashboardMetricsWorkerDelegate.isInitialized()) {
            dashboardMetricsWorkerDelegate.value.requestDashboardMetricsRefresh()
        }
    }

    internal fun requestDashboardQueueMetricsRefresh() {
        if (!BuildConfig.RUNTIME_CLIENT && dashboardMetricsWorkerDelegate.isInitialized()) {
            dashboardMetricsWorkerDelegate.value.requestDashboardMetricsRefresh(includeRowCounts = false)
        }
    }

    internal fun stopDashboardMetrics() {
        if (!BuildConfig.RUNTIME_CLIENT && dashboardMetricsWorkerDelegate.isInitialized()) {
            dashboardMetricsWorkerDelegate.value.stop()
        }
    }

    fun <T> withSecondaryDatabaseRead(action: () -> T): T = secondaryDatabaseMaintenanceGate.withRead(action)

    internal fun <T : Any> trySecondaryDatabaseRead(action: () -> T): T? = secondaryDatabaseMaintenanceGate.tryRead(action)

    fun <T> withTelemetryStoreRead(action: (TelemetryStore) -> T): T {
        while (true) {
            val result = withDatabaseRead {
                telemetryStore?.let { StoreReadResult(action(it)) }
            }
            if (result != null) return result.value
            store()
        }
    }

    fun <T> withExclusiveDatabaseMaintenance(action: () -> T): T =
        withStorageCutoverLock { databaseMaintenanceGate.withExclusive(action) }

    internal fun <T : Any> tryWithExclusiveDatabaseMaintenance(timeoutMs: Long, action: () -> T): T? =
        tryWithExclusiveDatabaseMaintenance(DbMaintenanceOperation.ARCHIVE, timeoutMs, action)

    internal fun <T : Any> tryWithExclusiveDatabaseMaintenance(
        operation: DbMaintenanceOperation,
        timeoutMs: Long,
        action: () -> T
    ): T? {
        require(timeoutMs >= 0)
        val startedAtNanos = System.nanoTime()
        val acquired = try {
            storageCutoverLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!acquired) return null
        return try {
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAtNanos)
            maintenanceGateFor(operation).tryWithExclusive((timeoutMs - elapsedMs).coerceAtLeast(0L), action)
        } finally {
            storageCutoverLock.unlock()
        }
    }

    @Synchronized
    fun telegramStoreOrNull(): TelegramStore? = telegramStore.takeIf { telegramStorageError == null }

    @Synchronized
    fun telegramStorageError(): String? = if (BuildConfig.RUNTIME_CLIENT) RuntimeClient.state.getString("telegramStorageError") else telegramStorageError

    /** Returns the already-open Trips store without opening or recovering its files. */
    internal fun tripsStoreOrNull(): TripStore? = tripsStoreLock.withLock { tripsStore }

    @Synchronized
    fun markTelegramStorageUnavailable(mainStore: TelemetryStore, error: Throwable) {
        markTelegramStorageFailure(mainStore, error)
    }

    @Synchronized
    internal fun reconcileTelegramStorage(mainStore: TelemetryStore): TelegramStore? {
        telegramStoreOrNull()?.let { return it }
        initializeTelegramStorage(mainStore)
        return telegramStoreOrNull()
    }

    @Synchronized
    fun reopenTelemetryStoreForMaintenance(): TelemetryStore {
        return TelemetryStore(
            applicationContext,
            TelemetryDatabaseHelper(applicationContext),
            operationalEventJournal = operationalEventJournal
        ).also { store ->
            store.ensureCatalogImported()
            store.ensureNormalizedCatalogImported()
            telemetryStore = store
            initializeTelegramStorage(store)
            if (StorageFormatCutoverCoordinator.detectMain(store.databaseFile()) == StorageFormat.COMPACT_V2) {
                CollectorSettings(applicationContext).clearMainStorageCutoverStatus()
            }
        }
    }

    fun ensureDebugStorageReady(): Boolean {
        if (trySecondaryDatabaseRead { debugStorageReady == true } == true) return true
        return withStorageCutoverLock {
            secondaryDatabaseMaintenanceGate.withExclusive {
                if (debugStorageReady == true) true
                else coordinator().ensureDebugReady().also { ready ->
                    debugStorageReady = ready.takeIf { it }
                }
            }
        }
    }

    fun isDebugStorageReady(): Boolean = if (BuildConfig.RUNTIME_CLIENT) RuntimeClient.state.getBoolean("debugReady") else debugStorageReady == true

    fun setDebugStorageReadyAfterMaintenance(ready: Boolean) {
        debugStorageReady = ready.takeIf { it }
        CollectorSettings(applicationContext).setDebugStorageCutoverError(if (ready) null else "Debug database verification failed")
    }

    companion object {
        const val TELEGRAM_STORAGE_ERROR = "telegram_storage_migration_failed"
        private const val HISTORICAL_TRIP_PAGE_SIZE = 64
        private const val HISTORICAL_BUSINESS_PAGE_SIZE = 128
        private const val HISTORICAL_POLL_PAGE_SIZE = 128
        private const val HISTORICAL_HEADER_PAGE_SIZE = 512
        private const val HISTORICAL_RETRY_LOG_INTERVAL_MS = 30_000L

        fun store(context: Context): TelemetryStore {
            return (context.applicationContext as BydCollectorApplication).store()
        }

        fun dashboardUiStateStore(context: Context): DashboardUiStateStore {
            return (context.applicationContext as BydCollectorApplication).dashboardUiStateStore
        }

        fun navigationSession(context: Context): UiSessionState {
            return (context.applicationContext as BydCollectorApplication).navigationSession
        }

        fun trips(context: Context): TripStore {
            return (context.applicationContext as BydCollectorApplication).trips()
        }

        fun ensureDebugStorageReady(context: Context): Boolean {
            return (context.applicationContext as BydCollectorApplication).ensureDebugStorageReady()
        }

        fun isDebugStorageReady(context: Context): Boolean {
            return (context.applicationContext as BydCollectorApplication).isDebugStorageReady()
        }
    }

    private fun store(): TelemetryStore {
        if (BuildConfig.RUNTIME_CLIENT) return synchronized(this) {
            telemetryStore ?: TelemetryStore(this, TelemetryDatabaseHelper(this),
                operationalEventJournal = operationalEventJournal).also { telemetryStore = it }
        }
        withDatabaseRead { telemetryStore }?.let { return it }
        return withExclusiveDatabaseMaintenance {
            synchronized(this) {
                telemetryStore?.let { return@synchronized it }
                check(coordinator().ensureMainReady()) { "Main telemetry database is not safe to open" }
                TelemetryStore(
                    applicationContext,
                    TelemetryDatabaseHelper(applicationContext),
                    operationalEventJournal = operationalEventJournal
                ).also {
                    telemetryStore = it
                    if (independentBusinessStore != null) it.useExternalBusinessOwner()
                    initializeTelegramStorage(it)
                }
            }
        }
    }

    private data class StoreReadResult<T>(val value: T)

    private data class HistoricalBusinessScanState(val epoch: Long, val afterTripId: String?)

    private data class HistoricalBusinessSeedRead(
        val before: HistoricalBusinessInputSource,
        val after: HistoricalBusinessInputSource,
        val seed: Map<String, com.bydcollector.collector.data.normalized.NormalizedSourceInput>,
        val continuity: Map<String, com.bydcollector.collector.data.input.BusinessInputContinuity>
    )

    private sealed class HistoricalBusinessCandidateSearch {
        data class Found(
            val trip: com.bydcollector.collector.data.trips.TripSession,
            val scanKey: String,
            val scanEpoch: Long
        ) : HistoricalBusinessCandidateSearch()
        data class Retry(val reason: String) : HistoricalBusinessCandidateSearch()
        object None : HistoricalBusinessCandidateSearch()
    }

    private data class HistoricalEndpointIndex(
        val sourceIdentity: HistoricalMainIdentity,
        val candidateIds: Set<String>,
        val endpoints: Map<Instant, List<HistoricalPollEndpoint>>
    )

    private fun trips(): TripStore = tripsStoreLock.withLock {
        tripsStore?.let { return@withLock it }
        if (BuildConfig.RUNTIME_CLIENT) {
            return@withLock TripStore(TripDatabaseHelper(this)).also { tripsStore = it }
        }

        val recovered = TripCompression.recoverBeforeOpen(applicationContext)
        val store = TripStore(TripDatabaseHelper(applicationContext))
        try {
            store.validateStartup(recovered)
            if (recovered) TripCompression.completeRecoveryAfterValidation(applicationContext)
            tripsStore = store
            store
        } catch (failure: Throwable) {
            runCatching { store.close() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }


    private fun coordinator(): StorageFormatCutoverCoordinator {
        return cutoverCoordinator ?: StorageFormatCutoverCoordinator(
            applicationContext,
            CollectorSettings(applicationContext)
        ).also { cutoverCoordinator = it }
    }

    private fun <T> withStorageCutoverLock(action: () -> T): T = storageCutoverLock.withLock(action)

    private fun maintenanceGateFor(operation: DbMaintenanceOperation): DatabaseMaintenanceGate = when (operation) {
        DbMaintenanceOperation.ARCHIVE -> databaseMaintenanceGate
        DbMaintenanceOperation.DEBUG_ARCHIVE -> secondaryDatabaseMaintenanceGate
    }

    @Synchronized
    private fun initializeTelegramStorage(mainStore: TelemetryStore) {
        val settings = CollectorSettings(applicationContext, mainStore)
        val sidecar = telegramStore ?: try {
            TelegramStore(applicationContext)
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            markTelegramStorageFailure(mainStore, error)
            return
        }.also { telegramStore = it }
        val importAlreadyComplete = try {
            sidecar.isMainImportComplete()
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            markTelegramStorageFailure(mainStore, error)
            return
        }
        // Read Main only after the durable sidecar marker. A transient unknown
        // read cannot erase a completed import or manufacture a new obligation.
        val snapshot = try {
            mainStore.readLegacyTelegramSnapshot()
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            TelegramLegacySnapshot(
                readError = "${error::class.java.simpleName}: ${error.message ?: "Legacy Telegram snapshot read failed"}"
            )
        }
        when (
            snapshot.migrationDecision(
                importAlreadyComplete = importAlreadyComplete,
                migrationPreviouslyRequired = settings.telegramLegacyMigrationRequired() ||
                    telegramLegacyMigrationUnresolved
            )
        ) {
            TelegramLegacyMigrationDecision.VERIFY_COMPLETED_IMPORT,
            TelegramLegacyMigrationDecision.IMPORT_EMPTY -> Unit
            TelegramLegacyMigrationDecision.RETRY_UNKNOWN_READ -> {
                markTelegramStorageFailure(
                    mainStore,
                    IllegalStateException(snapshot.readError ?: "Legacy Telegram snapshot read is unknown")
                )
                return
            }
            TelegramLegacyMigrationDecision.IMPORT_PROVEN_DATA -> {
                telegramLegacyMigrationUnresolved = true
                if (!settings.setTelegramLegacyMigrationRequired(true)) {
                    markTelegramStorageFailure(mainStore, IllegalStateException("Cannot persist Telegram migration requirement"))
                    return
                }
            }
            TelegramLegacyMigrationDecision.FAIL_PROVEN_MISSING -> {
                markTelegramStorageFailure(
                    mainStore,
                    IllegalStateException("Legacy Telegram data remains in an archived Main database")
                )
                return
            }
        }
        val migration = sidecar.importLegacySnapshot(snapshot)
        if (!migration.verified) {
            markTelegramStorageFailure(
                mainStore,
                IllegalStateException(migration.errorMessage ?: "Telegram sidecar migration was not verified")
            )
            return
        }
        val sidecarStateValid = try {
            // Recover detector timing only after import has committed and before strict validation.
            sidecar.loadTelegramRuntimeState { cause, evidence ->
                operationalEventJournal.tryAppend(
                    java.time.Instant.now().toString(), android.os.SystemClock.elapsedRealtime(),
                    "telegram_state_recovered", "Telegram detector state recovered",
                    cause.diagnosticDetail("stage=startup evidence=$evidence")
                )
            }
            sidecar.verifyRuntimeState()
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            markTelegramStorageFailure(mainStore, error)
            return
        }
        if (!sidecarStateValid) {
            markTelegramStorageFailure(mainStore, IllegalStateException("Telegram sidecar runtime state is malformed"))
            return
        }
        if (!settings.setTelegramLegacyMigrationRequired(false)) {
            markTelegramStorageFailure(mainStore, IllegalStateException("Cannot clear Telegram migration requirement"))
            return
        }
        if (migration.cleanupVerified) {
            val cleaned = try {
                mainStore.cleanupLegacyTelegramStorage(snapshot, migration)
            } catch (error: Exception) {
                if (error is InterruptedException) throw error
                false
            }
            if (!cleaned && snapshot.requiresPreservation) {
                try {
                    mainStore.recordEvent(
                        "telegram_legacy_cleanup_deferred",
                        "Legacy Telegram cleanup was deferred after verified sidecar import",
                        null
                    )
                } catch (error: Exception) {
                    if (error is InterruptedException) throw error
                }
            }
        } else if (snapshot.requiresPreservation) {
            try {
                mainStore.recordEvent(
                    "telegram_legacy_cleanup_deferred",
                    "Legacy Telegram cleanup was deferred because the Main snapshot was not verified",
                    migration.errorMessage
                )
            } catch (error: Exception) {
                if (error is InterruptedException) throw error
            }
        }
        telegramLegacyMigrationUnresolved = false
        telegramStorageError = null
        if (
            settings.telegramConnectionStatus() == "storage_error" &&
            settings.telegramConnectionMessage() == TELEGRAM_STORAGE_ERROR
        ) {
            settings.setTelegramConnectionStatus("not_tested", null)
        }
        if (settings.mainStorageCutoverDeferredReason() != null) {
            runCatching { StorageFormatCutoverCoordinator.readMainPreflight(mainStore.databaseFile()) }
                .getOrNull()
                ?.takeUnless { it.blocksAutomaticCutover }
                ?.let { settings.clearMainStorageCutoverStatus() }
        }
    }

    private fun markTelegramStorageFailure(mainStore: TelemetryStore, error: Throwable) {
        val detail = (error.message ?: error::class.java.simpleName).take(300)
        telegramStore?.let {
            try {
                it.close()
            } catch (closeError: Exception) {
                error.addSuppressed(closeError)
                if (closeError is InterruptedException) Thread.currentThread().interrupt()
            }
        }
        operationalEventJournal.tryAppend(
            java.time.Instant.now().toString(), android.os.SystemClock.elapsedRealtime(),
            TELEGRAM_STORAGE_ERROR, "Telegram storage unavailable", error.diagnosticDetail()
        )
        telegramStore = null
        telegramStorageError = detail
        CollectorSettings(applicationContext, mainStore)
            .setTelegramConnectionStatus("storage_error", TELEGRAM_STORAGE_ERROR)
        try {
            mainStore.recordEvent(
                TELEGRAM_STORAGE_ERROR,
                "Telegram sidecar migration failed",
                detail
            )
        } catch (eventError: Exception) {
            if (eventError is InterruptedException) throw eventError
        }
    }

}
