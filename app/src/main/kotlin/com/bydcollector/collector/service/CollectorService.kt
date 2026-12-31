package com.bydcollector.collector.service

import com.bydcollector.collector.ha.tailscale.HaTransportGate
import com.bydcollector.collector.ha.tailscale.HaTailscaleRuntime
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.database.sqlite.SQLiteException
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.util.Log
import android.view.Choreographer
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.runtime.RuntimeUiInstaller
import com.bydcollector.collector.BuildConfig
import com.bydcollector.collector.adb.AdbAuthorizationManager
import com.bydcollector.collector.adb.AccessCheckMode
import com.bydcollector.collector.adb.AdbLocalClient
import com.bydcollector.collector.data.callback.CallbackBatchDrainCoordinator
import com.bydcollector.collector.data.callback.CallbackIntakeWorker
import com.bydcollector.collector.data.callback.CallbackNormalizationWorker
import com.bydcollector.collector.data.input.BusinessInputKind
import com.bydcollector.collector.data.input.BusinessInputRef
import com.bydcollector.collector.data.input.BusinessInputDelta
import com.bydcollector.collector.data.local.BusinessTelegramQueue
import com.bydcollector.collector.data.input.BusinessPage
import com.bydcollector.collector.data.input.BusinessPageEntry
import com.bydcollector.collector.data.energy.BufferedEnergyStorage
import com.bydcollector.collector.data.input.BusinessInputOrigin
import com.bydcollector.collector.data.input.BusinessInputCheckpointKeys
import com.bydcollector.collector.data.input.BusinessInputContinuity
import com.bydcollector.collector.data.local.BusinessRetention
import com.bydcollector.collector.data.input.BusinessInputProjection
import com.bydcollector.collector.data.input.BusinessInputReducer
import com.bydcollector.collector.data.input.BusinessInputTimerSource
import com.bydcollector.collector.data.normalized.NormalizedSourceInput
import com.bydcollector.collector.data.callback.CallbackQueueStatusTracker
import com.bydcollector.collector.data.debug.DirectDebugDatabaseHelper
import com.bydcollector.collector.data.debug.DirectDebugDatabaseResolver
import com.bydcollector.collector.data.debug.DirectDebugParameterAsset
import com.bydcollector.collector.data.debug.DirectDebugRoundRobinPoller
import com.bydcollector.collector.data.debug.DirectDebugStore
import com.bydcollector.collector.data.debug.SecondaryReplayCoordinator
import com.bydcollector.collector.diagnostics.DiagnosticLogRecorder
import com.bydcollector.collector.diagnostics.DiagnosticShareSanitizer
import com.bydcollector.collector.diagnostics.BoundedProcessWindow
import com.bydcollector.collector.data.direct.DirectHelperOwnerMode
import com.bydcollector.collector.data.direct.DirectStreamController
import com.bydcollector.collector.data.direct.DirectFidRegistry
import com.bydcollector.collector.data.direct.DirectValueDecoders
import com.bydcollector.collector.data.direct.DirectAutoserviceField
import com.bydcollector.collector.data.direct.DirectAutoserviceSnapshot
import com.bydcollector.collector.data.direct.DirectVehicleHelperClient
import com.bydcollector.collector.data.direct.DirectCallbackSourceLoss
import com.bydcollector.collector.data.local.TelemetryStore
import com.bydcollector.collector.data.local.BusinessRuntimeStorage
import com.bydcollector.collector.data.local.DeferredMainWindows
import com.bydcollector.collector.data.local.EcCurrentMeanProvider
import com.bydcollector.collector.data.local.EcMeanStatus
import com.bydcollector.collector.data.local.EC_MEAN_MAX_AGE_MS
import com.bydcollector.collector.data.energy.RangeFallbackReason
import com.bydcollector.collector.data.energy.RangeSource
import com.bydcollector.collector.data.energy.EnergySessionCoordinator
import com.bydcollector.collector.data.energy.EnergySessionSeed
import com.bydcollector.collector.data.energy.EnergyTelemetryProjection
import com.bydcollector.collector.data.local.HealthSnapshotDetail
import com.bydcollector.collector.data.normalized.NormalizedWriteSummary
import com.bydcollector.collector.data.normalized.PollingErrorSummaries
import com.bydcollector.collector.data.normalized.VehicleStateNormalizer
import com.bydcollector.collector.data.polling.PollOrigin
import com.bydcollector.collector.data.polling.LivePollSource
import com.bydcollector.collector.data.polling.PollCycleResult
import com.bydcollector.collector.data.polling.PollCycleRunner
import com.bydcollector.collector.data.polling.PollPersistenceCoordinator
import com.bydcollector.collector.data.polling.SuccessfulPollObserver
import com.bydcollector.collector.data.polling.TelemetryPoller
import com.bydcollector.collector.data.polling.TelemetryWorkerReplayCoordinator
import com.bydcollector.collector.data.polling.TelemetryWorkerReplayPollCycleRunner
import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.normalized.NormalizedObservation
import com.bydcollector.collector.data.normalized.NormalizedFieldCatalog
import com.bydcollector.collector.data.normalized.NormalizedSourceKind
import com.bydcollector.collector.data.normalized.NormalizedSourceOrdering
import com.bydcollector.collector.data.normalized.NormalizedSourceOrder
import com.bydcollector.collector.data.normalized.NormalizedSourceStamp
import com.bydcollector.collector.data.remote.DirectTelemetryClient
import com.bydcollector.collector.data.remote.DirectBridgeManager
import com.bydcollector.collector.direct.CollectorHelperProtocol
import com.bydcollector.collector.diagnostics.diagnosticSafeText
import com.bydcollector.collector.keepalive.KeepAliveConfig
import com.bydcollector.collector.keepalive.KeepAliveSupervisor
import com.bydcollector.collector.influx.HttpInfluxClient
import com.bydcollector.collector.influx.InfluxActionResult
import com.bydcollector.collector.influx.InfluxExportCoordinator
import com.bydcollector.collector.influx.InfluxRuntimeDiagnosticsProcess
import com.bydcollector.collector.influx.safeInfluxDiagnosticHost
import com.bydcollector.collector.ha.HaEndpoint
import com.bydcollector.collector.ha.HaConnectionOwnership
import com.bydcollector.collector.ha.HaTransferActivity
import com.bydcollector.collector.ha.HaTransferEvent
import com.bydcollector.collector.ha.HaExportChannel
import com.bydcollector.collector.ha.SocketHaEndpointProbe
import com.bydcollector.collector.ha.TailscaleActivator
import com.bydcollector.collector.ha.TailscaleActivationGate
import com.bydcollector.collector.maintenance.ArchiveStorageJobMode
import com.bydcollector.collector.maintenance.ArchiveStorageJobStatus
import com.bydcollector.collector.maintenance.ArchiveStorageManager
import com.bydcollector.collector.maintenance.ArchiveStorageAdmissionKind
import com.bydcollector.collector.maintenance.ArchiveStorageItemState
import com.bydcollector.collector.maintenance.ArchiveStorageItemPhase
import com.bydcollector.collector.maintenance.ArchiveStorageRetryPolicy
import com.bydcollector.collector.maintenance.ArchiveStorageOperationCoordinator
import com.bydcollector.collector.maintenance.ArchiveStorageOperationOutcome
import com.bydcollector.collector.maintenance.ArchiveShareLeaseRegistry
import com.bydcollector.collector.maintenance.DbMaintenanceCoordinator
import com.bydcollector.collector.maintenance.DbMaintenanceOperation
import com.bydcollector.collector.mqtt.HaMqttConfig
import com.bydcollector.collector.mqtt.HaMqttMessageFactory
import com.bydcollector.collector.mqtt.HaMqttStatus
import com.bydcollector.collector.mqtt.MqttActionResult
import com.bydcollector.collector.mqtt.MqttClientFacade
import com.bydcollector.collector.mqtt.MqttPublishCoordinator
import com.bydcollector.collector.mqtt.PahoMqttClientFacade
import com.bydcollector.collector.system.CollectorAutoStart
import com.bydcollector.collector.telegram.TelegramCoordinator
import com.bydcollector.collector.telegram.TelegramDeliveryConflictReconciled
import com.bydcollector.collector.telegram.TelegramSendResult
import java.time.Instant
import com.bydcollector.collector.ui.DashboardDebugPollState
import com.bydcollector.collector.ui.DashboardMainPollState
import com.bydcollector.collector.ui.DashboardRuntimeFlags
import com.bydcollector.collector.ui.DashboardStateProvider
import com.bydcollector.collector.ui.DashboardUiStateStore
import com.bydcollector.collector.ui.DebugRuntimeStatus
import com.bydcollector.collector.ui.DisplayTimeFormatter
import com.bydcollector.collector.ui.RuntimeActionStatus
import com.bydcollector.collector.ui.VehicleKpiLanguage
import com.bydcollector.collector.ui.VehicleKpiMapper
import com.bydcollector.collector.ui.compose.AppTab
import com.bydcollector.collector.util.namedSingleThreadExecutor
import com.bydcollector.collector.util.diagnosticDetail
import com.bydcollector.collector.util.sqliteFootprintBytes
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.UUID

// Start/Stop persist their intent before dispatch. A service start for other channels is not a Main request.
internal fun CollectorSettings.mainStatusAfterInitFailure(): RuntimeActionStatus =
    if (!isUserShutdownRequested() && !isMainManuallyStopped() && (isPollingEnabled() || runtimeDemand().main))
        RuntimeActionStatus.ERROR else RuntimeActionStatus.STOPPED

//owns the runtime lifecycle so collection, exports, and keep-alive can continue without an open activity
class CollectorService : Service() {
    private var historicalEnergyGeneration = 0L
    private lateinit var store: TelemetryStore
    @Volatile private var mainUnavailable: Throwable? = null
    @Volatile private var businessUnavailable: Throwable? = null
    @Volatile private var tripsUnavailable: Throwable? = null
    private val openingStores = AtomicBoolean(false)
    private lateinit var settings: CollectorSettings
    private lateinit var poller: TelemetryPoller
    private lateinit var debugStore: DirectDebugStore
    private lateinit var keepAliveSupervisor: KeepAliveSupervisor
    private lateinit var tailscaleGate: TailscaleActivationGate
    private lateinit var vehicleStateNormalizer: VehicleStateNormalizer
    private lateinit var mqttCoordinator: MqttPublishCoordinator
    private lateinit var influxCoordinator: InfluxExportCoordinator
    private val telegramDeliveryRuntime get() = (applicationContext as BydCollectorApplication).telegramDeliveryRuntime
    @Volatile private var telegramCoordinator: TelegramCoordinator? = null
        set(value) {
            field = value
            if (value != null) telegramDeliveryRuntime.retryPendingResult()
        }
    private lateinit var tripRuntime: TripRuntimeCoordinator
    private lateinit var maintenanceCoordinator: DbMaintenanceCoordinator
    private lateinit var dashboardUiStateStore: DashboardUiStateStore
    private lateinit var dashboardStateProvider: DashboardStateProvider
    private lateinit var ecCurrentMeanProvider: EcCurrentMeanProvider
    private var mainPollerOwnerMode = DirectHelperOwnerMode.APP_GAP_SPOOL
    private var debugStorageReady = false
    @Volatile private var mainRuntimeStatus = RuntimeActionStatus.STOPPED
    @Volatile private var debugRuntimeStatus = DebugRuntimeStatus.STOPPED
    @Volatile private var debugRuntimeError: String? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var sessionId: Long? = null
    private var debugPoller: DirectDebugRoundRobinPoller? = null
    @Volatile private var shutdownDebugPoller: DirectDebugRoundRobinPoller? = null
    private val debugPollerLock = Any()
    private var normalizedStateChangedCallback: ((Set<String>) -> Unit)? = null
    private val debugStartExecutor = namedSingleThreadExecutor("byd-debug-start")
    private val helperReconcileQueued = AtomicBoolean(false)
    private val helperReconcileRequested = AtomicBoolean(false)
    private val startupExecutor = namedSingleThreadExecutor("byd-runtime-start")
    private val serviceDestroyed = AtomicBoolean(false)
    private var runtimeInitialized = false // main-handler owned
    private val startupCollectionGate = StartupCollectionGate()
    private val pendingStartCommands = mutableListOf<Intent?>()
    private val mainStartGeneration = AtomicLong(0L)
    private val mainStartInProgress = AtomicBoolean(false)
    private val maintenanceExecutor = namedSingleThreadExecutor("byd-db-maintenance")
    private val archiveStorageExecutor = namedSingleThreadExecutor("byd-archive-storage")
    @Volatile private var cancelQueuedArchiveWork: (() -> Unit)? = null
    private val tailscaleExecutor = namedSingleThreadExecutor("byd-tailscale")
    private val dashboardMetricsExecutor = namedSingleThreadExecutor("byd-dashboard-metrics")
    private lateinit var mainCallbackIntake: CallbackIntakeWorker
    private lateinit var secondaryCallbackIntake: CallbackIntakeWorker
    private lateinit var callbackNormalizer: CallbackNormalizationWorker
    private lateinit var deferredEnergyWorker: CallbackNormalizationWorker
    private lateinit var businessStore: TelemetryStore
    private lateinit var businessIntake: CallbackIntakeWorker
    private lateinit var businessNormalizer: CallbackNormalizationWorker
    private lateinit var mainBusinessProjectionWorker: CallbackNormalizationWorker
    private var projectionWindowKnownClosed = false
    private val businessConsumerOwner = Any()
    private val legacyTransferLock = Any()
    private val legacyStartPending = AtomicBoolean()
    @Volatile private var businessLegacyReady = false
    @Volatile private var mainHandoffConfirmed = false
    private val deferredMainWindows = DeferredMainWindows()
    private val mainOwnerReady get() = businessLegacyReady || (businessUnavailable != null && mainHandoffConfirmed)
    private lateinit var businessWorker: CallbackNormalizationWorker
    @Volatile private var lastBusinessProgressMs = 0L
    private val mainPollFailure = java.util.concurrent.atomic.AtomicReference<PollCycleResult?>(null)
    private val lastMainCallbackCommitWallMs = AtomicLong(0L)
    @Volatile private var mainNormalizationFault: String? = null
    private val businessDrainLock = Any()
    // Do not let an APP clock tick overtake the restored FIFO during initial attach or replacement.
    private class BusinessSpoolOpening(val loss: DirectCallbackSourceLoss? = null)
    private val businessSpoolOpening = AtomicReference<BusinessSpoolOpening?>(BusinessSpoolOpening())
    private val businessTimerHelper = DirectVehicleHelperClient()
    private var nextBusinessCleanupElapsedMs = 0L
    private var businessCleanupFailure: String? = null
    private val observedCallbackLoss = arrayOfNulls<String>(4)
    private var businessGeneration: String? = null
    private var businessInputs: Map<String, NormalizedSourceInput> = emptyMap()
    private var businessContinuity: Map<String, BusinessInputContinuity> = emptyMap()
    private val businessTimerSource = LivePollSource()
    private var nextBusinessTimerElapsedMs = 0L
    private val businessStatusRetry = CallbackEvaluationRetry()
    private val businessTimerScheduled = AtomicBoolean(false)
    private val businessProcessed = AtomicLong(0L)
    @Volatile private var businessOldestPageWallMs: Long? = null
    private val businessTimerTask = Runnable {
        businessTimerScheduled.set(false)
        if (running.get() && ::businessWorker.isInitialized && businessWorker.isRunning()) businessWorker.signal()
    }
    private val retentionQueued = AtomicBoolean()
    private val retentionWake = Runnable { scheduleBusinessRetention() }
    @Volatile private var kpiWorker: Thread? = null
    @Volatile private var kpiPowerOn = false
    @Volatile private var commandPowerSource: KpiPowerSourceState? = null
    private lateinit var energyCoordinator: EnergySessionCoordinator
    private var energyHydrated = false
    private val secondaryCallbackFinished = AtomicBoolean(true)
    private val callbackDiagnosticQueued = Array(4) { AtomicBoolean(false) }
    private val callbackBacklogBytes = Array(4) { AtomicLong(0L) }
    private val appProcessWindow = BoundedProcessWindow(SystemClock::elapsedRealtime, android.os.Process::getElapsedCpuTime)
    private val diagnosticOwners = mutableMapOf<Int, Any>() // guarded by appProcessWindow
    private data class NormalizationProgress(val processed: Int, val oldestWallMs: Long?, val completedWallMs: Long, val hasMore: Boolean)
    @Volatile private var normalizationProgress: NormalizationProgress? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val collectionPolicyListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == CollectorSettings.KEY_AUTO_START || key == CollectorSettings.KEY_DEBUG_AUTO_START ||
            key == CollectorSettings.KEY_TELEGRAM_ENABLED || key == CollectorSettings.KEY_TRIP_HISTORY) {
            mainHandler.post {
                if (running.get()) {
                    if (runtimeInitialized) reconcileBusinessRuntime()
                    configureDesiredStreams()
                    reconcilePersistedHelperStateAsync()
                }
            }
        }
    }
    private val mqttExecutorLock = Any()
    private var mqttExecutor: ExecutorService = namedSingleThreadExecutor("byd-mqtt")
    private var mqttRetryScheduled = false
    private var mqttRetryAtElapsedMs: Long? = null
    private val influxExecutorLock = Any()
    private val influxQueueLock = Any()
    private var influxExecutor: ExecutorService = namedSingleThreadExecutor("byd-influx")
    private val influxRequestQueued = AtomicBoolean(false)
    private val influxCycleDemand = InfluxCycleDemand()
    private var influxRequestRevision = 0L
    private val influxWorkInFlight = AtomicInteger(0)
    @Volatile private var influxRetryScheduled = false
    private var influxRetryAtElapsedMs: Long? = null
    private val influxTransportReadyListener: (String) -> Unit = { id ->
        synchronized(influxExecutorLock) {
            if (!influxExecutor.isShutdown) {
                try { influxExecutor.execute {
                    if (!serviceDestroyed.get() && settings.isInfluxEnabled() &&
                        !settings.isUserShutdownRequested() && HaTailscaleRuntime.current()?.isReady(id) == true) {
                        // Queued behind the active write so a ready event cannot outrun its persisted failure.
                        postInfluxRetrySchedule(influxWorkGeneration.get(), influxRequestRevision)
                    }
                } } catch (error: RejectedExecutionException) {
                    recordInfluxGate("transport_ready_rejected", mapOf("error" to error.diagnosticDetail()))
                }
            }
        }
    }
    @Volatile private var influxWorkQueuedAtElapsedMs: Long? = null
    private val influxRuntimeDiagnostics = InfluxRuntimeDiagnosticsProcess.instance
    private val influxDiagnosticRuntimeId = java.util.UUID.randomUUID().toString()
    private val telegramExecutorLock = Any()
    private val telegramExecutor: ExecutorService get() = telegramDeliveryRuntime.executor
    private val telegramCommandWorkInFlight = AtomicBoolean(false)
    private val telegramStorageRecoveryInFlight = AtomicBoolean(false)
    private val telegramRecoveryCoalescer = TelegramRecoveryCoalescer()
    private val telegramNetworkRecoveryEdge = TelegramNetworkRecoveryEdge()
    private val telegramNetworkRecoveryRevision = AtomicLong(0L)
    private var telegramNetworkManager: ConnectivityManager? = null
    private var telegramNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var telegramNetworkCallbackRegistered = false
    private val mqttWorkGeneration = AtomicLong(0L)
    private val influxWorkGeneration = AtomicLong(0L)
    private val mqttTransfer = HaTransferActivity(mqttWorkGeneration, mainHandler) { phase ->
        if (::dashboardUiStateStore.isInitialized) dashboardUiStateStore.publishTransfer(HaExportChannel.MQTT, phase)
    }
    private val influxTransfer = HaTransferActivity(influxWorkGeneration, mainHandler) { phase ->
        if (::dashboardUiStateStore.isInitialized) dashboardUiStateStore.publishTransfer(HaExportChannel.INFLUX, phase)
    }
    private val telegramWorkGeneration = AtomicLong(0L)
    private val debugWorkGeneration = AtomicLong(0L)
    private val debugStartInProgress = AtomicBoolean(false)
    private val debugStartQueued = AtomicBoolean(false)
    private val archiveFenceRequested = AtomicInteger(0)
    private val maintenanceResumeAllowed = AtomicBoolean(false)
    private var maintenanceDetachedRuntime: DetachedMaintenanceRuntime? = null
    private val debugStoreCloseRequested = AtomicBoolean(false)
    private val debugPollerShutdownInProgress = AtomicBoolean(false)
    @Volatile private var mqttRuntimeStatus = RuntimeActionStatus.STOPPED
    @Volatile private var influxRuntimeStatus = RuntimeActionStatus.STOPPED
    private val mqttRuntimeActive = AtomicBoolean(false)
    private val mqttOfflineQueued = AtomicBoolean(false)
    private val maintenanceActive = AtomicBoolean(false)
    private val maintenanceRuntimeRestoreAllowed = AtomicBoolean(true)
    private val keepAliveStopGeneration = AtomicLong(0L)
    @Volatile
    private var activeMaintenanceOperation: DbMaintenanceOperation? = null
    private val tailscaleSequenceActive = AtomicBoolean(false)
    private val restoringRuntime = AtomicBoolean(false)
    private var lastStatusHeartbeatAtMs: Long = -STATUS_HEARTBEAT_INTERVAL_MS
    private var lastNotificationText: String? = null
    private var accessSelfCheckScheduled = false
    private var mainStartRetryScheduled = false
    private var runtimeHealthCheckQueued = false
    private var runtimeHealthForceKeepAlive = false
    private var debugStartRetryScheduled = false
    private val debugStartRetryTask = Runnable {
        debugStartRetryScheduled = false
        if (running.get() && !settings.isUserShutdownRequested() && settings.isDebugPollingEnabled() &&
            !settings.isDebugManuallyStopped() && !maintenanceBlocksRuntimeStart(debugRuntime = true)
        ) startDebugIfNeeded(DEBUG_REASON_MANUAL)
    }
    private val mainStartRetryTask = Runnable {
        mainStartRetryScheduled = false
        if (running.get() && !settings.isUserShutdownRequested() && settings.isPollingEnabled() &&
            !settings.isMainManuallyStopped() && !maintenanceBlocksRuntimeStart()
        ) {
            try { startMainIfNeeded() } catch (error: RuntimeException) { handleMainStartFailure(error) }
        }
    }
    private val telegramTelemetryHealth = TelegramTelemetryHealth()
    private var telegramTickScheduled = false
    private var telegramTickAtMs: Long? = null
    private val dashboardMetricsGeneration = AtomicLong(0L)
    private val databaseFootprintQueued = AtomicBoolean(false)
    private val integrationDashboardRefreshQueued = AtomicBoolean(false)
    private val integrationDashboardRefreshPending = AtomicBoolean(false)
    private val integrationDashboardReadRevision = AtomicLong(0L)
    @Volatile private var lastDatabaseFootprintAtMs = Long.MIN_VALUE
    private var lastKpiPublishAtMs = Long.MIN_VALUE
    private val kpiFreshness = KpiFreshness(
        com.bydcollector.collector.data.polling.LivePollSource.liveBootId)
    private var kpiPublishScheduled = false
    private var kpiFrameScheduled = false
    private val kpiChoreographer by lazy { Choreographer.getInstance() }
    @Volatile private var kpiDrainWorker: KpiCallbackDrainWorker? = null
    private val kpiRuntimeGeneration = AtomicLong(0L)
    private val kpiUiGeneration = AtomicLong(0L)
    private val kpiWakeLock = java.lang.Object()
    private var kpiWakeRevision = 0L
    private val kpiPendingLock = Any()
    private val pendingKpiObservations = linkedMapOf<String, NormalizedObservation?>()
    private var pendingKpiUiGeneration = 0L
    private var kpiIngestScheduled = false
    private var kpiVisibilityListenerAttached = false
    @Volatile private var kpiInteractive = false
    @Volatile private var kpiLiveMode = false
    private val kpiDiagnosticQueued = AtomicBoolean(false)
    private val kpiMailboxSnapshots = AtomicLong(0L)
    private val kpiUiPublications = AtomicLong(0L)
    @Volatile private var kpiFallbackReason = "not_subscribed"
    private var lastKpiDiagnosticMs = Long.MIN_VALUE
    @Volatile private var ecMeanRefreshRequestedAtElapsedMs = Long.MIN_VALUE
    private var lastKpiRangeDecision: Pair<RangeSource, RangeFallbackReason?>? = null
    private val kpiVisibilityListener: () -> Unit = {
        signalKpiWorker()
        mainHandler.removeCallbacks(kpiModeTask)
        mainHandler.post(kpiModeTask)
    }
    private val kpiScreenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            kpiInteractive = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
            kpiVisibilityListener()
            if (intent?.action == Intent.ACTION_SCREEN_ON) com.bydcollector.collector.apn3.Apn3Client.wake()
        }
    }
    private val mqttRetryTask = object : Runnable {
        override fun run() {
            mqttRetryScheduled = false
            mqttRetryAtElapsedMs = null
            if (!running.get() || settings.isUserShutdownRequested() || !settings.isMqttEnabled() || maintenanceBlocksRuntimeStart()) return
            flushPendingMqttAsync(force = false)
        }
    }
    private val influxRetryTask = object : Runnable {
        override fun run() {
            val scheduledAt = influxRetryAtElapsedMs
            recordInfluxDiagnostic(
                com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                    "influx_retry_fired",
                    mapOf(
                        "retry_deadline_elapsed_ms" to (scheduledAt ?: -1L).toString(),
                        "generation" to influxWorkGeneration.get().toString(),
                        "reason" to "scheduled"
                    )
                )
            )
            influxRetryScheduled = false
            influxRetryAtElapsedMs = null
            recordInfluxDiagnostic(
                com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                    "influx_runtime_state",
                    influxDiagnosticStateDetails(influxWorkGeneration.get(), queued = influxRequestQueued.get()) +
                        mapOf("retry_deadline_elapsed_ms" to "none", "retry_deadline" to "none")
                )
            )
            if (!running.get()) {
                recordInfluxGate("stopped")
                return
            }
            if (settings.isUserShutdownRequested()) {
                recordInfluxGate("user_shutdown")
                return
            }
            if (!settings.isInfluxEnabled()) {
                recordInfluxGate("disabled")
                return
            }
            if (maintenanceBlocksRuntimeStart()) {
                recordInfluxGate("maintenance")
                return
            }
            requestInfluxCycle()
        }
    }
    private val telegramTickTask = object : Runnable {
        override fun run() {
            telegramTickScheduled = false
            telegramTickAtMs = null
            if (!running.get() || settings.isUserShutdownRequested() || maintenanceBlocksRuntimeStart()) return
            if (!settings.isTelegramEnabled() && !telegramDeliveryRuntime.hasInFlightDelivery) {
                stopIfNoActiveRuntime()
                return
            }
            scheduleTelegramTick()
            val coordinator = telegramCoordinator ?: run {
                reconcileTelegramRuntime()
                return
            }
            telegramDeliveryRuntime.retryPendingResult()
            if (!settings.isTelegramEnabled()) return
            // Only the ordered business worker may evaluate telemetry-dependent deadlines.
            businessWorker.signal()
            requestTelegramPage()
            executeOrderedTelegram(
                "telegram_tick_error",
                coordinator = coordinator,
                onSuccess = ::postTelegramTickSchedule
            ) {
                if (businessUnavailable != null || !::businessStore.isInitialized ||
                    businessStore.businessTelegram.hasPending()) coordinator.flushPending()
                else coordinator.tick(
                    businessExpected = settings.runtimeDemand().business,
                    health = telegramTelemetryHealth.snapshot()
                )
            }
        }
    }
    private val accessSelfCheckTask = object : Runnable {
        override fun run() {
            accessSelfCheckScheduled = false
            if (!settings.hasActiveAccessWork()) return
            requestAccessSelfCheck("runtime_watchdog")
            scheduleAccessSelfCheck()
        }
    }
    private val dashboardHeartbeatTask = object : Runnable {
        override fun run() {
            if (!running.get()) return
            publishDashboardRuntimeFlags()
            reportKpiDiagnosticsIfDue()
            scheduleDatabaseFootprintRefresh(force = false)
            mainHandler.postDelayed(this, DASHBOARD_RUNTIME_HEARTBEAT_MS)
        }
    }
    private val kpiPublishTask = Runnable {
        kpiPublishScheduled = false
        scheduleKpiPublication()
    }
    private val kpiFrameCallback = Choreographer.FrameCallback {
        kpiFrameScheduled = false
        if (KpiUiVisibility.visible) publishVehicleKpisNow() else scheduleKpiPublication()
    }
    private val kpiModeTask = Runnable {
        if (!KpiUiVisibility.visible || !kpiInteractive || !kpiPowerOn) cancelKpiFrame()
        if (!kpiInteractive || !kpiPowerOn) {
            mainHandler.removeCallbacks(kpiPublishTask)
            kpiPublishScheduled = false
        } else scheduleKpiPublication()
    }
    private val kpiIngestTask = Runnable {
        val (generation, observations) = synchronized(kpiPendingLock) {
            val pending = pendingKpiObservations.toMap()
            pendingKpiObservations.clear()
            kpiIngestScheduled = false
            pendingKpiUiGeneration to pending
        }
        if (observations.isEmpty() || generation != kpiUiGeneration.get() || !running.get() ||
            settings.isUserShutdownRequested()
        ) return@Runnable
        val nowMs = SystemClock.elapsedRealtime()
        if (!kpiFreshness.apply(observations, nowMs)) return@Runnable
        scheduleKpiPublication()
    }

    override fun onCreate() {
        super.onCreate()
        // Satisfy Android's foreground deadline before touching storage or its locks.
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(BuildConfig.COLLECTOR_DISPLAY_NAME))
        RuntimeUiInstaller.recover(applicationContext as BydCollectorApplication)
        startupExecutor.execute {
            val app = applicationContext as BydCollectorApplication
            val main = openRuntimeStore("main_store_open") { BydCollectorApplication.store(app) }
            mainUnavailable = main.exceptionOrNull()
            store = main.getOrElse { failure ->
                // Keep the independent journal usable. All SQLite access fails with the original cause.
                TelemetryStore(app, com.bydcollector.collector.data.local.TelemetryDatabaseHelper(
                    app, unavailable = failure), operationalEventJournal = app.operationalEventJournal)
            }
            if (serviceDestroyed.get()) return@execute
            if (mainUnavailable != null) openRuntimeStore("telegram_sidecar") { app.reconcileTelegramStorage(store) }
            val business = openRuntimeStore("business_store_open") { CollectorSettings(app).bindBusinessBoot(); openBusiness(app) }
            businessUnavailable = business.exceptionOrNull()
            business.getOrNull()?.let { (db, ready) -> businessStore = db; businessLegacyReady = ready }
            if (mainUnavailable == null) refreshMainHandoff(business.getOrNull()?.first)
            tripsUnavailable = openRuntimeStore("trips_store_open") { BydCollectorApplication.trips(app) }.exceptionOrNull()
            mainHandler.post {
                if (serviceDestroyed.get()) return@post
                try {
                    initializeRuntime()
                    runtimeInitialized = true
                    val commands = pendingStartCommands.toList()
                    pendingStartCommands.clear()
                    commands.forEach { executeStartCommand(it) }
                    if (commands.isNotEmpty()) startupCollectionGate.commandsHandled()
                    openRuntimeStore("optional_startup") { startOptionalStartupWork() }
                } catch (error: Exception) {
                    running.set(false)
                    try {
                        setMainRuntime(CollectorSettings(applicationContext).mainStatusAfterInitFailure())
                    } catch (reportingFailure: Exception) {
                        if (reportingFailure !== error) error.addSuppressed(reportingFailure)
                    }
                    recordStartupEvent("runtime_start_error", error.diagnosticDetail("stage=initializeRuntime"))
                    getSharedPreferences(CollectorSettings.PREFS_NAME, Context.MODE_PRIVATE)
                        .unregisterOnSharedPreferenceChangeListener(collectionPolicyListener)
                    if (::tripRuntime.isInitialized) tripRuntime.close()
                    if (::keepAliveSupervisor.isInitialized) keepAliveSupervisor.shutdown()
                    if (::debugStore.isInitialized) debugStore.close()
                    mqttConnection.release()
                    influxConnection.release()
                    stopSelf()
                }
            }
        }
    }

    private fun <T> openRuntimeStore(stage: String, action: () -> T): Result<T> = try {
        Result.success(startupPhase(stage, action))
    } catch (failure: Exception) {
        recordStartupEvent("storage_start_error", failure.diagnosticDetail("stage=$stage"))
        Result.failure(failure)
    }

    private fun openBusiness(app: BydCollectorApplication) = app.businessStore().let {
        it to BusinessRuntimeStorage.legacyReplayComplete(it)
    }

    private fun refreshMainHandoff(owner: TelemetryStore?) {
        mainHandoffConfirmed = openRuntimeStore("main_business_handoff") {
            BusinessRuntimeStorage.confirmMainHandoff(store, owner)
        }.getOrDefault(false)
    }

    private fun executeStartCommand(intent: Intent?): Int = try {
        handleStartCommand(intent)
    } catch (failure: Exception) {
        recordStartupEvent("start_command_error", failure.diagnosticDetail("action=${intent?.action}"))
        if (!serviceDestroyed.get() && !settings.isUserShutdownRequested()) queueRuntimeHealthCheck(false)
        START_STICKY
    }

    private fun bindTrips() {
        val trips = BydCollectorApplication.trips(applicationContext)
        energyCoordinator = EnergySessionCoordinator(trips) {
            trips.loadOpenSession()?.let { EnergySessionSeed(it.tripId, it.startedAt) }
        }
        tripRuntime = createTripRuntimeCoordinator()
    }

    /** Retry failed owners only on existing supervisor signals. No second collectors. */
    private fun reopenFailedStores() {
        if (mainUnavailable == null && businessUnavailable == null && tripsUnavailable == null) return
        if (!openingStores.compareAndSet(false, true)) return
        startupExecutor.execute {
            val app = applicationContext as BydCollectorApplication
            val main = if (mainUnavailable != null) openRuntimeStore("main_reopen") {
                BydCollectorApplication.store(app)
            }.getOrNull() else null
            val business = if (businessUnavailable != null) openRuntimeStore("business_reopen") {
                CollectorSettings(app).bindBusinessBoot()
                openBusiness(app)
            }.getOrNull() else null
            val trips = tripsUnavailable != null && openRuntimeStore("trips_reopen") {
                BydCollectorApplication.trips(app)
            }.isSuccess
            mainHandler.post {
                openingStores.set(false)
                if (!running.get() || serviceDestroyed.get() || settings.isUserShutdownRequested() ||
                    maintenanceBlocksRuntimeStart()) return@post
                if (main != null && mainUnavailable != null) {
                    val detached = store
                    mainUnavailable = openRuntimeStore("main_bind") { rebuildStoreBackedRuntime(main) }.exceptionOrNull()
                    if (mainUnavailable == null && detached !== main) openRuntimeStore("main_detach") { detached.close() }
                }
                if (business != null) {
                    if (mainUnavailable == null) refreshMainHandoff(business.first)
                    val attached = openRuntimeStore("business_attach_main") {
                        deferredMainWindows.attach(business.first.mainBusinessProjections)
                    }
                    if (attached.isSuccess) {
                        businessStore = business.first
                        businessLegacyReady = business.second
                        businessUnavailable = null
                    }
                }
                if ((trips || business != null) && businessUnavailable == null && !::tripRuntime.isInitialized) {
                    tripsUnavailable = openRuntimeStore("trips_bind") { bindTrips() }.exceptionOrNull()
                    if (tripsUnavailable == null && telegramCoordinator == null) {
                        telegramCoordinator = openRuntimeStore("telegram_rebind") { createTelegramCoordinator() }.getOrNull()
                    }
                    if (tripsUnavailable == null && !deferredEnergyWorker.isRunning()) {
                        openRuntimeStore("energy_restart") { deferredEnergyWorker.start() }
                    }
                }
                if (main != null && mainUnavailable == null || business != null || trips && tripsUnavailable == null) {
                    openRuntimeStore("reopen_health_check") { queueRuntimeHealthCheck(false) }
                }
            }
        }
    }


    private fun <T> startupPhase(phase: String, action: () -> T): T {
        val started = SystemClock.elapsedRealtime()
        recordStartupEvent("startup_phase_begin", "phase=$phase thread=${Thread.currentThread().name}")
        return try { action() } finally {
            recordStartupEvent("startup_phase_end", "phase=$phase duration_ms=${SystemClock.elapsedRealtime() - started}")
        }
    }

    private fun recordStartupEvent(event: String, detail: String) {
        // Independent of SQLite, including when opening that SQLite is the failing operation.
        try {
            if (!(applicationContext as BydCollectorApplication).operationalEventJournal.tryAppend(
                    java.time.Instant.now().toString(), SystemClock.elapsedRealtime(), "runtime_start", event, detail)) {
                android.util.Log.w("CollectorStartup", "$event journal busy $detail")
            }
        } catch (journalError: Exception) {
            android.util.Log.e("CollectorStartup", "$event journal failure $detail", journalError)
        }
    }

    private fun initializeRuntime() {
        val application = applicationContext as BydCollectorApplication
        val startupShutdownSuppressed = CollectorSettings(applicationContext).isUserShutdownRequested()
        if (!startupShutdownSuppressed) application.updateRuntime.start("collector_service")
        influxRuntimeDiagnostics.attachJournal(applicationContext)
        running.set(true)
        mainRuntimeStatus = RuntimeActionStatus.STOPPED
        debugRuntimeStatus = DebugRuntimeStatus.STOPPED
        debugRuntimeError = null
        mqttRuntimeStatus = RuntimeActionStatus.STOPPED
        influxRuntimeStatus = RuntimeActionStatus.STOPPED
        mainRuntimeStatusRef.set(mainRuntimeStatus)
        debugRuntimeStatusRef.set(debugRuntimeStatus)
        mqttRuntimeStatusRef.set(mqttRuntimeStatus)
        influxRuntimeStatusRef.set(influxRuntimeStatus)
        recordInfluxDiagnostic(
            com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                "influx_runtime_state",
                mapOf(
                    "running" to "true",
                    "generation" to influxWorkGeneration.get().toString(),
                    "queued" to "false",
                    "inflight" to "0",
                    "frozen" to "false",
                    "actual_route" to "none",
                    "endpoints" to "none",
                    "reason" to "service_started"
                )
            )
        )
        settings = CollectorSettings(applicationContext, store)
        if (!settings.isUserShutdownRequested()) {
            historicalEnergyGeneration = application.beginHistoricalEnergyBackfillOwner()
        }
        getSharedPreferences(CollectorSettings.PREFS_NAME, Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(collectionPolicyListener)
        configureDesiredStreams()
        reconcilePersistedHelperStateAsync()
        debugStorageReady = BydCollectorApplication.isDebugStorageReady(applicationContext)
        // Keep Main available when the secondary filename is ambiguous; readiness fails closed on start.
        debugStore = application.withSecondaryDatabaseRead { DirectDebugStore(applicationContext) }
        dashboardUiStateStore = BydCollectorApplication.dashboardUiStateStore(applicationContext)
        dashboardStateProvider = DashboardStateProvider(applicationContext, { store }, settings)
        if (dashboardUiStateStore.currentChrome() == null) {
            openRuntimeStore("dashboard_seed") { dashboardUiStateStore.seed(dashboardStateProvider.loadInitial()) }
        }
        keepAliveSupervisor = KeepAliveSupervisor(applicationContext, store)
        val endpointProbe = SocketHaEndpointProbe()
        tailscaleGate = TailscaleActivationGate(
            isEnabled = { settings.isTailscaleActivationEnabled() },
            lastAttemptAtMs = { settings.tailscaleActivationLastAttemptAtMs() },
            setLastAttemptAtMs = { settings.setTailscaleActivationLastAttemptAtMs(it) },
            isReachable = endpointProbe::isReachable,
            processCheck = { TailscaleActivator.checkProcess(applicationContext) },
            activate = { scheduleTailscaleActivation() }
        )
        vehicleStateNormalizer = VehicleStateNormalizer()
        ecCurrentMeanProvider = EcCurrentMeanProvider()
        callbackNormalizer = CallbackNormalizationWorker(
            threadName = "byd-callback-normalizer",
            drainPage = ::normalizeCallbackPage,
            onFault = { error ->
                mainNormalizationFault = error.diagnosticDetail("Main callback normalization")
                store.recordEvent("callback_normalization_error", "Main callback normalization failed", error.diagnosticDetail())
            }
        )
        businessNormalizer = CallbackNormalizationWorker(
            threadName = "byd-business-normalizer",
            drainPage = {
                val result = businessStore.normalizePendingCallbackPage(vehicleStateNormalizer, 64)
                result.hasMore
            },
            onFault = { error -> businessStore.recordEvent("business_normalization_error", "Business normalization failed", error.diagnosticDetail()) }
        )
        mainBusinessProjectionWorker = CallbackNormalizationWorker(
            threadName = "byd-main-business-projection",
            drainPage = { drainMainBusinessProjection() },
            onFault = { error -> businessStore.recordEvent("business_main_projection_pending", "Main projection retained for retry", error.diagnosticDetail()) }
        )
        businessIntake = createCallbackIntake(CollectorHelperProtocol.STREAM_BUSINESS)
        mainCallbackIntake = createCallbackIntake(CollectorHelperProtocol.STREAM_MAIN)
        secondaryCallbackIntake = createCallbackIntake(CollectorHelperProtocol.STREAM_SECONDARY)
        mqttCoordinator = createMqttCoordinator(processMqttClientFacade)
        influxCoordinator = createInfluxCoordinator()
        HaTailscaleRuntime.current()?.addReadyListener(influxTransportReadyListener)
        normalizedStateChangedCallback = { changedCategories -> publishChangedCategoriesAsync(changedCategories) }
        if (tripsUnavailable == null && businessUnavailable == null) {
            tripsUnavailable = openRuntimeStore("trips_bind") { bindTrips() }.exceptionOrNull()
        }
        telegramCoordinator = openRuntimeStore("telegram_runtime") { createTelegramCoordinator() }.getOrNull()
        deferredEnergyWorker = CallbackNormalizationWorker(
            threadName = "byd-deferred-energy",
            drainPage = ::drainDeferredEnergy,
            onFault = { error ->
                store.recordEvent("energy_deferred_worker_error", "Deferred energy worker failed", error.diagnosticDetail())
            }
        )
        businessWorker = CallbackNormalizationWorker(
            threadName = "byd-business-inputs",
            drainPage = {
                val before = businessProcessed.get()
                drainBusinessPage().also {
                    if (businessProcessed.get() > before) lastBusinessProgressMs = System.currentTimeMillis()
                    businessWorkerFailure = null
                }
            },
            requiresRepair = CallbackNormalizationWorker::isPersistentSqliteFault,
            onFault = ::recordBusinessInputFault
        )
        monitoredBusinessWorker = businessWorker
        poller = createTelemetryPoller()
        maintenanceCoordinator = DbMaintenanceCoordinator(
            context = applicationContext,
            settings = settings,
            application = applicationContext as BydCollectorApplication,
            stopRuntime = { stopRuntimeForMaintenance(it) },
            drainRuntime = ::drainRuntimeForMaintenance,
            onStoreReopened = { newStore ->
                runOnRuntimeOwnerBlocking {
                    check(running.get()) { "Collector service stopped during database maintenance" }
                    rebuildStoreBackedRuntime(newStore)
                }
            },
            closeDebugStore = { debugStore.close() },
            onDebugStoreReopened = { newStore ->
                val storageReady = newStore.isCompactV2()
                runOnRuntimeOwnerBlocking {
                    check(running.get()) { "Collector service stopped during debug database maintenance" }
                    rebindDebugStoreAfterMaintenance(newStore, storageReady)
                }
            }
        )
        createNotificationChannel()
        publishDashboardRuntimeFlags()
        if (!startupShutdownSuppressed) {
            mainHandler.postDelayed(dashboardHeartbeatTask, DASHBOARD_RUNTIME_HEARTBEAT_MS)
            registerTelegramNetworkCallback()
        }
        DirectStreamController.setDiagnostic { category, detail ->
            store.recordEvent(category, "Direct stream controller state changed", detail)
        }
        if (settings.hasActiveAccessWork()) {
            requestAccessSelfCheck("runtime_supervisor_start")
        }
        if (!startupShutdownSuppressed) reconcileApn3()
        if (!startupShutdownSuppressed) openRuntimeStore("kpi_start") { startKpiWorker() }
    }

    private fun startOptionalStartupWork() {
        if (!running.get() || serviceDestroyed.get() || settings.isUserShutdownRequested()) return
        if (!startupCollectionGate.releaseIfReady(
                mainStartInProgress.get() || mainStartRetryScheduled || mainRuntimeStatus == RuntimeActionStatus.STARTING,
                debugStartInProgress.get() || debugStartQueued.get() || debugStartRetryScheduled ||
                    debugRuntimeStatus == DebugRuntimeStatus.STARTING
            )) return
        restoreDashboardPollHealth()
        (applicationContext as BydCollectorApplication).startDashboardMetrics()
        scheduleIntegrationDashboardRefresh()
        scheduleDatabaseFootprintRefresh(force = true)
        requestEcMeanRefresh()
        if (::tripRuntime.isInitialized && !deferredEnergyWorker.isRunning()) deferredEnergyWorker.start()
    }

    private fun restoreDashboardPollHealth() {
        val generation = dashboardMetricsGeneration.get()
        try {
            dashboardMetricsExecutor.execute {
                try {
                    val health = (application as BydCollectorApplication).tryTelemetryStoreRead {
                        it.currentPollHealth(isMainPollingRunning())
                    } ?: return@execute
                    if (!health.available) return@execute
                    if (generation != dashboardMetricsGeneration.get()) return@execute
                    dashboardUiStateStore.restoreMainPollState(DashboardMainPollState(
                        activeSessionId = health.activeSessionId,
                        lastSuccessAt = DisplayTimeFormatter.formatNullable(health.lastSuccessAt),
                        lastError = health.lastError,
                        lastErrorAt = DisplayTimeFormatter.formatNullable(health.lastErrorAt),
                        lastPollStatus = DashboardStateProvider.formatTrailingTimestamp(health.lastPollStatus),
                        elapsedMs = health.elapsedMs,
                        requestCount = health.requestCount
                    ))
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Dashboard recent poll restore failed", error)
                }
            }
        } catch (error: RejectedExecutionException) {
            Log.w(TAG, "Dashboard recent poll restore rejected", error)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!runtimeInitialized) {
            if (intent?.action == ACTION_SHUTDOWN) {
                check(CollectorSettings(applicationContext).setUserShutdownRequested(true)) {
                    "Could not persist Shutdown during storage initialization"
                }
                CollectorAutoStart.cancelArchiveRetry(applicationContext)
                pendingStartCommands.clear()
            }
            pendingStartCommands += intent?.let(::Intent)
            return if (CollectorSettings(applicationContext).isUserShutdownRequested()) START_NOT_STICKY else START_STICKY
        }
        return try { executeStartCommand(intent) } finally {
            startupCollectionGate.commandsHandled()
            openRuntimeStore("optional_startup") { startOptionalStartupWork() }
        }
    }

    private fun handleStartCommand(intent: Intent?): Int {
        val stickyRestart = intent?.action == null
        val action = intent?.action ?: "sticky_restart"
        val forceKeepAliveStatusCheck = intent?.getBooleanExtra(EXTRA_FORCE_KEEP_ALIVE_STATUS_CHECK, false) == true
        if (action == ACTION_SHUTDOWN) {
            shutdownByUser()
            return START_NOT_STICKY
        }
        if (settings.isUserShutdownRequested()) {
            if (action == CollectorAutoStart.ACTION_KEEP_ALIVE_STOP_RETRY) {
                CollectorAutoStart.cancelKeepAliveStopRetry(applicationContext)
            }
            suppressStartAfterUserShutdown(action)
            return START_NOT_STICKY
        }
        if (keepAliveSupervisor.isShutdown()) {
            keepAliveSupervisor = KeepAliveSupervisor(applicationContext, store)
        }
        if (action == CollectorAutoStart.ACTION_KEEP_ALIVE_STOP_RETRY) {
            val retryAttempt =
                intent?.getIntExtra(CollectorAutoStart.EXTRA_KEEP_ALIVE_STOP_RETRY_ATTEMPT, 0) ?: 0
            if (keepAliveStopRetryBlockedByMaintenance()) {
                CollectorAutoStart.deferKeepAliveStopRetry(applicationContext, retryAttempt)
            } else {
                reconcileKeepAliveStopRetry(retryAttempt)
            }
            return START_STICKY
        }
        recoverInterruptedMaintenanceIfNeeded(action)
        recoverInterruptedArchiveStorageIfNeeded(action)
        if (
            maintenanceActive.get() &&
            activeMaintenanceOperation == DbMaintenanceOperation.ARCHIVE &&
            action !in setOf(ACTION_CANCEL_DATABASE_MAINTENANCE, ACTION_START_DEBUG,
                ACTION_RECONCILE_DEBUG, ACTION_STOP_DEBUG)
        ) {
            return START_STICKY
        }
        if (stickyRestart) reconcilePendingCutoverArchiveStorage(action)
        if (action == ACTION_CHECK_RUNTIME) {
            queueRuntimeHealthCheck(forceKeepAliveStatusCheck)
            return START_STICKY
        }
        if (stickyRestart) {
            reconcilePersistedRuntime(resetCollectionToAutoStartDemand = true)
        } else when (action) {
            ACTION_STOP -> {
                //MainActivity commits the desired/manual flags before dispatching this action.
                //Do not let a delayed stop intent overwrite a newer start intent.
                if (!settings.isPollingEnabled() && settings.isMainManuallyStopped()) {
                    settings.setMainManuallyStopped(true)
                    settings.setPollingEnabled(false)
                    stopMain("polling_disabled")
                }
                reconcileCollection()
            }
            ACTION_START_DEBUG -> {
                reconcileCollection(DEBUG_REASON_MANUAL)
            }
            ACTION_RECONCILE_DEBUG -> reconcileDebugRuntime()
            ACTION_STOP_DEBUG -> {
                if (!settings.isDebugPollingEnabled() && settings.isDebugManuallyStopped()) {
                    settings.setDebugManuallyStopped(true)
                    settings.setDebugPollingEnabled(false)
                    stopDebug("debug_disabled")
                }
                reconcileCollection()
            }
            ACTION_RECONCILE_KEEP_ALIVE -> reconcilePersistedRuntime(
                reconcileKeepAliveState = true,
                forceKeepAliveStatusCheck = forceKeepAliveStatusCheck
            )
            ACTION_START_MQTT_EXPORT -> startMqttExport(clearManualStop = true)
            ACTION_RECONCILE_MQTT_EXPORT -> reconcileMqttAutoStart()
            ACTION_STOP_MQTT_EXPORT -> stopMqttExport(manualStop = true)
            ACTION_START_INFLUX_EXPORT -> startInfluxExport(clearManualStop = true)
            ACTION_RECONCILE_INFLUX_EXPORT -> reconcileInfluxAutoStart()
            ACTION_STOP_INFLUX_EXPORT -> stopInfluxExport(manualStop = true)
            ACTION_RECONCILE_TELEGRAM -> reconcileTelegramRuntime(unblockBlocked = intent?.getBooleanExtra("unblockBlocked", true) ?: true)
            ACTION_TEST_TELEGRAM -> testTelegramConnection()
            ACTION_ARCHIVE_DATABASE -> startDatabaseMaintenance(DbMaintenanceOperation.ARCHIVE)
            ACTION_ARCHIVE_DEBUG_DATABASE -> startDatabaseMaintenance(DbMaintenanceOperation.DEBUG_ARCHIVE)
            ACTION_CANCEL_DATABASE_MAINTENANCE -> cancelDatabaseMaintenance()
            ACTION_RECONCILE_ARCHIVE_STORAGE -> {
                ensureForegroundForChannel("Archive storage")
                enqueueArchiveStorageMaintenance(null, manualRetry = intent?.getBooleanExtra(EXTRA_ARCHIVE_MANUAL_RETRY, false) == true)
            }
            ACTION_DELETE_ARCHIVES -> {
                ensureForegroundForChannel("Archive storage")
                enqueueArchiveDelete(intent?.getStringArrayListExtra(EXTRA_ARCHIVE_IDS).orEmpty())
            }
            ACTION_START -> reconcileCollection(forceKeepAliveStatusCheck = forceKeepAliveStatusCheck)
        }
        if (!stickyRestart) reconcilePendingCutoverArchiveStorage(action)
        reconcileBusinessRuntime()
        configureDesiredStreams()
        reconcilePersistedHelperStateAsync()
        reconcileAccessSelfCheckSchedule()
        return START_STICKY
    }

    override fun onDestroy() {
        requireRuntimeOwner()
        serviceDestroyed.set(true)
        com.bydcollector.collector.apn3.Apn3Client.detach(this)
        mqttTransfer.advance()
        influxTransfer.advance()
        if (::businessWorker.isInitialized && monitoredBusinessWorker === businessWorker) monitoredBusinessWorker = null
        HaTailscaleRuntime.current()?.removeReadyListener(influxTransportReadyListener)
        (applicationContext as BydCollectorApplication).updateRuntime.onVehiclePowerChanged(null, "collector_destroyed")
        mainStartGeneration.incrementAndGet()
        pendingStartCommands.clear()
        // Do not interrupt an in-progress SQLite transaction; its stale result is fenced below.
        startupExecutor.shutdown()
        if (!runtimeInitialized) {
            debugStartExecutor.shutdownNow()
            maintenanceExecutor.shutdownNow()
            archiveStorageExecutor.shutdownNow()
            tailscaleExecutor.shutdownNow()
            dashboardMetricsExecutor.shutdownNow()
            shutdownMqttExecutor(interrupt = true)
            shutdownInfluxExecutor()
            super.onDestroy()
            return
        }
        running.set(false)
        closeEcMeanProvider()
        kpiRuntimeGeneration.incrementAndGet()
        kpiLiveMode = false
        kpiInteractive = false
        cancelKpiFrame()
        kpiDrainWorker?.closeAndJoin(0L)
        if (kpiVisibilityListenerAttached) {
            KpiUiVisibility.removeListener(kpiVisibilityListener)
            unregisterReceiver(kpiScreenReceiver)
            kpiVisibilityListenerAttached = false
        }
        signalKpiWorker()
        if (::businessIntake.isInitialized) businessIntake.stopAndJoin(0L)
        if (::businessNormalizer.isInitialized) businessNormalizer.stopAndJoin(0L)
        if (::mainBusinessProjectionWorker.isInitialized) mainBusinessProjectionWorker.stopAndJoin(0L)
        if (::businessWorker.isInitialized) businessWorker.stopAndJoin(0L)
        scheduleBusinessTimer(false)
        if (::deferredEnergyWorker.isInitialized) deferredEnergyWorker.stopAndJoin(0L)
        kpiWorker?.interrupt()
        getSharedPreferences(CollectorSettings.PREFS_NAME, Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(collectionPolicyListener)
        debugStoreCloseRequested.set(true)
        (applicationContext as BydCollectorApplication).cancelHistoricalEnergyBackfill()
        maintenanceRuntimeRestoreAllowed.set(false)
        telegramWorkGeneration.incrementAndGet()
        telegramRecoveryCoalescer.invalidate()
        unregisterTelegramNetworkCallback()
        mainHandler.removeCallbacks(accessSelfCheckTask)
        mainHandler.removeCallbacks(dashboardHeartbeatTask)
        mainHandler.removeCallbacks(kpiPublishTask)
        cancelMqttRetry()
        cancelInfluxRetry("service_destroyed")
        cancelTelegramTick()
        accessSelfCheckScheduled = false
        stopCollection("service_destroyed")
        DirectStreamController.releaseApp()
        DirectStreamController.setDiagnostic(null)
        if (::tripRuntime.isInitialized) tripRuntime.close()
        keepAliveSupervisor.shutdown()
        debugStartExecutor.shutdownNow()
        mainHandler.removeCallbacks(retentionWake)
        closeDebugStoreAfterDebugStartExecutorStops()
        maintenanceExecutor.shutdownNow()
        archiveStorageExecutor.shutdownNow()
        cancelQueuedArchiveWork?.invoke()
        cancelQueuedArchiveWork = null
        tailscaleExecutor.shutdownNow()
        dashboardMetricsExecutor.shutdownNow()
        shutdownMqttExecutor(interrupt = true)
        shutdownInfluxExecutor()
        shutdownTelegramExecutor()
        activeMaintenanceOperation = null
        maintenanceActive.set(false)
        maintenanceRunningInProcess.set(false)
        mainPollingRunning.set(false)
        mainRuntimeStatus = RuntimeActionStatus.STOPPED
        debugRuntimeStatus = DebugRuntimeStatus.STOPPED
        debugRuntimeError = null
        mqttRuntimeStatus = RuntimeActionStatus.STOPPED
        influxRuntimeStatus = RuntimeActionStatus.STOPPED
        mainRuntimeStatusRef.set(mainRuntimeStatus)
        debugRuntimeStatusRef.set(debugRuntimeStatus)
        mqttRuntimeStatusRef.set(mqttRuntimeStatus)
        influxRuntimeStatusRef.set(influxRuntimeStatus)
        recordInfluxDiagnostic(
            com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                "influx_runtime_state",
                mapOf(
                    "running" to "false",
                    "generation" to influxWorkGeneration.get().toString(),
                    "queued" to "false",
                    "inflight" to influxWorkInFlight.get().toString(),
                    "frozen" to "false",
                    "actual_route" to "none",
                    "endpoints" to "none",
                    "reason" to "service_destroyed"
                )
            )
        )
        publishDashboardRuntimeFlags()
        mqttConnection.release()
        influxConnection.release()
        clearDashboardVehicleKpis()
        closeDebugStoreAfterLocalWorkers()
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // The visible task belongs to another UID. Closing our transient launcher
        // must not reset, checkpoint, or schedule a second collection session.
        super.onTaskRemoved(rootIntent)
    }

    override fun onTimeout(startId: Int) {
        handleForegroundServiceTimeout(startId, null)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundServiceTimeout(startId, fgsType)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createTelemetryPoller(
        ownerMode: DirectHelperOwnerMode = DirectHelperOwnerMode.APP_GAP_SPOOL
    ): TelemetryPoller {
        val mainConsumerOwner = Any()
        var ownedPoller: TelemetryPoller? = null
        val ownsCurrentPollerSlot = {
            val current = ownedPoller
            current != null && running.get() && poller === current
        }
        val isOwnedPollerCurrent = {
            val current = ownedPoller
            current != null && running.get() && poller === current && current.isRunning()
        }
        val helper = DirectVehicleHelperClient()
        val adbClient = AdbLocalClient(File(applicationContext.filesDir, "adb_keys"))
        val observer = createSuccessfulPollObserver()
        val liveClient = DirectTelemetryClient(
            context = applicationContext,
            adbClient = adbClient,
            helper = helper,
            expectedOwnerMode = ownerMode,
            ensureStreamReady = {
                DirectStreamController.ensureConsumerReady(
                    CollectorHelperProtocol.STREAM_MAIN,
                    mainConsumerOwner
                ) {
                    isOwnedPollerCurrent() && !Thread.currentThread().isInterrupted &&
                        settings.isPollingEnabled() && !settings.isMainManuallyStopped() &&
                        !maintenanceBlocksRuntimeStart()
                }
            }
        )
        val live = PollPersistenceCoordinator(
            store = store,
            client = liveClient,
            successfulPollObserver = observer,
            isActive = isOwnedPollerCurrent
        )
        val replay = TelemetryWorkerReplayCoordinator(
            store = store,
            ensureHelper = {
                liveClient.ensureHelperReady(ownerMode)?.let { failure -> "${failure.category}: ${failure.message}" }
            },
            pendingSamples = helper::pendingWorkerSamples,
            acknowledgeSample = helper::acknowledgeWorkerSample,
            successfulPollObserver = observer,
            isActive = isOwnedPollerCurrent
        )
        val pollCycles = TelemetryWorkerReplayPollCycleRunner(replay = replay, live = live)
        val nextPoller = TelemetryPoller(
            object : PollCycleRunner {
                override fun pollOnce(sessionId: Long): PollCycleResult? =
                    (applicationContext as BydCollectorApplication).withDatabaseRead {
                        if (!isOwnedPollerCurrent() || Thread.currentThread().isInterrupted)
                            throw InterruptedException("Main collection owner stopped")
                        pollCycles.pollOnce(sessionId)
                    }
            },
            onCycleResult = { result ->
                if (isOwnedPollerCurrent()) handlePollCycleResult(result)
            },
            onRuntimeError = { error ->
                if (ownsCurrentPollerSlot()) {
                    mainPollFailure.set(PollCycleResult(null, false, "poller_runtime_error", 0L, 0,
                        errorMessage = error.diagnosticDetail("Main poller")))
                    store.recordEvent("poller_runtime_error", "Main poller cycle failed", error.diagnosticDetail())
                }
            },
            onStarted = { beginAppDiagnostics(CollectorHelperProtocol.STREAM_MAIN, mainConsumerOwner) },
            onCycleDuration = { duration ->
                recordAppPollDuration(CollectorHelperProtocol.STREAM_MAIN, mainConsumerOwner, duration)
            },
            onStopped = {
                endAppDiagnostics(CollectorHelperProtocol.STREAM_MAIN, mainConsumerOwner)
                if (ownsCurrentPollerSlot()) {
                    mainCallbackIntake.stopAndJoin(0L)
                    callbackNormalizer.stopAndJoin(0L)
                }
                DirectStreamController.releaseLease(CollectorHelperProtocol.STREAM_MAIN, mainConsumerOwner)
            }
        )
        ownedPoller = nextPoller
        mainPollerOwnerMode = ownerMode
        return nextPoller
    }

    private fun createCallbackIntake(stream: Int): CallbackIntakeWorker {
        // Each intake owns its Binder client: a slow getter or the other stream cannot hold its lock.
        val queueStatus = CallbackQueueStatusTracker()
        val helper = DirectVehicleHelperClient()
        val drain = callbackDrain(helper, stream, queueStatus)
        // Keep the launch cooldown across retries and worker restarts for this intake.
        val businessLauncher = if (stream == CollectorHelperProtocol.STREAM_BUSINESS)
            DirectTelemetryClient(applicationContext, helper = helper,
                expectedOwnerMode = DirectHelperOwnerMode.APP_GAP_SPOOL,
                ensureStreamReady = { DirectStreamController.ensureReady(stream) }) else null
        var retainedOwnerChecked = false
        return CallbackIntakeWorker(
            threadName = "byd-callback-intake-$stream",
            ready = {
                try {
                    if (businessLauncher != null && (!businessLegacyReady || DirectStreamController.credentials(stream) == null)) {
                        businessLauncher.ensureHelperReady()?.let { error("${it.category}: ${it.message}") }
                        transferLegacyBusinessTail()
                        DirectStreamController.ensureConsumerReady(stream, businessConsumerOwner) {
                            running.get() && settings.runtimeDemand().business
                        }.also { ready ->
                            if (ready) mainHandler.post {
                                if (running.get() && !settings.isUserShutdownRequested()) reconcileBusinessRuntime()
                            }
                        }
                    } else DirectStreamController.credentials(stream) != null
                } catch (error: Exception) {
                    if (stream == CollectorHelperProtocol.STREAM_BUSINESS && error !is InterruptedException) {
                        telegramTelemetryHealth.observe(TelegramTelemetryHealth.Channel.CALLBACK,
                            telegramTelemetryHealth.beginObservation(), error.diagnosticDetail("business helper readiness"),
                            System.currentTimeMillis())
                    }
                    throw error
                }
            },
            drain = {
                val ticket = telegramTelemetryHealth.beginObservation()
                val attached = try {
                    val retainedOwners = if (stream == CollectorHelperProtocol.STREAM_BUSINESS && !retainedOwnerChecked)
                        (applicationContext as BydCollectorApplication).withBusinessDatabaseRead {
                            setOfNotNull(businessStore.lastBusinessCallbackOwner())
                        } else emptySet()
                    helper.observeCallbackSource(stream, retainedOwners) { loss -> onConfirmedCallbackSourceLoss(stream, loss) }
                } catch (error: Exception) {
                    if (stream == CollectorHelperProtocol.STREAM_BUSINESS && error !is InterruptedException) {
                        telegramTelemetryHealth.observe(TelegramTelemetryHealth.Channel.CALLBACK, ticket,
                            error.diagnosticDetail("callback source registration"), System.currentTimeMillis())
                    }
                    throw error
                }
                retainedOwnerChecked = true
                val opening = if (stream == CollectorHelperProtocol.STREAM_BUSINESS) businessSpoolOpening.get() else null
                drain.drain(maxBatches = 1).also { result ->
                    if (opening != null && result.drained) {
                        finishBusinessSpoolOpening(opening, attached)
                    }
                }
            },
            armBatchReady = { wake ->
                val ticket = telegramTelemetryHealth.beginObservation()
                try {
                    helper.awaitCallbackBatch(stream, wake) { loss ->
                        onConfirmedCallbackSourceLoss(stream, loss)
                    }.also {
                        if (stream == CollectorHelperProtocol.STREAM_BUSINESS) {
                            telegramTelemetryHealth.observe(TelegramTelemetryHealth.Channel.CALLBACK,
                                ticket, null, System.currentTimeMillis())
                        }
                    }
                } catch (error: Exception) {
                    if (stream == CollectorHelperProtocol.STREAM_BUSINESS && error !is InterruptedException) {
                        telegramTelemetryHealth.observe(TelegramTelemetryHealth.Channel.CALLBACK,
                            ticket, error.diagnosticDetail("callback wait registration"), System.currentTimeMillis())
                    }
                    throw error
                }
            },
            onStatus = { summary ->
                queueCallbackDiagnostic(stream, summary.detail +
                    (summary.fault?.let { "\n${it.diagnosticDetail()}" } ?: ""))
            },
            onStopped = {
                if (stream == CollectorHelperProtocol.STREAM_SECONDARY) {
                    secondaryCallbackFinished.set(true)
                    mainHandler.post { closeDebugStoreAfterLocalWorkers() }
                }
            },
            queueStatusTracker = queueStatus
        )
    }

    /** If the successor has not produced a batch, the empty FIFO is the first safe
     * point at which to close the previous source. A failed read never counts as empty. */
    private fun finishBusinessSpoolOpening(opening: BusinessSpoolOpening, attached: Pair<String, String>) {
        synchronized(businessDrainLock) {
            checkBusinessOwner()
            // A stale empty reply cannot release the timer for a newer death notification.
            if (businessSpoolOpening.get() !== opening) return
            if (opening.loss?.let { it.helperBootId == attached.first && it.helperGeneration == attached.second } == true) return
            (applicationContext as BydCollectorApplication).withBusinessDatabaseRead {
                businessStore.closeReplacedBusinessOwnerOnEmpty(attached, System.currentTimeMillis(), SystemClock.elapsedRealtime())
            }
            if (!businessSpoolOpening.compareAndSet(opening, null)) return
        }
        businessWorker.signal()
    }

    private fun onConfirmedCallbackSourceLoss(stream: Int, loss: DirectCallbackSourceLoss) {
        val identity = "${loss.helperBootId}:${loss.helperGeneration}"
        synchronized(observedCallbackLoss) {
            if (observedCallbackLoss[stream - 1] == identity) return
            observedCallbackLoss[stream - 1] = identity
        }
        if (stream == CollectorHelperProtocol.STREAM_BUSINESS) {
            // A Binder death can precede the replacement notice. Stop live timer proofs
            // immediately, but let the FIFO order the durable loss after all saved inputs.
            businessSpoolOpening.set(BusinessSpoolOpening(loss))
            telegramTelemetryHealth.observe(TelegramTelemetryHealth.Channel.CALLBACK,
                telegramTelemetryHealth.beginObservation(), "${loss.reason}: ${loss.diagnostic}", loss.observedWallMs)
            businessWorker.signal()
        }
        try {
            dashboardMetricsExecutor.execute {
                runCatching {
                    store.recordEvent("callback_source_lost", "Confirmed helper source loss",
                        "stream=$stream helper_boot=${loss.helperBootId} helper_generation=${loss.helperGeneration} " +
                            "reason=${loss.reason} observed_wall_ms=${loss.observedWallMs} " +
                            "observed_elapsed_ms=${loss.observedElapsedMs}\n${loss.diagnostic}")
                }.onFailure { error -> Log.e("BydCollector", "Could not persist helper-loss diagnostic", error) }
            }
        } catch (error: RejectedExecutionException) {
            Log.w("BydCollector", "Helper-loss diagnostic owner is stopping: ${loss.reason}", error)
        }
    }

    private fun queueCallbackDiagnostic(stream: Int, detail: String) {
        reportAppDiagnostics()
        val main = stream == CollectorHelperProtocol.STREAM_MAIN
        val desired = if (stream == 4) settings.runtimeDemand().business else if (main) settings.isPollingEnabled() else settings.isDebugPollingEnabled()
        val automatic = stream == 4 || if (main) settings.isAutoStartEnabled() else settings.isDebugAutoStartEnabled()
        val stopped = if (stream == 4) false else if (main) settings.isMainManuallyStopped() else settings.isDebugManuallyStopped()
        val stateDetail = "stream=$stream desired=$desired " +
            "consumer_ready=${DirectStreamController.credentials(stream) != null} " +
            "policy_autonomy=${desired && automatic && !stopped && !settings.isUserShutdownRequested()} $detail"
        // Worker reports transitions immediately and aggregates counters every 30 seconds.
        // Record evidence before the coalesced/possibly slow Binder status lookup.
        store.recordEvent("callback_intake_state", "Callback consumer state", stateDetail)
        val queued = callbackDiagnosticQueued[stream - 1]
        if (!queued.compareAndSet(false, true)) return
        try {
            dashboardMetricsExecutor.execute {
                try {
                    val backlog = DirectVehicleHelperClient().callbackSpoolStatus(stream)
                    if (backlog.ok) callbackBacklogBytes[stream - 1].set(backlog.footprintBytes)
                    val loss = backlog.loss
                    store.recordEvent("callback_drain_summary", "Callback raw persistence summary",
                        "$stateDetail spool_status=${backlog.status} " +
                            "spool_bytes=${backlog.footprintBytes} ram_bytes=${backlog.liveRetainedBytes} ready_batches=${backlog.readyBatches} " +
                            "quarantined_files=${backlog.quarantinedFiles} loss_count=${loss?.count ?: 0} " +
                            "loss_first_wall_ms=${loss?.firstWallMs} loss_last_wall_ms=${loss?.lastWallMs} " +
                            "loss_reason=${loss?.reason.orEmpty()} spool_error=${backlog.error.orEmpty()}")
                } finally { queued.set(false) }
            }
        } catch (_: RejectedExecutionException) { queued.set(false) }
    }

    private fun beginAppDiagnostics(stream: Int, owner: Any) = synchronized(appProcessWindow) {
        if (diagnosticOwners.isEmpty()) appProcessWindow.reset()
        diagnosticOwners[stream] = owner
    }

    private fun recordAppPollDuration(stream: Int, owner: Any, durationMs: Long) {
        synchronized(appProcessWindow) {
            if (diagnosticOwners[stream] !== owner) return
            appProcessWindow.recordPollDuration(stream, durationMs)
        }
        reportAppDiagnostics()
    }

    private fun endAppDiagnostics(stream: Int, owner: Any) {
        val snapshot = synchronized(appProcessWindow) {
            if (diagnosticOwners[stream] !== owner) return
            diagnosticOwners.remove(stream)
            if (diagnosticOwners.isEmpty()) appProcessWindow.finishWindow() else null
        }
        snapshot?.let {
            runCatching { recordAppDiagnosticWindow(it) }
                .onFailure { error -> Log.w("BydCollector", "Terminal process diagnostic failed", error) }
        }
    }

    private fun reportAppDiagnostics() {
        val snapshot = synchronized(appProcessWindow) {
            if (diagnosticOwners.isEmpty()) return
            appProcessWindow.snapshotIfDue()
        }
        snapshot?.let {
            runCatching { recordAppDiagnosticWindow(it) }
                .onFailure { error -> Log.w("BydCollector", "Process diagnostic failed", error) }
        }
    }

    private fun recordAppDiagnosticWindow(snapshot: BoundedProcessWindow.Snapshot) {
        val progress = normalizationProgress
        val now = System.currentTimeMillis()
        store.recordEvent("app_process_window", "APP CPU and poll-cycle summary",
            "process=app duration_scope=app_poll_cycle ${snapshot.toJson()} normalization_page_processed=${progress?.processed} " +
                "normalization_completed_page_lag_ms=${progress?.let { page -> page.oldestWallMs?.let { (page.completedWallMs - it).coerceAtLeast(0L) } }} " +
                "normalization_last_completion_age_ms=${progress?.let { (now - it.completedWallMs).coerceAtLeast(0L) }} " +
                "normalization_last_completion_wall_ms=${progress?.completedWallMs} " +
                "normalization_page_may_have_more=${progress?.hasMore} business_processed=${businessProcessed.get()} " +
                "business_last_page_oldest_wall_ms=$businessOldestPageWallMs")
    }

    private fun callbackDrain(
        helper: DirectVehicleHelperClient,
        stream: Int,
        queueStatus: CallbackQueueStatusTracker? = null
    ): CallbackBatchDrainCoordinator =
        CallbackBatchDrainCoordinator(
            download = {
                val ticket = telegramTelemetryHealth.beginObservation()
                try {
                    helper.drainCallbackBatch(stream).also { reply ->
                        if (stream == CollectorHelperProtocol.STREAM_BUSINESS &&
                            reply.status != CollectorHelperProtocol.STATUS_STALE_TOKEN &&
                            reply.status != CollectorHelperProtocol.STATUS_REPLAY_PENDING) {
                            telegramTelemetryHealth.observe(TelegramTelemetryHealth.Channel.CALLBACK, ticket,
                                if (reply.ok) null else "callback download status=${reply.status}: ${reply.error}",
                                System.currentTimeMillis())
                        }
                    }
                } catch (error: Exception) {
                    if (stream == CollectorHelperProtocol.STREAM_BUSINESS && error !is InterruptedException) {
                        telegramTelemetryHealth.observe(TelegramTelemetryHealth.Channel.CALLBACK, ticket,
                            error.diagnosticDetail("callback download"), System.currentTimeMillis())
                    }
                    throw error
                }
            },
            importBatch = { batch, digest, delivery ->
                val application = applicationContext as BydCollectorApplication
                val previousFailure = mainPollFailure.get()
                val gate = if (stream == CollectorHelperProtocol.STREAM_BUSINESS) application.businessDatabaseGate
                    else if (stream == CollectorHelperProtocol.STREAM_MAIN) application.databaseMaintenanceGate
                    else application.secondaryDatabaseMaintenanceGate
                val imported = gate.withRead {
                    if (!running.get() || Thread.currentThread().isInterrupted)
                        throw InterruptedException("Callback owner stopped")
                    if (stream == CollectorHelperProtocol.STREAM_BUSINESS) businessStore.importCallbackBatch(batch, digest, delivery)
                    else if (stream == CollectorHelperProtocol.STREAM_MAIN) store.importCallbackBatch(batch, digest, delivery)
                    else debugStore.importCallbackBatch(batch, digest, delivery)
                }
                if (imported is com.bydcollector.collector.data.callback.CallbackImportResult.Committed && !imported.duplicate) {
                    if (imported.eventCount > 0 && stream != CollectorHelperProtocol.STREAM_BUSINESS) {
                        val main = stream == CollectorHelperProtocol.STREAM_MAIN
                        if (main) lastMainCallbackCommitWallMs.set(System.currentTimeMillis())
                        if (main && previousFailure?.category == "db_write_error")
                            mainPollFailure.compareAndSet(previousFailure, null)
                        dashboardUiStateStore.publishCallbackCommit(main, sessionId,
                            checkNotNull(DisplayTimeFormatter.formatNullable(java.time.Instant.now().toString())))
                        if (main) mainHandler.post {
                            if (mainPollingRunning.get()) {
                                publishStatusHeartbeat()
                                if (mainCollectionQueueState()?.phase != com.bydcollector.collector.data.callback.CallbackQueuePhase.ERROR)
                                    updateNotification(notificationText(true, isDebugPollerRunning(),
                                        settings.keepAliveConfig().anyEnabled, settings.isTelegramEnabled()))
                            }
                        }
                    }
                    if (stream == CollectorHelperProtocol.STREAM_BUSINESS) {
                        businessNormalizer.signal()
                        businessWorker.signal()
                    }
                    if (stream == CollectorHelperProtocol.STREAM_MAIN) {
                        callbackNormalizer.signal()

                    }
                }
                imported
            },
            acknowledge = { helper.acknowledgeCallbackSpool(stream, it) },
            quarantine = { descriptor, reason -> helper.quarantineCallbackSpool(stream, descriptor, reason) },
            onDownloadStarted = { queueStatus?.downloadStarted() },
            onPendingBatchObserved = { headWallMs -> queueStatus?.pendingBatchObserved(headWallMs) },
            onRawCommitCompleted = { queueStatus?.rawCommitCompleted() },
            onPendingBatchCompleted = { queueStatus?.pendingBatchCompleted() }
        )

    private fun normalizeCallbackPage(): Boolean =
        (applicationContext as BydCollectorApplication).withDatabaseRead {
        if (!running.get() || Thread.currentThread().isInterrupted)
            throw InterruptedException("Callback normalization owner stopped")
        // Bound each SQLite writer transaction; raw intake does not wait behind an entire backlog.
        val result = store.normalizePendingCallbackPage(vehicleStateNormalizer, limit = 64)
        normalizationProgress = NormalizationProgress(result.processedCount, result.oldestPageReceivedWallMs,
            System.currentTimeMillis(), result.hasMore)
        if (result.summary.observedCount > 0) publishNormalizedWrite(result.summary, result.appliedObservations)
        mainNormalizationFault = null
        result.hasMore
    }

    private fun publishNormalizedWrite(summary: NormalizedWriteSummary,
        observations: List<NormalizedObservation> = emptyList()) {
        scheduleDatabaseFootprintRefresh(force = false)
        if (summary.changedCategories.isNotEmpty()) normalizedStateChangedCallback?.invoke(summary.changedCategories)
        exportInfluxAfterNormalizedWrite(summary)
    }

    private fun createSuccessfulPollObserver(): SuccessfulPollObserver {
        val fallbackSource = LivePollSource()
        return object : SuccessfulPollObserver {
            override fun onSuccessfulPoll(
                sessionId: Long, pollId: Long, timestamp: String, readings: List<PollReading>, origin: PollOrigin
            ) = onSourcePoll(sessionId, pollId, timestamp, readings, origin,
                fallbackSource.capture(SystemClock.elapsedRealtime()))

            override fun onSourcePoll(
                sessionId: Long, pollId: Long, timestamp: String, readings: List<PollReading>,
                origin: PollOrigin, source: com.bydcollector.collector.data.polling.PollSampleSource
            ) {
                // Business consumers recover from the journal even if normalization fails here.
                businessWorker.signal()
                val normalized = store.applySourcePollNormalization(pollId, timestamp, source, readings, vehicleStateNormalizer)
                publishNormalizedWrite(normalized.summary, normalized.appliedObservations)
                if (origin == PollOrigin.LIVE) {
                    (applicationContext as BydCollectorApplication).scheduleHistoricalEnergyBackfill(historicalEnergyGeneration)
                }
            }

            override fun onSourceFailure(
                sessionId: Long, pollId: Long, timestamp: String, origin: PollOrigin,
                source: com.bydcollector.collector.data.polling.PollSampleSource
            ) {
                businessWorker.signal()
            }
        }
    }
    /** Database maintenance has no helper/vehicle requests. Never delay Trips waiting for Telegram. */
    private fun scheduleBusinessRetention() {
        if (!running.get() || !businessLegacyReady || settings.isUserShutdownRequested() ||
            serviceDestroyed.get() || businessUnavailable != null || tripsUnavailable != null ||
            !::energyCoordinator.isInitialized || archiveStorageExecutor.isShutdown || !retentionQueued.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(retentionWake)
        try {
            archiveStorageExecutor.execute {
                var delay = 300_000L
                try {
                    if (!running.get() || settings.isUserShutdownRequested() || maintenanceBlocksRuntimeStart()) return@execute
                    val app = applicationContext as BydCollectorApplication
                    val trips = BydCollectorApplication.trips(applicationContext)
                    val telegram = app.telegramStoreOrNull()
                    val telegramDisabled = !settings.isTelegramEnabled()
                    val backlog = businessStore.businessTelegram.hasPending()
                    val detector = telegram?.takeUnless { telegramDisabled && backlog }
                        ?.let { TelegramEventState.fromJson(it.telegramRuntimeState()) }
                    val energy = energyCoordinator.runtimeStatus()
                    val db = businessStore.businessDatabase()
                    val openTrip = trips.loadOpenSession() != null
                    val archived = if (mainUnavailable == null) app.tryDatabaseRead {
                        settings.archivedMainGenerations() - store.businessInputGeneration()
                    }.orEmpty() else emptySet()
                    val mode = when {
                        detector?.chargingActive == true -> "charging"
                        openTrip -> "trip"
                        energy.active -> "powered"
                        else -> "parked"
                    }
                    val dependency = when {
                        openTrip || trips.pendingBusinessPage() != null ||
                            trips.pendingCompletions(Long.MAX_VALUE, 1).isNotEmpty() -> "trips"
                        energy.active || energyCoordinator.pendingProjection() != null ||
                            businessStore.hasDeferredEnergy() -> "energy"
                        telegram == null || telegramPageQueued.get() || (!telegramDisabled && backlog) -> "telegram"
                        detector?.chargingActive == true || detector?.chargingSessionId != null -> "charging"
                        detector?.tripId != null || detector?.powerSession != null ||
                            detector?.pendingPowerOffLocationTripId != null -> "telegram_session"
                        businessStore.nextPendingBusinessInput() != null -> "pending_inputs"
                        BusinessRetention.hasBlockingProjection(db, archived) -> "main"
                        !app.businessHistoryReviewed(businessStore.historicalBusinessInputSource()) -> "history"
                        else -> telegram.retentionDependency(telegramDisabled)
                    }
                    val now = System.currentTimeMillis()
                    BusinessRetention.sample(db, now, mode, dependency)
                    if (dependency == "history") app.historicalEnergyCandidatesChanged(historicalEnergyGeneration)
                    if (dependency == null && running.get() && !settings.isUserShutdownRequested()) {
                        delay = app.businessDatabaseGate.tryWithExclusive(0L) {
                            val store = businessStore
                            check(store.businessDatabase() === db) { "BUSINESS store changed during retention" }
                            val isolated = checkNotNull(telegram).isolatedBusinessInputs(store.businessInputGeneration())
                            if (telegramDisabled && (settings.isTelegramEnabled() || telegramPageQueued.get())) 60_000L
                            else BusinessRetention.advance(db, now, isolated, archived, telegramDisabled)
                        } ?: 60_000L
                    }
                } catch (e: Exception) {
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                    else recordStartupEvent("business_retention_deferred", e.diagnosticDetail())
                } finally {
                    retentionQueued.set(false)
                    if (running.get() && !serviceDestroyed.get() && !settings.isUserShutdownRequested())
                        mainHandler.postDelayed(retentionWake, delay)
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            retentionQueued.set(false)
            Log.w(TAG, "BUSINESS maintenance owner stopped", e)
        }
    }


    private fun drainBusinessPage(maintenanceDrain: Boolean = false): Boolean = telegramTelemetryHealth.processBusinessInput {
        drainBusinessPageLocked(maintenanceDrain, null)?.let { return@processBusinessInput it }
        // No business-owner lock or database lease is held across the bounded Binder wait.
        val status = businessTimerHelper.callbackSpoolStatus(CollectorHelperProtocol.STREAM_BUSINESS)
        drainBusinessPageLocked(maintenanceDrain, status) ?: false
    }

    private fun drainBusinessPageLocked(maintenanceDrain: Boolean,
        timerStatus: com.bydcollector.collector.data.direct.CallbackSpoolStatus?): Boolean? = synchronized(businessDrainLock) {
        checkBusinessOwner()
        val application = applicationContext as BydCollectorApplication
        val selectedStore = businessStore
        val generation = application.withBusinessDatabaseRead { selectedStore.businessInputGeneration() }
        val trips = BydCollectorApplication.trips(applicationContext)
        val pendingPage = trips.pendingBusinessPage()
        if (pendingPage != null) {
            check(pendingPage.generation == generation) { "Unfinished business page belongs to another Main generation" }
            if (application.withBusinessDatabaseRead { selectedStore.completedBusinessInputId() } >= pendingPage.entries.last().inputId) {
                finishBusinessHandoff(pendingPage)
                return@synchronized true
            }
        }
        if (businessGeneration != generation) {
            businessInputs = application.withBusinessDatabaseRead { selectedStore.loadBusinessInputCheckpoint() }
            businessContinuity = application.withBusinessDatabaseRead { selectedStore.loadBusinessInputContinuityCheckpoint() }
            businessGeneration = generation
        }
        val timeline = settings.telegramTimeline()
        val pendingRefs = application.withBusinessDatabaseRead { selectedStore.pendingBusinessInputs() }
        val activation = pendingRefs.firstOrNull()?.let(timeline)
        val refs = if (pendingPage == null) pendingRefs.takeWhile { timeline(it) == activation }
            else pendingRefs.take(pendingPage.entries.size)
        pendingPage?.requireReferences(refs)
        if (refs.isEmpty()) {
            if (SystemClock.elapsedRealtime() >= nextBusinessCleanupElapsedMs) {
                try {
                    // The business owner prevents a new handoff while both durable frontiers are checked.
                    check(selectedStore.businessInputGeneration() == generation)
                    if (!maintenanceDrain) scheduleBusinessRetention()
                    val lastPage = selectedStore.businessTelegram.lastPendingInput()
                    if (lastPage == null) trips.maintainEnergyBoundaries()
                    else if (!settings.isTelegramEnabled() && !telegramPageQueued.get()) {
                        trips.maintainEnergyBoundaries(
                            com.bydcollector.collector.data.trips.TripEnergyBoundaries.PendingPages(generation, lastPage))
                    }
                    businessCleanupFailure = null
                    nextBusinessCleanupElapsedMs = SystemClock.elapsedRealtime() + 30_000L
                } catch (error: Exception) {
                    if (error is InterruptedException) throw error
                    nextBusinessCleanupElapsedMs = SystemClock.elapsedRealtime() + 300_000L
                    val detail = error.diagnosticDetail("business metadata cleanup; ACK already independent")
                    if (businessCleanupFailure != detail) {
                        businessCleanupFailure = detail
                        try { selectedStore.recordEvent("business_cleanup_pending", "Business metadata cleanup remains pending", detail) }
                        catch (logging: Exception) { error.addSuppressed(logging); android.util.Log.e("BydCollector", "Cleanup diagnostic failed", error) }
                    }
                }
            }
            val active = synchronized(energyCoordinator) { energyCoordinator.runtimeStatus().active }
            if (!maintenanceDrain && businessSpoolOpening.get() != null) return@synchronized false
            val telegramDue = settings.isTelegramEnabled() && !selectedStore.businessTelegram.hasPending() &&
                telegramCoordinator?.detectorDeadlineAtMs?.let { it <= System.currentTimeMillis() } == true
            if (!maintenanceDrain && (telegramDue || (active && businessWorker.isRunning() &&
                SystemClock.elapsedRealtime() >= nextBusinessTimerElapsedMs))) {
                if (!businessStatusRetry.isDue(SystemClock.elapsedRealtime())) {
                    scheduleBusinessTimer(true)
                    return@synchronized false
                }
                // Service metadata only: never a periodic vehicle GET. Earlier callback records
                // must reach Main before a timer is allowed to extend their value.
                val status = timerStatus ?: return@synchronized null
                if (status.ok && (status.capturePending || status.readyBatches > 0)) {
                    businessStatusRetry.awaitProgress(SystemClock.elapsedRealtime())
                    scheduleBusinessTimer(true)
                    return@synchronized false
                }
                businessStatusRetry.clear()
                // Loss/quarantine counters retain historical evidence. Current epochs and durable
                // source-loss boundaries, rather than an old aggregate counter, govern continuity.
                val proof = if (status.ok)
                    com.bydcollector.collector.data.input.BusinessInputSourceProof(
                        checkNotNull(status.helperBootId), checkNotNull(status.helperGeneration),
                        CollectorHelperProtocol.STREAM_BUSINESS, status.sourceEpoch, status.frontierElapsedMs) else null
                val elapsed = proof?.frontierElapsedMs ?: SystemClock.elapsedRealtime()
                val proofDiagnostic = if (status.ok) null else org.json.JSONObject()
                    .put("operation", "callback_status").put("status", status.status)
                    .put("diagnostic", status.error ?: org.json.JSONObject.NULL).toString()
                val source = businessTimerSource.capture(elapsed)
                application.withBusinessDatabaseRead {
                    selectedStore.enqueueEvaluation(BusinessInputTimerSource(source.identity, source.bootId,
                        checkNotNull(source.generatorId), checkNotNull(source.sequence), System.currentTimeMillis(), elapsed,
                        proof, proofDiagnostic), null)
                }
                nextBusinessTimerElapsedMs = elapsed + 1_000L
                scheduleBusinessTimer(true)
                return@synchronized true
            }
            scheduleBusinessTimer(!maintenanceDrain && active && businessWorker.isRunning())
            return@synchronized false
        }
        // Actual journal progress may unblock evaluation before the reserved retry deadline.
        businessStatusRetry.clear()
        val completed = application.withBusinessDatabaseRead { selectedStore.completedBusinessInputId() }
        val oldTripCursor = trips.businessInputCursor()
        val oldEnergyCursor = synchronized(energyCoordinator) { energyCoordinator.runtimeStatus() }
        val legacyPartial = pendingPage == null && (
            oldTripCursor?.let { it.journalGeneration == generation && it.inputId > completed } == true ||
            oldEnergyCursor.lastBusinessGeneration == generation && (oldEnergyCursor.lastBusinessInputId ?: 0L) > completed)
        if (!legacyPartial) return@synchronized drainAtomicBusinessPage(selectedStore, generation, refs, pendingPage, maintenanceDrain, activation)
        // Finish an interrupted pre-batching upgrade page with its existing per-input receipts.
        var inputs = businessInputs
        var continuity = businessContinuity
        val finalUpdates = linkedMapOf<String, NormalizedSourceInput>()
        val finalContinuityUpdates = linkedMapOf<String, BusinessInputContinuity>()
        val entries = mutableListOf<BusinessPageEntry>()
        var evaluation = synchronized(energyCoordinator) { energyCoordinator.runtimeStatus() }
        for (ref in refs) {
            checkBusinessOwner()
            val delta = application.withBusinessDatabaseRead { selectedStore.loadBusinessInputDelta(ref) }
            val source = BusinessInputProjection.source(ref)
            val timestamp = BusinessInputProjection.timestamp(ref)
            val previousInputs = inputs
            val previousContinuity = continuity
            val merged = BusinessInputReducer.merge(inputs, BusinessInputProjection.incoming(delta, inputs), LivePollSource.liveBootId)
            val mergedContinuity = BusinessInputReducer.mergeContinuity(
                continuity, delta.continuityUpdates, LivePollSource.liveBootId, merged.inputs
            )
            inputs = merged.inputs
            continuity = mergedContinuity.continuity
            finalUpdates.putAll(merged.updates)
            finalContinuityUpdates.putAll(mergedContinuity.updates)
            val evaluatedElapsed = if (evaluation.lastEvaluationBootId == source.bootId)
                maxOf(source.capturedElapsedMs, evaluation.lastEvaluationElapsedMs ?: source.capturedElapsedMs)
                else source.capturedElapsedMs
            val previousFresh = BusinessInputProjection.freshInputs(previousInputs, source.bootId, evaluatedElapsed, previousContinuity)
            val fresh = BusinessInputProjection.freshInputs(inputs, source.bootId, evaluatedElapsed, continuity)
            val changedEnergy = (previousFresh.keys + fresh.keys).any { key ->
                if (key !in BusinessInputProjection.energyKeys) false else {
                    val before = previousFresh[key]?.reading?.let { it.rawValue to it.descValue }
                    val after = fresh[key]?.reading?.let { it.rawValue to it.descValue }
                    before != after
                }
            }
            val observations = BusinessInputProjection.observations(vehicleStateNormalizer, fresh)
            val readings = fresh.values.map { it.reading }
            val energyDue = BusinessInputProjection.needsEnergyCheckpoint(ref.kind, changedEnergy, merged.updates.keys, evaluation.active)
            val energyResult = if (energyDue) synchronized(energyCoordinator) {
                if (application.withBusinessDatabaseRead { selectedStore.hasDeferredEnergy() }) {
                    deferredEnergyWorker.signal()
                    error("Legacy energy receipts must drain before business input ${ref.id}")
                }
                prepareEnergyProjection()
                val receipt = EnergyTelemetryProjection.receipt(
                    source.copy(identity = "business:$generation:${ref.id}"), timestamp, readings, observations,
                    EnergyTelemetryProjection.intervalContinuity(previousInputs, previousContinuity, delta,
                        merged.updates, mergedContinuity.updates)
                ).copy(businessGeneration = generation, businessInputId = ref.id,
                    evaluationBootId = source.bootId, evaluationElapsedMs = evaluatedElapsed,
                    lateRelevantSource = changedEnergy && evaluatedElapsed > source.capturedElapsedMs)
                energyCoordinator.process(receipt).also { result ->
                    if (!result.stale) result.pendingProjection?.let(::persistEnergyProjection)
                }
            } else null
            val snapshot = energyResult?.takeUnless { it.stale }?.snapshot
            if (energyDue) evaluation = synchronized(energyCoordinator) { energyCoordinator.runtimeStatus() }
            if (ref.kind != BusinessInputKind.TIMER) {
                val changedTripContinuity = mergedContinuity.updates.keys.any { it in BusinessInputCheckpointKeys.ALL }
                val trip = if (merged.updates.isNotEmpty() || changedTripContinuity) {
                    awaitBusinessResult(tripRuntime.onBusinessInput(
                        generation, ref.id, source.identity, timestamp, readings, observations,
                        !maintenanceDrain && ref.origin == BusinessInputOrigin.LIVE, snapshot,
                        eventSourceStamp = NormalizedSourceStamp(
                            if (ref.kind == BusinessInputKind.CALLBACK || ref.kind == BusinessInputKind.CONTINUITY)
                                NormalizedSourceKind.CALLBACK else NormalizedSourceKind.POLL, source.identity,
                            source.bootId, source.generatorId, source.sequence, checkNotNull(ref.acquiredWallMs), source.capturedElapsedMs),
                        allowWhilePaused = maintenanceDrain,
                    captureCompletion = activation != BusinessTelegramQueue.OFF,
                    continuousSources = BusinessInputProjection.continuousSources(inputs, continuity, source.bootId, evaluatedElapsed)
                    ))
                } else null
                trips.ensureCommitted()
                if (trip?.closedPowerSession == true) {
                    application.historicalEnergyCandidatesChanged(historicalEnergyGeneration)
                }
                entries += BusinessPageEntry(ref.id, ref.sourceIdentity, snapshot, false, trip)
            } else entries += BusinessPageEntry(ref.id, ref.sourceIdentity, snapshot, false, null)
        }
        val legacyPage = BusinessPage(generation, LivePollSource.liveBootId, entries)
        val migrated = pageCompletions(legacyPage)
        application.withBusinessDatabaseRead {
            check(businessStore === selectedStore && selectedStore.businessInputGeneration() == generation) {
                "Main database changed before business completion"
            }
            selectedStore.completeBusinessPage(generation, refs, finalUpdates, finalContinuityUpdates, emptyList(),
                telegramWork = BusinessTelegramQueue.Work(legacyPage, migrated, activation))
        }
        migrated.forEach { trips.acknowledgeCompletion(it.sequence, it.identity) }
        requestTelegramPage()
        businessInputs = inputs
        businessContinuity = continuity
        businessProcessed.addAndGet(refs.size.toLong())
        businessOldestPageWallMs = refs.first().acquiredWallMs
        // The worker immediately drains the next page; arm a timer only after the queue is empty.
        true
    }

    private fun drainAtomicBusinessPage(selectedStore: TelemetryStore, generation: String,
        refs: List<BusinessInputRef>, pending: BusinessPage?, maintenanceDrain: Boolean, activation: String?): Boolean {
        val application = applicationContext as BydCollectorApplication
        val trips = BydCollectorApplication.trips(applicationContext)
        val deltas = application.withBusinessDatabaseRead { refs.map(selectedStore::loadBusinessInputDelta) }
        val mergeBoot = pending?.mergeBootId ?: LivePollSource.liveBootId
        val page = pending ?: awaitBusinessResult(tripRuntime.prepareBusinessPage(
            stopFinalGps = deltas.any { delta -> delta.readings.any {
                it.rawKey == "bodywork_power_level" && it.descValue?.trim()?.toIntOrNull() == 0
            } },
            allowWhilePaused = maintenanceDrain,
            beforeTransaction = {
                synchronized(energyCoordinator) {
                    if (application.withBusinessDatabaseRead { selectedStore.hasDeferredEnergy() }) {
                        deferredEnergyWorker.signal()
                        error("Legacy energy receipts must drain before a business page")
                    }
                    prepareEnergyProjection()
                }
            },
            calculate = { calculateBusinessPage(generation, mergeBoot, deltas, maintenanceDrain, activation != BusinessTelegramQueue.OFF) }
        ))
        page.requireReferences(refs)
        trips.ensureCommitted()
        val work = BusinessTelegramQueue.Work(page, pageCompletions(page), activation)
        var inputs = businessInputs
        var continuity = businessContinuity
        val updates = linkedMapOf<String, NormalizedSourceInput>()
        val continuityUpdates = linkedMapOf<String, BusinessInputContinuity>()
        deltas.forEach { delta ->
            val merged = BusinessInputReducer.merge(inputs, BusinessInputProjection.incoming(delta, inputs), mergeBoot)
            val mergedContinuity = BusinessInputReducer.mergeContinuity(continuity, delta.continuityUpdates, mergeBoot, merged.inputs)
            inputs = merged.inputs
            continuity = mergedContinuity.continuity
            updates.putAll(merged.updates)
            continuityUpdates.putAll(mergedContinuity.updates)
        }
        val observations = page.entries.flatMapIndexed { index, entry ->
            if (!entry.projectEnergy) emptyList()
            else EnergyTelemetryProjection.observations(checkNotNull(entry.energy)).map { value ->
                value.copy(acquisitionBoot = refs[index].bootId, acquisitionElapsedMs = refs[index].acquiredElapsedMs)
            }
        } + page.locationObservations
        application.withBusinessDatabaseRead {
            check(businessStore === selectedStore) { "Main businessStore replaced before business page commit" }
            selectedStore.completeBusinessPage(generation, refs, updates, continuityUpdates, observations,
                telegramWork = work, routeByAcquisition = true)
        }
        businessInputs = inputs
        businessContinuity = continuity
        finishBusinessHandoff(page)
        mainBusinessProjectionWorker.signal()
        businessProcessed.addAndGet(refs.size.toLong())
        businessOldestPageWallMs = refs.first().acquiredWallMs
        if (page.entries.any { it.trip?.closedPowerSession == true }) application.historicalEnergyCandidatesChanged(historicalEnergyGeneration)
        if (page.entries.any { it.trip?.confirmedPowerOn == true }) requestTelegramRecovery(RECOVERY_VEHICLE_ON)
        return true
    }

    private fun drainMainBusinessProjection(maintenance: Boolean = false): Boolean {
        if (!running.get() || settings.isUserShutdownRequested() || Thread.currentThread().isInterrupted) return false
        if (mainUnavailable != null || businessUnavailable != null || (!maintenance && maintenanceBlocksRuntimeStart())) return false
        val application = applicationContext as BydCollectorApplication
        return application.withDatabaseRead {
            val target = store
            val projection = businessStore.mainBusinessProjections.next(target.businessInputGeneration())
                ?: return@withDatabaseRead false
            val summary = target.applyMainBusinessProjection(projection)
            if (summary != null) publishNormalizedWrite(summary, projection.observations())
            businessStore.mainBusinessProjections.acknowledge(projection)
            true
        }
    }

    private fun calculateBusinessPage(generation: String, mergeBoot: String,
        deltas: List<BusinessInputDelta>, maintenanceDrain: Boolean, captureCompletion: Boolean): BusinessPage {
        val trips = BydCollectorApplication.trips(applicationContext)
        val buffered = BufferedEnergyStorage(trips.readEnergyRuntimeRow())
        val energy = EnergySessionCoordinator(buffered) {
            trips.loadOpenSession()?.let { EnergySessionSeed(it.tripId, it.startedAt) }
        }
        var evaluation = energy.runtimeStatus()
        var inputs = businessInputs
        var continuity = businessContinuity
        val entries = deltas.map { delta ->
            checkBusinessOwner()
            val ref = delta.ref
            val source = BusinessInputProjection.source(ref)
            val timestamp = BusinessInputProjection.timestamp(ref)
            val elapsed = if (evaluation.lastEvaluationBootId == source.bootId)
                maxOf(source.capturedElapsedMs, evaluation.lastEvaluationElapsedMs ?: source.capturedElapsedMs) else source.capturedElapsedMs
            val before = BusinessInputProjection.freshInputs(inputs, source.bootId, elapsed, continuity)
            val merged = BusinessInputReducer.merge(inputs, BusinessInputProjection.incoming(delta, inputs), mergeBoot)
            val mergedContinuity = BusinessInputReducer.mergeContinuity(continuity, delta.continuityUpdates, mergeBoot, merged.inputs)
            val intervalContinuity = EnergyTelemetryProjection.intervalContinuity(inputs, continuity, delta,
                merged.updates, mergedContinuity.updates)
            inputs = merged.inputs
            continuity = mergedContinuity.continuity
            val fresh = BusinessInputProjection.freshInputs(inputs, source.bootId, elapsed, continuity)
            val changedEnergy = (before.keys + fresh.keys).any { key -> key in BusinessInputProjection.energyKeys &&
                before[key]?.reading?.let { it.rawValue to it.descValue } != fresh[key]?.reading?.let { it.rawValue to it.descValue } }
            val readings = fresh.values.map { it.reading }
            val observations = BusinessInputProjection.observations(vehicleStateNormalizer, fresh)
            val projectEnergy = BusinessInputProjection.needsEnergyCheckpoint(ref.kind, changedEnergy, merged.updates.keys, false)
            val energyDue = projectEnergy || evaluation.active
            val result = if (energyDue) energy.process(EnergyTelemetryProjection.receipt(
                source.copy(identity = "business:$generation:${ref.id}"), timestamp, readings, observations, intervalContinuity
            ).copy(businessGeneration = generation, businessInputId = ref.id, evaluationBootId = source.bootId,
                evaluationElapsedMs = elapsed, lateRelevantSource = changedEnergy && elapsed > source.capturedElapsedMs)) else null
            val snapshot = result?.takeUnless { it.stale }?.snapshot
            val project = result?.takeUnless { it.stale }?.pendingProjection
            if (project != null) check(energy.confirmProjected(project.snapshot.snapshotId)) { "Buffered energy receipt changed" }
            if (energyDue) evaluation = energy.runtimeStatus()
            val trip = if (ref.kind != BusinessInputKind.TIMER && (merged.updates.isNotEmpty() ||
                mergedContinuity.updates.keys.any { it in BusinessInputCheckpointKeys.ALL })) {
                val future = tripRuntime.onBusinessInput(generation, ref.id, source.identity, timestamp, readings, observations,
                    !maintenanceDrain && ref.origin == BusinessInputOrigin.LIVE, snapshot,
                    NormalizedSourceStamp(if (ref.kind == BusinessInputKind.CALLBACK || ref.kind == BusinessInputKind.CONTINUITY)
                        NormalizedSourceKind.CALLBACK else NormalizedSourceKind.POLL, source.identity, source.bootId,
                        source.generatorId, source.sequence, checkNotNull(ref.acquiredWallMs), source.capturedElapsedMs),
                    allowWhilePaused = maintenanceDrain, captureCompletion = captureCompletion,
                    continuousSources = BusinessInputProjection.continuousSources(inputs, continuity, source.bootId, elapsed))
                check(future.isDone) { "Trips page calculation must stay on its owner thread" }
                awaitBusinessResult(future)
            } else null
            BusinessPageEntry(ref.id, ref.sourceIdentity, snapshot, project != null && projectEnergy, trip)
        }
        buffered.commitTo(trips)
        return BusinessPage(generation, mergeBoot, entries)
    }

    private val telegramPageQueued = AtomicBoolean()
    private val telegramPageRequested = AtomicBoolean()
    private var reconciledReceipts: Pair<TelegramCoordinator, TelemetryStore>? = null
    @Volatile private var telegramPageBackoff = 0L

    private fun requestTelegramPage() {
        val coordinator = telegramCoordinator ?: return
        if (!running.get() || businessUnavailable != null || !::businessStore.isInitialized ||
            !settings.isTelegramEnabled() || settings.isUserShutdownRequested() ||
            SystemClock.elapsedRealtime() < telegramPageBackoff) return
        telegramPageRequested.set(true)
        if (!telegramPageQueued.compareAndSet(false, true)) return
        telegramPageRequested.set(false)
        val owner = telegramWorkGeneration.get()
        var more = false
        executeTelegram("telegram_page_error", onSettled = {
            telegramPageQueued.set(false)
            if (telegramPageRequested.get() || more && owner == telegramWorkGeneration.get()) requestTelegramPage()
        }) {
            if (telegramCoordinator !== coordinator || owner != telegramWorkGeneration.get() ||
                !settings.isTelegramEnabled()) return@executeTelegram
            try {
                more = deliverBusinessPage(coordinator, owner)
                telegramPageBackoff = 0L
            } catch (capacity: com.bydcollector.collector.data.local.TelegramRecoveryCapacityException) {
                // The entire detector transaction rolled back. Leave the page intact until delivery frees space.
                telegramPageBackoff = SystemClock.elapsedRealtime() + 1_000L
                postTelegramTickSchedule(System.currentTimeMillis() + 1_000L, owner)
                postTelegramTickSchedule(coordinator.flushPending(), owner)
            } catch (error: Exception) {
                telegramPageBackoff = SystemClock.elapsedRealtime() + 5_000L
                reconciledReceipts = null
                postTelegramTickSchedule(System.currentTimeMillis() + 5_000L, owner)
                throw error
            }
        }
    }

    /** Only this serialized Telegram owner consumes the durable BUSINESS handoff. */
    private fun deliverBusinessPage(coordinator: TelegramCoordinator, owner: Long): Boolean {
        if (coordinator.historyRepairRunning) return false
        val application = applicationContext as BydCollectorApplication
        val selectedStore = businessStore
        val queue = selectedStore.businessTelegram
        fun reconcileReceipts() {
            if (reconciledReceipts == (coordinator to selectedStore)) return
            val telegram = application.telegramStoreOrNull() ?: return
            val completed = selectedStore.completedBusinessInputId()
            if (queue.hasPending()) return
            val removed = telegram.reconcileBusinessPageReceipts(selectedStore.businessInputGeneration(), completed, null)
            if (removed < 64) reconciledReceipts = coordinator to selectedStore
        }
        val work = queue.next() ?: run {
            reconcileReceipts()
            return false
        }
        val page = work.page
        val generation = page.generation
        val mergeBoot = page.mergeBootId
        val deltas = application.withBusinessDatabaseRead {
            check(selectedStore.businessInputGeneration() == generation)
            val refs = selectedStore.businessInputEventHistory(page.entries.first().inputId - 1, page.entries.size)
            page.requireReferences(refs)
            refs.map(selectedStore::loadBusinessInputDelta)
        }
        fun checkHistoryOwner() {
            checkBusinessOwner()
            check(owner == telegramWorkGeneration.get() && telegramCoordinator === coordinator &&
                businessStore === selectedStore && settings.isTelegramEnabled()) { "Telegram history owner changed" }
        }
        checkHistoryOwner()
        val ready = coordinator.recoverInitialHistory(page, owner, archiveStorageExecutor,
            wake = { mainHandler.post { requestTelegramPage() } },
            checkpoint = { onId ->
                checkHistoryOwner()
                application.withBusinessDatabaseRead {
                    check(selectedStore.businessInputGeneration() == generation) { "Telegram history generation changed" }
                    selectedStore.telegramReplaySeedBefore(onId, page.entries.first().inputId)
                }
            }
        ) { boot, throughElapsed, afterId ->
            val frontier = page.entries.first().inputId - 1
            sequence {
                var after = afterId
                while (after < frontier) {
                    checkHistoryOwner()
                    val history = application.withBusinessDatabaseRead {
                        check(businessStore === selectedStore && selectedStore.businessInputGeneration() == generation) {
                            "Main businessStore changed during Telegram history recovery"
                        }
                        selectedStore.telegramHistory(boot, throughElapsed, after, frontier)
                            .map(selectedStore::loadBusinessInputDelta)
                    }
                    if (history.isEmpty()) break
                    history.forEach { yield(it) }
                    after = history.last().ref.id
                }
            }
        }
        if (!ready) return false
        val completions = work.completions
        val accepted = mutableSetOf<Long>()
        fun completeThrough(watermark: Long) {
            if (!settings.isTelegramEnabled()) return
            completions.filter { it.sequence <= watermark && accepted.add(it.sequence) }.forEach { intent ->
                coordinator.acceptTripCompletion(intent, intent.lastLocation?.let(::telegramLocationSnapshot))
                    ?.let(coordinator::deliverPreparedPowerOff)
            }
        }
        val deadline = coordinator.processBusinessPage(page.key, checkNotNull(work.activation)) {
            deltas.zip(page.entries).forEach { (delta, entry) ->
                checkBusinessOwner()
                check(owner == telegramWorkGeneration.get() && telegramCoordinator === coordinator &&
                    settings.isTelegramEnabled()) { "Telegram page ownership changed" }
                val ref = delta.ref
                val source = BusinessInputProjection.source(ref)
                if (ref.kind == BusinessInputKind.TIMER) {
                    if (coordinator.detectorDeadlineAtMs?.let { it <= checkNotNull(ref.acquiredWallMs) } == true)
                        coordinator.evaluateDetectors(checkNotNull(ref.acquiredWallMs), source.bootId, source.capturedElapsedMs, entry.energy)
                } else {
                    entry.trip?.let { completeThrough(it.priorCompletionWatermark) }
                    coordinator.onSourcePoll(ref.pollId ?: 0L, BusinessInputProjection.timestamp(ref), source,
                        delta.readings, if (ref.origin == BusinessInputOrigin.REPLAY) PollOrigin.REPLAY else PollOrigin.LIVE,
                        mergeBoot, entry.energy, continuityUpdates = delta.continuityUpdates, requireCommit = true,
                        startedPowerSessionId = entry.trip?.takeIf { it.confirmedPowerOn }?.powerSessionId) { leg ->
                        entry.trip?.powerSessionId?.let { coordinator.bindTripDiagnosticParent(leg, it) }
                    }
                    entry.trip?.let { completeThrough(it.completionWatermark) }
                }
            }
        }
        // Receipt is in the detector/outbox transaction. Never release it before this ACK.
        check(coordinator.hasBusinessPageReceipt(page.key))
        queue.acknowledge(page.key)
        coordinator.releaseBusinessPageReceipt(page.key)
        postTelegramTickSchedule(deadline, owner)
        if (queue.hasPending()) return true
        reconcileReceipts()
        businessWorker.signal()
        return false
    }

    private fun pageCompletions(page: BusinessPage): List<com.bydcollector.collector.data.trips.TripCompletionIntent> {
        val through = page.entries.maxOf { it.trip?.completionWatermark ?: 0L }
        return if (through == 0L) emptyList()
        else BydCollectorApplication.trips(applicationContext).pendingCompletions(through, 1000)
    }

    private fun finishBusinessHandoff(page: BusinessPage) {
        val trips = BydCollectorApplication.trips(applicationContext)
        val completions = pageCompletions(page)
        val queue = businessStore.businessTelegram
        if (!queue.owns(page.key)) {
            // A pre-upgrade handoff can lack any durable evidence that Telegram was enabled.
            queue.retainLegacy(BusinessTelegramQueue.Work(page, completions, null))
            recordStartupEvent("business_page_recovery", "retained_unconfirmed page=${page.key}")
        }
        trips.acknowledgeBusinessPage(page.key, completions)
        requestTelegramPage()
    }

    private fun checkBusinessOwner() {
        if (!running.get() || settings.isUserShutdownRequested() || Thread.currentThread().isInterrupted)
            throw InterruptedException("Business input owner stopped")
    }

    private fun <T> awaitBusinessResult(future: CompletableFuture<T>): T = try {
        // No Main maintenance read lease is held while another owner commits its database.
        future.get()
    } catch (error: ExecutionException) {
        throw (error.cause ?: error)
    }

    private fun scheduleBusinessTimer(active: Boolean) {
        if (!active) {
            businessStatusRetry.clear()
            businessTimerScheduled.set(false)
            mainHandler.removeCallbacks(businessTimerTask)
        } else if (businessTimerScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(businessTimerTask,
                businessStatusRetry.delayMs(nextBusinessTimerElapsedMs, SystemClock.elapsedRealtime()))
        }
    }

    private fun prepareEnergyProjection() {
        if (!energyHydrated) {
            energyCoordinator.stageCurrentProjection()
            energyHydrated = true
        }
        energyCoordinator.pendingProjection()?.let(::persistEnergyProjection)
    }

    private fun persistEnergyProjection(pending: com.bydcollector.collector.data.energy.EnergyPendingProjection) {
        persistLocationObservations(EnergyTelemetryProjection.observations(pending.snapshot).map {
            it.copy(acquisitionBoot = pending.snapshot.sourceBootId, acquisitionElapsedMs = pending.snapshot.sourceElapsedMs)
        })
        check(energyCoordinator.confirmProjected(pending.snapshot.snapshotId)) { "Energy projection receipt changed" }
    }

    private fun drainDeferredEnergy(): Boolean {
        return synchronized(businessDrainLock) { drainDeferredEnergyLocked() }
    }

    private fun drainDeferredEnergyLocked(): Boolean {
        if (!running.get() || !::tripRuntime.isInitialized) return false
        if (BydCollectorApplication.trips(applicationContext).pendingBusinessPage() != null) return false
        var waitingForRetry = false
        val hasMore = synchronized(energyCoordinator) {
            val pending = (applicationContext as BydCollectorApplication).withBusinessDatabaseRead {
                businessStore.oldestDeferredEnergy(System.currentTimeMillis())
            }
            if (pending == null) {
                val hasPending = (applicationContext as BydCollectorApplication).withBusinessDatabaseRead { businessStore.hasDeferredEnergy() }
                waitingForRetry = hasPending
                return@synchronized hasPending
            }
            try {
                prepareEnergyProjection()
                val result = energyCoordinator.process(pending.receipt)
                if (!result.stale) result.pendingProjection?.let(::persistEnergyProjection)
                (applicationContext as BydCollectorApplication).withBusinessDatabaseRead { businessStore.completeDeferredEnergy(pending.id) }
            } catch (error: Exception) {
                if (error is InterruptedException) throw error
                (applicationContext as BydCollectorApplication).withBusinessDatabaseRead {
                    businessStore.deferEnergyRetry(pending.id, pending.retryCount, error, System.currentTimeMillis())
                }
                businessStore.recordEvent("energy_deferred_retry", "Deferred energy projection will retry", error.diagnosticDetail())
            }
            true
        }
        // Waiting for a durable head must not block live collection enqueuing behind it.
        if (waitingForRetry) Thread.sleep(1_000L)
        return hasMore
    }

    private fun createTripRuntimeCoordinator(): TripRuntimeCoordinator {
        return TripRuntimeCoordinator(
            context = applicationContext,
            tripStore = BydCollectorApplication.trips(applicationContext),
            historyEnabled = settings::isTripHistoryEnabled,
            locationCaptureEnabled = {
                settings.isTripHistoryEnabled() ||
                    settings.isTelegramSendLocationEnabled() ||
                    settings.mqttEnabledCategories().contains("location") ||
                    settings.effectiveInfluxCategories().contains("location")
            },
            persistLocation = ::persistLocationObservations,
            completionEnabled = settings::isTelegramEnabled,
            onCompletionReady = { watermark ->
                (applicationContext as BydCollectorApplication)
                    .historicalEnergyCandidatesChanged(historicalEnergyGeneration)
                executeTelegram("telegram_power_off_error", onSuccess = ::postTelegramTickSchedule) {
                    telegramCoordinator?.let { drainTripCompletions(it, watermark) }
                }
            },
            recordEvent = businessStore::recordEvent,
            onConfirmedPowerOn = { requestTelegramRecovery(RECOVERY_VEHICLE_ON) }
        )
    }

    private fun persistLocationObservations(observations: List<NormalizedObservation>) {
        businessStore.applyBusinessObservations(observations, null)
        mainBusinessProjectionWorker.signal()
    }

    private fun drainTripCompletions(coordinator: TelegramCoordinator, watermark: Long): Long? {
        if (!settings.isTelegramEnabled()) return null
        val trips = BydCollectorApplication.trips(applicationContext)
        if (trips.pendingBusinessPage() != null || businessStore.businessTelegram.hasPending()) return null
        trips.ensureCommitted()
        var deadline: Long? = null
        com.bydcollector.collector.telegram.handoffTripCompletions(
            frontier = watermark,
            pending = { trips.pendingCompletions(watermark) },
            accept = { intent -> coordinator.acceptTripCompletion(intent, intent.lastLocation?.let(::telegramLocationSnapshot)) },
            acknowledge = { intent ->
                trips.acknowledgeCompletion(intent.sequence, intent.identity).also { trips.ensureCommitted() }
            },
            afterAck = { preparation ->
                if (preparation != null) deadline = coordinator.deliverPreparedPowerOff(preparation)
            }
        )
        return deadline
    }

    private fun reconcileDebugRuntime() {
        if (maintenanceBlocksRuntimeStart(debugRuntime = true)) return
        if (!settings.runtimeDemand().debug) {
            stopIfNoActiveRuntime()
            return
        }
        settings.setDebugPollingEnabled(true)
        ensureForegroundForChannel("All data collection running")
        startDebugIfNeeded(DEBUG_REASON_AUTOSTART)
        CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store)
    }

    private fun reconcilePersistedRuntime(
        reconcileKeepAliveState: Boolean = false,
        forceKeepAliveStatusCheck: Boolean = false,
        resetCollectionToAutoStartDemand: Boolean = false
    ) {
        reconcileApn3()
        val demand = settings.runtimeDemand()
        // AutoStart plus same-boot work explicitly retained when the task was removed.
        if (resetCollectionToAutoStartDemand) {
            settings.setPollingEnabled(demand.main)
            settings.setDebugPollingEnabled(demand.debug)
            configureDesiredStreams()
        }
        demand.recoveryActions().forEach { recoveryAction ->
            when (recoveryAction) {
                RuntimeRecoveryAction.BUSINESS -> reconcileBusinessRuntime()
                RuntimeRecoveryAction.MAIN -> reconcileCollection(
                    forceKeepAliveStatusCheck = forceKeepAliveStatusCheck
                )
                RuntimeRecoveryAction.DEBUG -> reconcileDebugRuntime()
                RuntimeRecoveryAction.MQTT -> startMqttExport(clearManualStop = false)
                RuntimeRecoveryAction.INFLUX -> startInfluxExport(clearManualStop = false)
                RuntimeRecoveryAction.TELEGRAM -> reconcileTelegramRuntime(unblockBlocked = true)
                RuntimeRecoveryAction.KEEP_ALIVE -> reconcileKeepAliveOnly(forceKeepAliveStatusCheck)
            }
        }
        if (!demand.telegram && telegramDeliveryRuntime.hasInFlightDelivery) {
            reconcileTelegramRuntime()
        }
        if (reconcileKeepAliveState && !demand.main && !demand.keepAlive) {
            reconcileKeepAliveOnly(forceKeepAliveStatusCheck)
        } else if (!demand.any) {
            stopIfNoActiveRuntime()
        }
    }

    private fun reconcileMqttAutoStart() {
        if (!settings.runtimeDemand().mqtt) {
            if (!mqttRuntimeActive.get() && !mqttConnection.stopping) mqttConnection.release()
            stopIfNoActiveRuntime()
            return
        }
        startMqttExport(clearManualStop = false)
        CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store)
    }

    private fun queueRuntimeHealthCheck(forceKeepAlive: Boolean) {
        requireRuntimeOwner()
        runtimeHealthForceKeepAlive = runtimeHealthForceKeepAlive || forceKeepAlive
        if (runtimeHealthCheckQueued) return
        runtimeHealthCheckQueued = true
        mainHandler.post {
            runtimeHealthCheckQueued = false
            val force = runtimeHealthForceKeepAlive
            runtimeHealthForceKeepAlive = false
            if (!running.get() || serviceDestroyed.get() || settings.isUserShutdownRequested() ||
                maintenanceBlocksRuntimeStart()) return@post
            reopenFailedStores()
            checkBusinessRepair()
            val demand = settings.runtimeDemand()
            reconcileTelegramCommands()
            val repaired = mutableListOf<String>()
            fun repair(channel: String, needed: Boolean, action: () -> Unit) {
                if (!needed) return
                try { action(); repaired += channel } catch (error: Exception) {
                    try {
                        store.recordEvent("runtime_health_repair_error", "Runtime recovery failed",
                            error.diagnosticDetail("channel=$channel"))
                    } catch (loggingError: Exception) {
                        error.addSuppressed(loggingError)
                        android.util.Log.e("CollectorService", "Runtime recovery failed: $channel", error)
                    }
                }
            }
            repair("main_business_projection", mainUnavailable == null && businessUnavailable == null &&
                !mainBusinessProjectionWorker.isRunning()) { check(mainBusinessProjectionWorker.start()) }
            repair("kpi", kpiWorker?.isAlive != true) { startKpiWorker() }
            repair("business", demand.business) { reconcileBusinessRuntime() }
            if (demand.main && !mainStartInProgress.get() && !mainStartRetryScheduled) {
                if (poller.isRunning()) {
                    repair("main_normalizer", !callbackNormalizer.isRunning()) { check(callbackNormalizer.start()) { "Main normalizer still stopping" } }
                    repair("main_callback", !mainCallbackIntake.isRunning()) { check(mainCallbackIntake.start()) { "Main callback worker still stopping" } }
                } else repair("main", true) { startMainIfNeeded() }
            }
            if (demand.debug && !debugStartInProgress.get() && !debugStartRetryScheduled) {
                if (isDebugPollerRunning()) {
                    repair("secondary_callback", !secondaryCallbackIntake.isRunning()) { check(secondaryCallbackIntake.start()) { "Secondary callback worker still stopping" } }
                } else repair("secondary", true) { startDebugIfNeeded(DEBUG_REASON_AUTOSTART) }
            }
            repair("mqtt", demand.mqtt && !mqttConnection.stopping && !mqttOfflineQueued.get() && !mqttRetryScheduled &&
                (!mqttRuntimeActive.get() || mqttTerminalError || synchronized(mqttExecutorLock) { mqttExecutor.isShutdown })) {
                startMqttExport(clearManualStop = false)
            }
            repair("influx", demand.influx && !influxConnection.stopping && !influxRetryScheduled &&
                !influxRequestQueued.get() && influxWorkInFlight.get() == 0 &&
                (!influxConnection.owned || !influxCoordinator.sessionFrozen || influxTerminalError)) {
                startInfluxExport(clearManualStop = false)
            }
            repair("telegram", demand.telegram && !telegramStorageRecoveryInFlight.get() &&
                (telegramCoordinator == null || !telegramDeliveryRuntime.isAttachedTo(this))) {
                if (telegramCoordinator != null) telegramCoordinator = createTelegramCoordinator()
                reconcileTelegramRuntime()
            }
            if (telegramDeliveryRuntime.hasPendingResult) telegramDeliveryRuntime.retryPendingResult()
            // This supervisor checks its own daemon/config cache; one periodic health signal remains.
            if (demand.keepAlive || settings.hasPendingWifiPolicy() || force) {
                val keepAliveConfig = settings.keepAliveConfig()
                keepAliveSupervisor.reconcile(keepAliveConfig, forceStatusCheck = force && keepAliveConfig.anyEnabled)
            }
            if (repaired.isNotEmpty()) {
                configureDesiredStreams()
                reconcilePersistedHelperStateAsync()
                publishDashboardRuntimeFlags()
            }
            store.recordEvent("runtime_health_checked", "Runtime recovery check completed",
                "recovery_requested=${repaired.joinToString(",").ifEmpty { "none" }} force_keepalive=$force")
            CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store)
        }
    }

    private fun reconcileInfluxAutoStart() {
        if (!settings.runtimeDemand().influx) {
            if (influxWorkInFlight.get() == 0 && !settings.isInfluxEnabled() && !influxConnection.stopping) influxConnection.release()
            stopIfNoActiveRuntime()
            return
        }
        startInfluxExport(clearManualStop = false)
        CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store)
    }

    private fun reconcileCollection(
        debugStartReason: String = DEBUG_REASON_AUTOSTART,
        forceKeepAliveStatusCheck: Boolean = false
    ) {
        if (maintenanceBlocksRuntimeStart()) {
            if (!maintenanceBlocksRuntimeStart(debugRuntime = true) &&
                settings.isDebugPollingEnabled() && !settings.isDebugManuallyStopped()
            ) startDebugIfNeeded(debugStartReason)
            return
        }
        try {
            configureDesiredStreams()
            val mainEnabled = settings.isPollingEnabled()
            val debugEnabled = settings.isDebugPollingEnabled()
            val mainAllowed = mainEnabled && !settings.isMainManuallyStopped()
            val debugAllowed = debugEnabled && !settings.isDebugManuallyStopped()
            val keepAliveConfig = settings.keepAliveConfig()
            val keepAliveEnabled = keepAliveConfig.anyEnabled
            val telegramEnabled = settings.isTelegramEnabled()
            val telegramRuntimeNeeded = telegramEnabled || telegramDeliveryRuntime.hasInFlightDelivery
            val runtimeDemand = settings.runtimeDemand()
            //stops the foreground service only after keep-alive settings have been mirrored to the shell delegate
            if (!mainAllowed && !debugAllowed && !runtimeDemand.any && !telegramRuntimeNeeded && kpiWorker?.isAlive != true) {
                store.recordEvent("service_start_skipped", "No runtime channel is enabled")
                stopMain("polling_disabled")
                stopDebug("debug_disabled")
                stopAfterKeepAliveReconcile(keepAliveConfig)
                return
            }
            val initialNotificationText = notificationText(mainAllowed, debugAllowed, keepAliveEnabled, telegramEnabled)
            lastNotificationText = initialNotificationText
            startForeground(NOTIFICATION_ID, buildNotification(initialNotificationText))
            if (mainAllowed || debugAllowed || runtimeDemand.any || telegramRuntimeNeeded) acquireWakeLock()
            //keeps network/bluetooth policy independent from whether telemetry polling itself is active
            keepAliveSupervisor.reconcile(
                keepAliveConfig,
                forceStatusCheck = forceKeepAliveStatusCheck && keepAliveEnabled
            )

            if (mainAllowed) {
                try {
                    startMainIfNeeded()
                } catch (error: RuntimeException) {
                    handleMainStartFailure(error)
                }
            } else {
                stopMain("polling_disabled")
            }

            if (debugAllowed) {
                startDebugIfNeeded(debugStartReason)
            } else {
                stopDebug("debug_disabled")
            }

            if (runtimeDemand.mqtt) startMqttExport(clearManualStop = false)
            if (runtimeDemand.influx) startInfluxExport(clearManualStop = false)
            if (telegramRuntimeNeeded) reconcileTelegramRuntime()

            CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store)
        } catch (error: RuntimeException) {
            handleStartFailure(error)
        }
    }

    private fun reconcileApn3() {
        com.bydcollector.collector.apn3.Apn3Client.configure(this, applicationContext,
            if (settings.isApn3Enabled() && !settings.isUserShutdownRequested()) settings.apn3Request() else null) {
            postTelegramNetworkRecoveryHint(telegramWorkGeneration.get(), telegramNetworkRecoveryRevision.incrementAndGet())
        }
    }

    private fun reconcileKeepAliveOnly(forceKeepAliveStatusCheck: Boolean = false) {
        reconcileApn3()
        try {
            val keepAliveConfig = settings.keepAliveConfig()
            val keepAliveEnabled = keepAliveConfig.anyEnabled
            val mainRunning = poller.isRunning()
            val debugRunning = isDebugPollerRunning()
            //allows the service to exist solely for keep-alive toggles when collection is intentionally stopped
            if (!mainRunning && !debugRunning && !keepAliveEnabled) {
                store.recordEvent("keep_alive_reconcile_stopped", "Keep-alive disabled and no active collector runtime")
                stopAfterKeepAliveReconcile(keepAliveConfig)
                return
            }

            val notification = notificationText(mainRunning, debugRunning, keepAliveEnabled, settings.isTelegramEnabled())
            lastNotificationText = notification
            startForeground(NOTIFICATION_ID, buildNotification(notification))
            acquireWakeLock()
            keepAliveSupervisor.reconcile(
                keepAliveConfig,
                forceStatusCheck = forceKeepAliveStatusCheck && keepAliveEnabled
            )
            CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store)
        } catch (error: RuntimeException) {
            handleStartFailure(error)
        }
    }

    private fun stopAfterKeepAliveReconcile(keepAliveConfig: KeepAliveConfig) {
        val generation = keepAliveStopGeneration.incrementAndGet()
        val stoppingText = "Stopping keep-alive"
        lastNotificationText = stoppingText
        runCatching { startForeground(NOTIFICATION_ID, buildNotification(stoppingText)) }
        keepAliveSupervisor.reconcileThen(keepAliveConfig) { reconciled ->
            mainHandler.post {
                if (generation != keepAliveStopGeneration.get()) return@post
                if (!settings.isUserShutdownRequested() && settings.keepAliveConfig().anyEnabled) {
                    CollectorAutoStart.cancelKeepAliveStopRetry(applicationContext)
                    reconcilePersistedRuntime(
                        reconcileKeepAliveState = true,
                        forceKeepAliveStatusCheck = true
                    )
                    return@post
                }
                if (reconciled) {
                    CollectorAutoStart.cancelKeepAliveStopRetry(applicationContext)
                    if (settings.isUserShutdownRequested()) {
                        lastNotificationText = null
                    } else {
                        reconcilePersistedRuntime(forceKeepAliveStatusCheck = true)
                        restoreNotificationAfterKeepAliveStop()
                    }
                    stopIfNoActiveRuntime()
                } else {
                    finishKeepAliveStopAfterFailure(retryAttempt = 0, "keep_alive_stop_deferred")
                }
            }
        }
    }

    /** Drain the retired Main producer before admitting any new Main recording. */
    private inline fun replaySession(target: TelemetryStore, type: String, action: (Long) -> Unit) {
        val id = target.openSession(sessionType = type)
        var failure: Throwable? = null
        try { action(id) } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            try { target.endSession(id, "legacy_business_transfer") } catch (end: Throwable) {
                failure?.addSuppressed(end) ?: throw end
            }
        }
    }

    private fun transferLegacyBusinessTail(): Unit = synchronized(legacyTransferLock) {
        if (businessLegacyReady) return@synchronized
        check(mainUnavailable == null) { "Main is unavailable for legacy transfer" }
        (applicationContext as BydCollectorApplication).withDatabaseRead {
            check(!maintenanceBlocksRuntimeStart()) { "Legacy transfer waits for archive" }
            check(DirectStreamController.ensureReady(CollectorHelperProtocol.STREAM_MAIN)) { "Cannot claim retired Main tail" }
            val legacy = DirectVehicleHelperClient(retiredCallbackReplay = true)
            val drain = CallbackBatchDrainCoordinator(
                download = { legacy.drainCallbackBatch(CollectorHelperProtocol.STREAM_MAIN) },
                importBatch = { batch, digest, delivery ->
                    val mainResult = store.importCallbackBatch(batch, digest, delivery)
                    check(mainResult is com.bydcollector.collector.data.callback.CallbackImportResult.Committed) {
                        "Legacy Main raw import failed: $mainResult"
                    }
                    businessStore.importCallbackBatch(batch, digest, delivery).also {
                        check(it is com.bydcollector.collector.data.callback.CallbackImportResult.Committed) {
                            "Legacy BUSINESS raw import failed: $it"
                        }
                    }
                },
                acknowledge = { legacy.acknowledgeCallbackSpool(CollectorHelperProtocol.STREAM_MAIN, it) },
                quarantine = { descriptor, reason -> legacy.quarantineCallbackSpool(CollectorHelperProtocol.STREAM_MAIN, descriptor, reason) }
            )
            while (true) {
                checkBusinessOwner()
                val result = drain.drain(4)
                check(result.blockedReason == null) { "Legacy callback transfer: ${result.blockedReason}" }
                if (result.drained) break
            }
            val pendingLegacy = legacy.pendingWorkerSamples(1)
            check(pendingLegacy.ok) { "Legacy GET transfer: status=${pendingLegacy.status} ${pendingLegacy.error}" }
            if (pendingLegacy.samples.isNotEmpty()) {
                val catalog = store.getActiveCatalogParameters().associateBy { it.key }
                replaySession(store, "main_legacy_replay") { mainSession ->
                    replaySession(businessStore, "business_legacy_replay") { replaySession ->
                        TelemetryWorkerReplayCoordinator(
                            store = businessStore,
                                mirrorBeforeAck = { identity, input, source, parameters ->
                                    val imported = store.insertWorkerPoll(mainSession, identity, input,
                                        parameters.map { catalog.getValue(it.key) })
                                    if (input.readings.isNotEmpty()) store.applySourcePollNormalization(
                                        imported.pollId, input.timestamp, source, input.readings, vehicleStateNormalizer)
                                },
                            ensureHelper = { null },
                            pendingSamples = legacy::pendingWorkerSamples,
                            acknowledgeSample = legacy::acknowledgeWorkerSample,
                            successfulPollObserver = object : SuccessfulPollObserver {
                                override fun onSuccessfulPoll(sessionId: Long, pollId: Long, timestamp: String,
                                    readings: List<PollReading>, origin: PollOrigin) = Unit
                                override fun onSourcePoll(sessionId: Long, pollId: Long, timestamp: String,
                                    readings: List<PollReading>, origin: PollOrigin,
                                    source: com.bydcollector.collector.data.polling.PollSampleSource) {
                                    businessStore.applySourcePollNormalization(pollId, timestamp, source, readings, vehicleStateNormalizer)
                                }
                            },
                            isActive = { running.get() && !settings.isUserShutdownRequested() && !Thread.currentThread().isInterrupted }
                        ).drainFencedTail(replaySession) { checkBusinessOwner() }
                    }
                }
            }
            BusinessRuntimeStorage.completeLegacyReplay(businessStore)
            refreshMainHandoff(businessStore)
        }
        businessLegacyReady = true
        businessNormalizer.signal()
        businessWorker.signal()
        businessStore.recordEvent("business_legacy_replay_complete", "Retired Main inputs transferred", "stream=4; original Main database retained")
        mainHandler.post {
            if (running.get() && !settings.isUserShutdownRequested()) {
                configureDesiredStreams()
                if (settings.isPollingEnabled() && !settings.isMainManuallyStopped()) startMainIfNeeded()
            }
        }
        Unit
    }

    private fun reconcileBusinessRuntime() {
        requireRuntimeOwner()
        if (!::businessIntake.isInitialized || settings.isUserShutdownRequested() || businessUnavailable != null) return
        if (nextBusinessCleanupElapsedMs == 0L) scheduleBusinessRetention()
        if (mainUnavailable == null && !maintenanceBlocksRuntimeStart() && !mainBusinessProjectionWorker.isRunning())
            mainBusinessProjectionWorker.start()
        configureDesiredStreams()
        if (settings.runtimeDemand().business) {
            ensureForegroundForChannel("Vehicle information active")
            if (!businessIntake.isRunning()) businessSpoolOpening.compareAndSet(null, BusinessSpoolOpening())
            if (::tripRuntime.isInitialized) tripRuntime.resume()
            if (!businessNormalizer.isRunning()) check(businessNormalizer.start()) { "Business normalizer is stopping" }
            // Saved inputs can drain offline; only the retired producer's ordering barrier gates them.
            if (::tripRuntime.isInitialized && businessLegacyReady && !businessWorker.isRunning())
                check(businessWorker.start()) { "Business consumer is stopping" }
            if (!businessIntake.isRunning()) check(businessIntake.start()) { "Business intake is stopping" }
        } else {
            businessIntake.stopAndJoin(0L)
            businessNormalizer.stopAndJoin(0L)
            businessWorker.stopAndJoin(0L)
            scheduleBusinessTimer(false)
            DirectStreamController.releaseLease(CollectorHelperProtocol.STREAM_BUSINESS)
        }
    }

    private fun configureDesiredStreams() {
        val userShutdown = settings.isUserShutdownRequested()
        DirectStreamController.configureDesired(
            main = !userShutdown && mainUnavailable == null && settings.isPollingEnabled() && !settings.isMainManuallyStopped() &&
                mainOwnerReady,
            secondary = !userShutdown && settings.isDebugPollingEnabled() && !settings.isDebugManuallyStopped(),
            mainAutonomous = !userShutdown && mainUnavailable == null && settings.isAutoStartEnabled() && !settings.isMainManuallyStopped() &&
                mainOwnerReady,
            secondaryAutonomous = !userShutdown && settings.isDebugAutoStartEnabled() && !settings.isDebugManuallyStopped(),
            business = !userShutdown && (settings.isTripHistoryEnabled() || settings.isTelegramEnabled())
        )
    }

    private fun reconcilePersistedHelperStateAsync() {
        if (settings.isUserShutdownRequested()) return
        helperReconcileRequested.set(true)
        if (!helperReconcileQueued.compareAndSet(false, true)) return
        try {
            debugStartExecutor.execute {
                try {
                    while (helperReconcileRequested.getAndSet(false)) {
                        if (settings.isUserShutdownRequested()) return@execute
                        val helper = DirectVehicleHelperClient()
                        if (helper.isAlive()) DirectStreamController.ensureReady()
                    }
                } catch (error: InterruptedException) {
                    store.recordEvent("direct_stream_reconcile_cancelled", "Direct stream reconciliation cancelled", error.diagnosticDetail())
                } catch (error: Exception) {
                    store.recordEvent("direct_stream_reconcile_failed",
                        "Persisted direct stream state could not be reconciled", error.diagnosticDetail())
                } finally {
                    helperReconcileQueued.set(false)
                    if (helperReconcileRequested.get()) reconcilePersistedHelperStateAsync()
                }
            }
        } catch (_: RejectedExecutionException) {
            helperReconcileQueued.set(false)
            // Service teardown owns executor rejection; helper fallback retains desired collection.
        }
    }

    private fun reconcileKeepAliveStopRetry(retryAttempt: Int) {
        val keepAliveEnabled = settings.keepAliveConfig().anyEnabled
        if (!settings.isUserShutdownRequested() && keepAliveEnabled) {
            CollectorAutoStart.cancelKeepAliveStopRetry(applicationContext)
            reconcilePersistedRuntime(
                reconcileKeepAliveState = true,
                forceKeepAliveStatusCheck = true
            )
            return
        }

        val generation = keepAliveStopGeneration.incrementAndGet()
        if (!hasRuntimeOwner()) {
            lastNotificationText = "Stopping keep-alive"
            runCatching { startForeground(NOTIFICATION_ID, buildNotification(lastNotificationText!!)) }
            acquireWakeLock()
        }
        keepAliveSupervisor.reconcileThen(KeepAliveConfig(false, false, false, false)) { reconciled ->
            mainHandler.post {
                if (generation != keepAliveStopGeneration.get()) return@post
                if (!settings.isUserShutdownRequested() && settings.keepAliveConfig().anyEnabled) {
                    CollectorAutoStart.cancelKeepAliveStopRetry(applicationContext)
                    reconcilePersistedRuntime(
                        reconcileKeepAliveState = true,
                        forceKeepAliveStatusCheck = true
                    )
                    return@post
                }
                if (reconciled) {
                    CollectorAutoStart.cancelKeepAliveStopRetry(applicationContext)
                    if (settings.isUserShutdownRequested()) {
                        // Explicit Shutdown coordinator owns final teardown and UI handoff.
                        return@post
                    } else {
                        reconcilePersistedRuntime(forceKeepAliveStatusCheck = true)
                        restoreNotificationAfterKeepAliveStop()
                        stopIfNoActiveRuntime()
                    }
                } else {
                    finishKeepAliveStopAfterFailure(retryAttempt, "keep_alive_stop_retry_failed")
                }
            }
        }
    }

    private fun finishKeepAliveStopAfterFailure(retryAttempt: Int, category: String) {
        runCatching {
            store.recordEvent(
                category,
                "Keep-alive shutdown was not confirmed",
                "attempt=$retryAttempt"
            )
        }
        if (settings.isUserShutdownRequested()) {
            CollectorAutoStart.cancelKeepAliveStopRetry(applicationContext)
            return
        }
        runCatching {
            CollectorAutoStart.scheduleKeepAliveStopRetry(applicationContext, store, retryAttempt)
        }
        if (hasRuntimeOwner()) {
            reconcilePersistedRuntime(forceKeepAliveStatusCheck = true)
            restoreNotificationAfterKeepAliveStop()
            return
        }
        lastNotificationText = null
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun startMainIfNeeded() {
        if (mainUnavailable != null || businessUnavailable != null && !mainOwnerReady) {
            setMainRuntime(RuntimeActionStatus.ERROR)
            return
        }
        if (!mainOwnerReady) {
            if (settings.runtimeDemand().business) reconcileBusinessRuntime()
            else if (legacyStartPending.compareAndSet(false, true)) startupExecutor.execute {
                try {
                    checkBusinessOwner()
                    DirectTelemetryClient(applicationContext, helper = DirectVehicleHelperClient(),
                        expectedOwnerMode = DirectHelperOwnerMode.APP_GAP_SPOOL,
                        ensureStreamReady = { DirectStreamController.ensureReady(CollectorHelperProtocol.STREAM_MAIN) })
                        .ensureHelperReady()?.let { error("${it.category}: ${it.message}") }
                    transferLegacyBusinessTail()
                } catch (e: Exception) {
                    store.recordEvent("legacy_transfer_pending", "Legacy Main transfer pending", e.diagnosticDetail())
                    mainHandler.post { if (running.get() && !businessLegacyReady) setMainRuntime(RuntimeActionStatus.ERROR) }
                } finally { legacyStartPending.set(false) }
            }
            return
        }
        if (settings.isUserShutdownRequested()) return
        if (maintenanceBlocksRuntimeStart()) return
        if (poller.isStopping() || mainCallbackIntake.isStopping() || callbackNormalizer.isStopping() || mainBusinessProjectionWorker.isStopping()) {
            setMainRuntime(RuntimeActionStatus.STARTING)
            if (!mainStartRetryScheduled) {
                mainStartRetryScheduled = true
                mainHandler.postDelayed(mainStartRetryTask, 250L)
            }
            return
        }
        if (poller.isRunning()) {
            mainPollingRunning.set(true)
            setMainRuntime(RuntimeActionStatus.RUNNING)
            publishDashboardRuntimeFlags()
            return
        }
        if (!mainStartInProgress.compareAndSet(false, true)) return
        val startGeneration = mainStartGeneration.get()
        setMainRuntime(RuntimeActionStatus.STARTING)
        val ownerMode = DirectHelperOwnerMode.APP_GAP_SPOOL
        if (mainPollerOwnerMode != ownerMode) poller = createTelemetryPoller(ownerMode)
        startupExecutor.execute {
            try {
                (applicationContext as BydCollectorApplication).withDatabaseRead {
                    if (!mainStartStillCurrent(startGeneration)) return@withDatabaseRead
                    val startingStore = store
                    val opened = startupPhase("main_session_open") { startingStore.openSession() }
                    val openedProjectionGeneration = startingStore.businessInputGeneration()
                    var accepted = false
                    try {
                        if (!mainStartStillCurrent(startGeneration)) return@withDatabaseRead
                        runCatching {
                            startupPhase("ec_import") { startingStore.importEcDatabaseAtSessionStart(opened) }
                        }.onFailure { error ->
                            startingStore.recordEvent("ec_import_error", "EC_database.db import failed before polling", error.diagnosticDetail())
                        }
                        runOnRuntimeOwnerBlocking {
                            if (mainStartStillCurrent(startGeneration)) {
                                sessionId = opened
                                val boot = LivePollSource.liveBootId
                                val start = SystemClock.elapsedRealtime()
                                if (businessUnavailable == null) {
                                    businessStore.mainBusinessProjections.beginSession(boot, start, openedProjectionGeneration, opened)
                                } else {
                                    deferredMainWindows.begin(boot, start, openedProjectionGeneration, opened)
                                }
                                projectionWindowKnownClosed = false
                                check(callbackNormalizer.start()) { "Main previous normalizer has not stopped" }
                                check(mainCallbackIntake.start()) { "Main previous callback consumer has not stopped" }
                                check(poller.start(opened)) { "Main previous worker has not stopped" }
                                accepted = true
                                mainPollingRunning.set(true)
                                if (businessUnavailable == null && !mainBusinessProjectionWorker.isRunning())
                                    check(mainBusinessProjectionWorker.start())
                                (applicationContext as BydCollectorApplication)
                                    .historicalEnergyCandidatesChanged(historicalEnergyGeneration)
                                setMainRuntime(RuntimeActionStatus.RUNNING)
                                publishDashboardRuntimeFlags()
                                flushPendingMqttAsync(force = false)
                            }
                        }
                    } finally {
                        if (!accepted) startingStore.endSession(opened, "polling_start_cancelled")
                    }
                }
            } catch (error: RuntimeException) {
                recordStartupEvent("main_start_error", error.diagnosticDetail())
                mainHandler.post {
                    if (mainStartStillCurrent(startGeneration)) handleMainStartFailure(error)
                }
            } finally {
                mainStartInProgress.set(false)
                mainHandler.post {
                    if (startGeneration != mainStartGeneration.get() && mainStartStillCurrent(mainStartGeneration.get())) {
                        startMainIfNeeded()
                    }
                    startOptionalStartupWork()
                }
            }
        }
    }

    private fun mainStartStillCurrent(generation: Long): Boolean =
        generation == mainStartGeneration.get() && !serviceDestroyed.get() && running.get() &&
            !settings.isUserShutdownRequested() && settings.isPollingEnabled() &&
            !settings.isMainManuallyStopped() && !maintenanceBlocksRuntimeStart()

    private fun startDebugIfNeeded(reason: String) {
        if (settings.isUserShutdownRequested()) return
        if (!settings.isDebugPollingEnabled() || settings.isDebugManuallyStopped()) {
            setDebugRuntime(DebugRuntimeStatus.STOPPED)
            return
        }
        if (maintenanceBlocksRuntimeStart(debugRuntime = true)) return
        if (secondaryCallbackIntake.isStopping() || debugPollerShutdownInProgress.get()) {
            setDebugRuntime(DebugRuntimeStatus.STARTING)
            if (!debugStartRetryScheduled) {
                debugStartRetryScheduled = true
                mainHandler.postDelayed(debugStartRetryTask, 250L)
            }
            return
        }
        if (isDebugPollerRunning()) {
            setDebugRuntime(DebugRuntimeStatus.RUNNING)
            return
        }
        val startGeneration = debugWorkGeneration.incrementAndGet()
        val secondaryConsumerOwner = Any()
        if (!debugStartInProgress.compareAndSet(false, true)) {
            //A start requested while an older worker is unwinding must run after that worker clears.
            debugStartQueued.set(true)
            setDebugRuntime(DebugRuntimeStatus.STARTING, generation = startGeneration)
            return
        }
        setDebugRuntime(DebugRuntimeStatus.STARTING, generation = startGeneration)
        try {
            debugStartExecutor.execute {
                var streamLeaseHandedToPoller = false
                try {
                    //Readiness failures are deliberately retried only when a start is requested.
                    debugStorageReady = BydCollectorApplication.ensureDebugStorageReady(applicationContext)
                    if (!debugStorageReady) {
                        val detail = settings.debugStorageCutoverError() ?: "Debug database readiness failed"
                        if (debugStartStillCurrent(startGeneration)) {
                            setDebugRuntime(DebugRuntimeStatus.ERROR, detail, generation = startGeneration)
                            store.recordEvent("debug_polling_start_error", "Debug database is not ready", detail)
                            updateNotification("Polling error: $detail")
                        }
                        return@execute
                    }
                    if (!debugStartStillCurrent(startGeneration)) return@execute
                    requestDashboardMetricsRefresh()
                    val helper = DirectVehicleHelperClient()
                    val launch = DirectBridgeManager.ensureRunning(
                        context = applicationContext,
                        adbClient = AdbLocalClient(File(applicationContext.filesDir, "adb_keys")),
                        helper = helper,
                        ownerMode = settings.mainHelperOwnerMode()
                    )
                    if (!launch.ok) {
                        if (debugStartStillCurrent(startGeneration)) {
                            setDebugRuntime(DebugRuntimeStatus.ERROR, launch.message, generation = startGeneration)
                            store.recordEvent("debug_polling_start_error", "Debug direct helper unavailable", launch.message)
                            updateNotification("Polling error: ${PollingErrorSummaries.summary(launch.message)}")
                        }
                        return@execute
                    }
                    val catalogStatus = helper.secondarySpoolStatus()
                    val catalogVersion = checkNotNull(catalogStatus.catalogVersion) {
                        "Secondary catalog negotiation failed: ${catalogStatus.error ?: catalogStatus.status}"
                    }
                    val expectedCatalogCount = checkNotNull(
                        DirectDebugParameterAsset.parameterCountForCatalog(catalogVersion)
                    ) { "Unsupported secondary catalog from helper: $catalogVersion" }
                    check(catalogStatus.catalogFieldCount == expectedCatalogCount) {
                        "Secondary catalog count mismatch: version=$catalogVersion expected=$expectedCatalogCount " +
                            "actual=${catalogStatus.catalogFieldCount}"
                    }
                    val parameters = DirectDebugParameterAsset.loadForCatalog(applicationContext, catalogVersion)
                    check(parameters.size == catalogStatus.catalogFieldCount) {
                        "Secondary catalog asset mismatch: version=$catalogVersion expected=${catalogStatus.catalogFieldCount} " +
                            "actual=${parameters.size}"
                    }
                    configureDesiredStreams()
                    DirectStreamController.ensureReady(CollectorHelperProtocol.STREAM_SECONDARY)
                    if (!debugStartStillCurrent(startGeneration)) return@execute
                    val batchSize = parameters.size
                    var lastDebugReadModeKey: String? = null
                    val nextPoller = DirectDebugRoundRobinPoller(
                        parameters = parameters,
                        helper = helper,
                        store = debugStore,
                        databaseMaintenanceGate = (applicationContext as BydCollectorApplication).secondaryDatabaseMaintenanceGate,
                        ownerActive = { running.get() && debugStartStillCurrent(startGeneration) },
                        catalogVersion = catalogVersion,
                        handoverIdentity = {
                            if (debugStartStillCurrent(startGeneration) && !Thread.currentThread().isInterrupted &&
                                DirectStreamController.setConsumerReady(
                                    CollectorHelperProtocol.STREAM_SECONDARY,
                                    true,
                                    secondaryConsumerOwner
                                ) {
                                    debugStartStillCurrent(startGeneration) && !Thread.currentThread().isInterrupted
                                }
                            ) DirectStreamController.credentials(CollectorHelperProtocol.STREAM_SECONDARY) else null
                        },
                        pauseSecondary = {
                            DirectStreamController.pauseAndFence(CollectorHelperProtocol.STREAM_SECONDARY)
                        },
                    drainSecondaryReplay = { openedSessionId ->
                        SecondaryReplayCoordinator(
                            fetchPage = helper::secondarySpoolPage,
                            acknowledge = helper::acknowledgeSecondarySpool,
                            quarantine = helper::quarantineSecondarySpool,
                            importRecord = { record, digest ->
                                (applicationContext as BydCollectorApplication).withSecondaryDatabaseRead {
                                    if (!debugStartStillCurrent(startGeneration) || Thread.currentThread().isInterrupted)
                                        throw InterruptedException("Secondary replay owner stopped")
                                    debugStore.importSecondaryRecord(openedSessionId, record, digest)
                                }
                            }
                        ).drain()
                    },
                    resumeSecondary = {
                        DirectStreamController.resume(CollectorHelperProtocol.STREAM_SECONDARY)
                    },
                    onStarted = started@{ openedSessionId ->
                        if (!debugStartStillCurrent(startGeneration)) throw InterruptedException()
                        beginAppDiagnostics(CollectorHelperProtocol.STREAM_SECONDARY, secondaryConsumerOwner)
                        check(DirectStreamController.setConsumerReady(
                            CollectorHelperProtocol.STREAM_SECONDARY,
                            true,
                            secondaryConsumerOwner
                        ) { debugStartStillCurrent(startGeneration) }) {
                            "Secondary consumer readiness failed"
                        }
                        mainHandler.post {
                            if (!debugStartStillCurrent(startGeneration)) return@post
                            setDebugRuntime(DebugRuntimeStatus.RUNNING, generation = startGeneration)
                            val previous = dashboardUiStateStore.currentTab(AppTab.ALL_PARAMETERS)
                            dashboardUiStateStore.publishDebugPollState(
                                DashboardDebugPollState(
                                    lastReadingAt = previous?.debugLastReadingAt,
                                    lastErrorAt = previous?.debugLastErrorAt,
                                    lastError = previous?.debugLastError,
                                    errorCount = previous?.debugErrorCount ?: 0L,
                                    lastSessionId = openedSessionId
                                )
                            )
                            startOptionalStartupWork()
                        }
                    },
                    onFailure = failure@{ detail ->
                        mainHandler.post {
                            if (startGeneration != debugWorkGeneration.get()) return@post
                            setDebugRuntime(DebugRuntimeStatus.ERROR, detail, generation = startGeneration)
                            updateNotification("Polling error: secondary replay/live cycle failed")
                        }
                    },
                    onRuntimeError = { error ->
                        store.recordEvent(
                            "debug_polling_runtime_error",
                            "Secondary polling stopped",
                            error.diagnosticDetail()
                        )
                    },
                    onTerminalFailure = {
                        DirectStreamController.releaseLease(
                            CollectorHelperProtocol.STREAM_SECONDARY,
                            secondaryConsumerOwner
                        )
                    },
                    onStopped = {
                        endAppDiagnostics(CollectorHelperProtocol.STREAM_SECONDARY, secondaryConsumerOwner)
                        if (startGeneration == debugWorkGeneration.get()) {
                            secondaryCallbackIntake.stopAndJoin(0L)
                        }
                        DirectStreamController.releaseLease(
                            CollectorHelperProtocol.STREAM_SECONDARY,
                            secondaryConsumerOwner
                        )
                        onDebugPollerStopped()
                        mainHandler.post(::startOptionalStartupWork)
                    },
                    onCycleDuration = { duration ->
                        recordAppPollDuration(CollectorHelperProtocol.STREAM_SECONDARY, secondaryConsumerOwner, duration)
                    },
                    onCycle = cycle@{ summary ->
                        if (!debugStartStillCurrent(startGeneration)) return@cycle
                        val previous = dashboardUiStateStore.currentTab(AppTab.ALL_PARAMETERS)
                        val completedAt = DisplayTimeFormatter.formatNullable(java.time.Instant.now().toString())
                        dashboardUiStateStore.publishDebugPollState(
                            DashboardDebugPollState(
                                lastReadingAt = if (summary.okCount > 0) completedAt else previous?.debugLastReadingAt,
                                lastErrorAt = if (summary.errorCount > 0) completedAt else previous?.debugLastErrorAt,
                                lastError = if (summary.errorCount > 0) {
                                    "Debug helper returned ${summary.errorCount} errors"
                                } else {
                                    previous?.debugLastError
                                },
                                errorCount = (previous?.debugErrorCount ?: 0L).coerceAtLeast(0L) + summary.errorCount,
                                lastSessionId = previous?.debugLastSessionId
                            )
                        )
                        publishDashboardRuntimeFlags()
                        scheduleDatabaseFootprintRefresh(force = false)
                        summary.batchDiagnostics?.let { diagnostics ->
                            if (diagnostics.stateKey != lastDebugReadModeKey) {
                                runCatching {
                                    store.recordEvent(
                                        "debug_direct_read_mode",
                                        "Debug telemetry read mode changed",
                                        diagnostics.summary()
                                    )
                                }.onSuccess { lastDebugReadModeKey = diagnostics.stateKey }
                            }
                        }
                        // Per-field failures are stored above; a committed sparse cycle is not a stopped stream.
                        updateNotification(notificationText(settings.isPollingEnabled(), true,
                            settings.keepAliveConfig().anyEnabled, settings.isTelegramEnabled()))
                    }
                )
                    val started = runOnRuntimeOwnerBlocking {
                        requireRuntimeOwner()
                        synchronized(debugPollerLock) {
                            if (
                                startGeneration != debugWorkGeneration.get() ||
                                !settings.isDebugPollingEnabled() ||
                                settings.isDebugManuallyStopped() ||
                                maintenanceBlocksRuntimeStart(debugRuntime = true) ||
                                debugPoller?.isRunning() == true
                            ) {
                                false
                            } else {
                                secondaryCallbackFinished.set(false)
                                if (!secondaryCallbackIntake.start()) {
                                    secondaryCallbackFinished.set(!secondaryCallbackIntake.isRunning() &&
                                        !secondaryCallbackIntake.isStopping())
                                    error("Secondary previous callback consumer has not stopped")
                                }
                                nextPoller.start(batchSize)
                                debugPoller = nextPoller
                                true
                            }
                        }
                    }
                    if (!started) {
                        nextPoller.shutdown("debug_start_cancelled")
                        return@execute
                    }
                    streamLeaseHandedToPoller = true
                    if (debugStartStillCurrent(startGeneration)) {
                        store.recordEvent(
                            "debug_polling_started",
                            "Debug round-robin polling started",
                            "reason=$reason batch_size=$batchSize parameters=${parameters.size}"
                        )
                    }
                } catch (error: InterruptedException) {
                    store.recordEvent("debug_polling_start_cancelled", "Secondary startup cancelled", error.diagnosticDetail())
                } catch (error: RuntimeException) {
                    val detail = error.diagnosticDetail("Secondary startup")
                    if (debugStartStillCurrent(startGeneration)) {
                        setDebugRuntime(DebugRuntimeStatus.ERROR, detail, generation = startGeneration)
                        store.recordEvent(
                            "debug_polling_start_error",
                            "Debug round-robin startup failed",
                            detail
                        )
                        updateNotification("Polling error: debug startup failed")
                    }
                } finally {
                    if (!streamLeaseHandedToPoller) {
                        secondaryCallbackIntake.stopAndJoin(0L)
                        DirectStreamController.releaseLease(
                            CollectorHelperProtocol.STREAM_SECONDARY,
                            secondaryConsumerOwner
                        )
                    }
                    debugStartInProgress.set(false)
                    closeDebugStoreAfterLocalWorkers()
                    if (
                        debugStartQueued.getAndSet(false) &&
                        settings.isDebugPollingEnabled() &&
                        !settings.isDebugManuallyStopped()
                    ) {
                        mainHandler.post {
                            if (running.get()) startDebugIfNeeded(DEBUG_REASON_MANUAL)
                            startOptionalStartupWork()
                        }
                    } else mainHandler.post(::startOptionalStartupWork)
                }
            }
        } catch (error: RejectedExecutionException) {
            debugStartInProgress.set(false)
            debugStartQueued.set(false)
            closeDebugStoreAfterLocalWorkers()
            val detail = "${error::class.java.simpleName}: ${error.message ?: "no message"}"
            if (startGeneration == debugWorkGeneration.get()) {
                setDebugRuntime(DebugRuntimeStatus.ERROR, detail, generation = startGeneration)
                store.recordEvent("debug_polling_start_error", "Debug startup worker rejected", detail)
                updateNotification("Polling error: debug startup rejected")
            }
            startOptionalStartupWork()
        }
    }

    private fun handleStartFailure(error: RuntimeException) {
        val detail = error.diagnosticDetail()
        Log.e(TAG, "Collector reconcile failed", error)
        store.recordEvent("service_reconcile_error", "Collector runtime reconciliation failed", detail)
        lastNotificationText = "Runtime error: ${error::class.java.simpleName}"
        runCatching {
            getSystemService(NotificationManager::class.java).notify(
                NOTIFICATION_ID,
                buildNotification(lastNotificationText ?: "Runtime error")
            )
        }
        publishDashboardRuntimeFlags()
        runCatching { CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store) }
    }

    private fun stopCollection(reason: String) {
        stopMain(reason)
        stopDebug(reason)
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun shutdownByUser() {
        beginUserShutdown("user_request", UUID.randomUUID().toString().replace("-", ""))
    }

    private fun suppressStartAfterUserShutdown(action: String) {
        store.recordEvent(
            "user_shutdown_start_suppressed",
            "Service start suppressed after user shutdown",
            "action=$action"
        )
        if (userShutdownCoordinatorActive.get()) return
        beginUserShutdown("suppressed_action=$action", UUID.randomUUID().toString().replace("-", ""))
    }

    private fun beginUserShutdown(reason: String, token: String) {
        if (!userShutdownCoordinatorActive.compareAndSet(false, true)) return
        com.bydcollector.collector.ha.HaRunSession.process.clear()
        val previousToken = settings.userShutdownToken()
        val deadlineElapsedMs = SystemClock.elapsedRealtime() + USER_SHUTDOWN_STOP_TIMEOUT_MS
        if (!settings.setUserShutdownRequested(true) ||
            !settings.setUserShutdownPhase(CollectorSettings.SHUTDOWN_PHASE_STOPPING, previousToken ?: token, "reason=$reason")
        ) {
            failUserShutdown(token, "Could not durably persist the user Shutdown request")
            return
        }
        maintenanceRuntimeRestoreAllowed.set(false)
        CollectorAutoStart.cancelArchiveRetry(applicationContext)
        CollectorAutoStart.cancelScheduled(applicationContext)
        val listenerError = disableRecoveryListenerForShutdown()
        stopRuntimeForUserShutdown()
        finishUserShutdown(token, previousToken, deadlineElapsedMs, listenerError)
    }

    private fun stopRuntimeForUserShutdown() {
        com.bydcollector.collector.apn3.Apn3Client.detach(this)
        HaTailscaleRuntime.current()?.shutdown()
        (applicationContext as BydCollectorApplication).stopDashboardMetrics()
        com.bydcollector.collector.runtime.RuntimeJobsService.cancelForShutdown(this)
        closeEcMeanProvider()
        CollectorAutoStart.cancelScheduled(applicationContext)
        mainHandler.removeCallbacks(accessSelfCheckTask)
        accessSelfCheckScheduled = false
        mainHandler.removeCallbacks(dashboardHeartbeatTask)
        cancelMqttRetry()
        cancelInfluxRetry("user_shutdown")
        cancelTelegramTick()
        telegramRecoveryCoalescer.invalidate()
        telegramWorkGeneration.incrementAndGet()
        mqttTransfer.advance()
        advanceInfluxGeneration()
        unregisterTelegramNetworkCallback()
        runCatching { (applicationContext as BydCollectorApplication).updateRuntime.shutdown() }
        runCatching { (applicationContext as BydCollectorApplication).updateHints.shutdown() }
        deferredEnergyWorker.requestStopAfterCurrentPage()
        businessWorker.stopAndJoin(0L)
        businessIntake.stopAndJoin(0L)
        businessNormalizer.stopAndJoin(0L)
        mainBusinessProjectionWorker.stopAndJoin(0L)
        scheduleBusinessTimer(false)
        kpiRuntimeGeneration.incrementAndGet()
        kpiLiveMode = false
        kpiInteractive = false
        cancelKpiFrame()
        kpiDrainWorker?.closeAndJoin(0L)
        if (kpiVisibilityListenerAttached) {
            KpiUiVisibility.removeListener(kpiVisibilityListener)
            unregisterReceiver(kpiScreenReceiver)
            kpiVisibilityListenerAttached = false
        }
        signalKpiWorker()
        kpiWorker?.interrupt()
        stopMain("user_shutdown")
        stopDebug("user_shutdown")
    }

    private fun finishUserShutdown(token: String, previousToken: String?, deadlineElapsedMs: Long, listenerError: String?) {
        Thread({ performUserShutdown(token, previousToken, deadlineElapsedMs, listenerError) }, "byd-user-shutdown").apply {
            isDaemon = true
            start()
        }
    }

    private fun performUserShutdown(token: String, previousToken: String?, deadlineElapsedMs: Long, listenerError: String?) {
        val workers = Executors.newFixedThreadPool(16) { runnable ->
            Thread(runnable, "byd-user-shutdown-worker").apply { isDaemon = true }
        }
        val adb = AdbLocalClient(File(applicationContext.filesDir, "adb_keys"))
        try {
            if (previousToken != null) {
                val retired = adb.execShell(
                    UserShutdownShellPlanner.awaitFinalizerCommand(previousToken, cancel = true),
                    timeoutMs = UserShutdownShellPlanner.FINALIZER_WAIT_MS,
                    authLockTimeoutMs = SHUTDOWN_ADB_AUTH_LOCK_TIMEOUT_MS
                )
                if (!retired.ok || !retired.output.contains(UserShutdownShellPlanner.RETIRED_MARKER)) {
                    failUserShutdown(previousToken, "Previous shutdown finalizer did not retire: ${retired.error ?: retired.output.take(256)}")
                    return
                }
            }
            check(settings.setUserShutdownPhase(CollectorSettings.SHUTDOWN_PHASE_STOPPING, token, "previous_finalizer_retired"))
            val helperStop = workers.submit<Boolean> { requestCurrentHelperOwnerStop() }
            val keepAliveQuiesced = workers.submit<Boolean> {
                keepAliveSupervisor.quiesceForUserShutdown(remainingShutdownMs(deadlineElapsedMs))
            }
            val logcatClose = workers.submit<com.bydcollector.collector.diagnostics.DiagnosticShutdownLogcatResult> {
                DiagnosticLogRecorder.stopForShutdown()
            }
            val mqttStop = enqueueMqttShutdownDisconnect()
            val influxStop = enqueueInfluxShutdownStop()
            val telegramStop = workers.submit<Boolean> {
                runCatching { telegramDeliveryRuntime.quiesceAndAwait(remainingShutdownMs(deadlineElapsedMs)) }
                    .getOrDefault(false)
            }
            val pollerStop = workers.submit<Boolean> {
                val stopped = runCatching { poller.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) }.getOrDefault(false)
                stopped && runCatching { finishMainSessionAfterUserShutdown() }.getOrDefault(false)
            }
            val mainIntakeStop = workers.submit<Boolean> {
                runCatching { mainCallbackIntake.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) }.getOrDefault(false)
            }
            val secondaryIntakeStop = workers.submit<Boolean> {
                runCatching { secondaryCallbackIntake.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) }.getOrDefault(false)
            }
            val normalizerStop = workers.submit<Boolean> {
                runCatching { callbackNormalizer.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) }.getOrDefault(false)
            }
            val energyStop = workers.submit<Boolean> {
                val businessStopped = runCatching { businessWorker.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) &&
                    businessIntake.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) &&
                    businessNormalizer.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) &&
                    mainBusinessProjectionWorker.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) }.getOrDefault(false)
                businessStopped && runCatching { deferredEnergyWorker.awaitStopped(remainingShutdownMs(deadlineElapsedMs)) }.getOrDefault(false)
            }
            val kpiStop = workers.submit<Boolean> {
                val current = kpiWorker
                val currentDrain = kpiDrainWorker
                val pollRemaining = remainingShutdownMs(deadlineElapsedMs)
                val pollStopped = runCatching { if (pollRemaining > 0L) current?.join(pollRemaining) }.isSuccess &&
                    current?.isAlive != true
                val drainRemaining = remainingShutdownMs(deadlineElapsedMs)
                val drainStopped = runCatching {
                    currentDrain?.closeAndJoin(drainRemaining) ?: true
                }.getOrDefault(false)
                pollStopped && drainStopped
            }
            val debugStop = workers.submit<Boolean> {
                val stopped = runCatching {
                    shutdownDebugPoller?.awaitTermination(remainingShutdownMs(deadlineElapsedMs)) ?: true
                }.getOrDefault(false)
                if (stopped) {
                    DirectStreamController.setDesired(CollectorHelperProtocol.STREAM_SECONDARY, false)
                    if (shutdownDebugPoller != null) detachDebugPoller()
                    shutdownDebugPoller = null
                    debugPollerShutdownInProgress.set(false)
                    setDebugRuntime(DebugRuntimeStatus.STOPPED)
                }
                stopped
            }

            val keepAliveStopped = awaitShutdownFuture(keepAliveQuiesced, deadlineElapsedMs, false)
            if (!keepAliveStopped) {
                failUserShutdown(token, "Keep-alive reconcile worker did not quiesce before the shared shutdown deadline")
                return
            }
            val gracefulSignal = adb.execShell(
                UserShutdownShellPlanner.beginGracefulStopCommand(
                    DiagnosticLogRecorder.LOGCAT_OWNER_ENV,
                    BuildConfig.APPLICATION_ID,
                    applicationInfo.sourceDir,
                    token
                ),
                timeoutMs = SHUTDOWN_SIGNAL_ADB_TIMEOUT_MS,
                authLockTimeoutMs = SHUTDOWN_ADB_AUTH_LOCK_TIMEOUT_MS
            )
            val gracefulStopSent = gracefulSignal.ok &&
                gracefulSignal.output.contains("BYDCOLLECTOR_SHUTDOWN_GRACEFUL_SIGNAL_SENT")
            if (!gracefulStopSent) {
                failUserShutdown(token, "Local ADB could not confirm the initial shutdown suppression/signal command: ${gracefulSignal.error ?: gracefulSignal.output.take(192)}")
                return
            }
            if (listenerError != null) {
                failUserShutdown(token, "Could not disable the notification-listener recovery entrypoint: $listenerError")
                return
            }

            // All waits share the original deadline. A completed future returning false is
            // not a drain proof; helper STOP acceptance likewise does not prove process exit.
            val workersDrained = awaitShutdownWorkers(
                listOf(pollerStop, mainIntakeStop, secondaryIntakeStop, normalizerStop,
                    energyStop, kpiStop, debugStop, mqttStop, influxStop, telegramStop),
                deadlineElapsedMs
            )
            val recorderAtDrain = awaitShutdownFuture(logcatClose, deadlineElapsedMs, null)
            val appWorkersDrained = workersDrained && recorderAtDrain != null && recorderAtDrain.closeError == null
            val remainingForGracefulMs = remainingShutdownMs(deadlineElapsedMs)
            val command = UserShutdownShellPlanner.detachedFinalizerCommand(
                packageName = BuildConfig.APPLICATION_ID,
                token = token,
                logcatOwnerEnv = DiagnosticLogRecorder.LOGCAT_OWNER_ENV,
                apkPath = applicationInfo.sourceDir,
                gracefulWaitMs = remainingForGracefulMs,
                appWorkersDrained = appWorkersDrained
            )
            val result = adb.execShell(
                command = command,
                timeoutMs = remainingForGracefulMs.toInt().coerceAtLeast(1) + SHUTDOWN_FINALIZER_HANDOFF_OVERHEAD_MS,
                authLockTimeoutMs = SHUTDOWN_ADB_AUTH_LOCK_TIMEOUT_MS
            )
            val handoffMarker = "SHUTDOWN_FINALIZER_HANDOFF=$token"
            if (!result.ok || !result.output.contains(handoffMarker)) {
                failUserShutdown(
                    token,
                    "Detached shutdown finalizer handoff was not confirmed: ${result.error ?: result.output.take(256)}"
                )
                return
            }

            val helperStopAccepted = completedFutureValue(helperStop, false)
            val mqttStopped = completedFutureValue(mqttStop, false)
            val influxStopped = completedFutureValue(influxStop, false)
            val telegramStopped = completedFutureValue(telegramStop, false)
            val pollerStopped = completedFutureValue(pollerStop, false)
            val mainIntakeStopped = completedFutureValue(mainIntakeStop, false)
            val secondaryIntakeStopped = completedFutureValue(secondaryIntakeStop, false)
            val normalizerStopped = completedFutureValue(normalizerStop, false)
            val energyStopped = completedFutureValue(energyStop, false)
            val kpiStopped = completedFutureValue(kpiStop, false)
            val debugStopped = completedFutureValue(debugStop, false)
            val recorderResult = completedFutureValue(logcatClose, null)

            val cutoverJournal = settings.storageCutoverJournal()
            val workerSummary = "app_workers_drained=$appWorkersDrained poller=$pollerStopped main_callback=$mainIntakeStopped secondary_callback=$secondaryIntakeStopped " +
                "normalizer=$normalizerStopped energy=$energyStopped kpi=$kpiStopped debug=$debugStopped mqtt=$mqttStopped influx=$influxStopped telegram=$telegramStopped " +
                "helper_stop_accepted=$helperStopAccepted helper_graceful_exit=${result.output.contains("helper_forced=0")} " +
                "raw_tail=unknown_if_helper_forced_or_shutdown_spill logcat_close_pending=${!logcatClose.isDone} " +
                "cutover_journal_present=${cutoverJournal != null} cutover_phase=${cutoverJournal?.phase ?: "none"}"
            runCatching {
                store.recordEvent(
                    "user_shutdown_graceful_stop_result",
                    "User shutdown graceful stop window finished",
                    "$workerSummary logcat_run=${recorderResult?.runToken ?: "none"} logcat_close_error=${recorderResult?.closeError ?: "none"}"
                )
            }

            if (!settings.isUserShutdownRequested()) {
                userShutdownCoordinatorActive.set(false)
                return
            }
            val handoffDetails = "$workerSummary ${result.output.lineSequence().firstOrNull { it.contains(handoffMarker) } ?: handoffMarker}"
            if (!settings.setUserShutdownPhase(CollectorSettings.SHUTDOWN_PHASE_HANDOFF, token, handoffDetails)) {
                failUserShutdown(token, "Finalizer started but handoff evidence could not be persisted; $handoffDetails")
                return
            }
            // HANDOFF is not completion: do not revive this service's stopped workers while shell work is live.
            val terminal = adb.execShell(
                UserShutdownShellPlanner.awaitFinalizerCommand(token, cancel = false),
                timeoutMs = UserShutdownShellPlanner.FINALIZER_WAIT_MS,
                authLockTimeoutMs = SHUTDOWN_ADB_AUTH_LOCK_TIMEOUT_MS
            )
            // A successful force-stop kills this coordinator. Reaching here means APP survived.
            failUserShutdown(token, "APP survived shutdown finalization: ${terminal.error ?: terminal.output.takeLast(512)}")
        } catch (error: Throwable) {
            failUserShutdown(token, "${error::class.java.simpleName}: ${error.message ?: "shutdown coordinator failed"}")
        } finally {
            workers.shutdownNow()
            try {
                adb.closeLastOwnedSession(SHUTDOWN_ADB_AUTH_LOCK_TIMEOUT_MS)
            } catch (error: Exception) {
                try {
                    store.recordEvent("user_shutdown_adb_close_error", "Could not close shutdown ADB session", error.diagnosticDetail())
                } catch (loggingError: Exception) {
                    error.addSuppressed(loggingError)
                    Log.e(TAG, "Could not record shutdown ADB cleanup failure", error)
                }
            }
        }
    }

    private fun enqueueMqttShutdownDisconnect(): java.util.concurrent.Future<Boolean>? {
        return synchronized(mqttExecutorLock) {
            val executor = mqttExecutor
            try {
                executor.submit<Boolean> { runCatching { mqttCoordinator.disconnectForMaintenance().ok }.getOrDefault(false) }
                    .also { executor.shutdown() }
            } catch (_: RejectedExecutionException) {
                null
            }
        }
    }

    private fun enqueueInfluxShutdownStop(): java.util.concurrent.Future<Boolean>? {
        return synchronized(influxExecutorLock) {
            val executor = influxExecutor
            try {
                executor.submit<Boolean> { runCatching { influxCoordinator.stopExport().ok }.getOrDefault(false) }
                    .also { executor.shutdown() }
            } catch (_: RejectedExecutionException) {
                null
            }
        }
    }

    private fun requestCurrentHelperOwnerStop(): Boolean {
        val helper = DirectVehicleHelperClient()
        val ownerMode = helper.ownerModeForStop() ?: return false
        val result = helper.requestStop(ownerMode)
        runCatching {
            store.recordEvent(
                if (result.ok) "telemetry_helper_stop_requested" else "telemetry_helper_stop_failed",
                if (result.ok) "Current telemetry helper owner stop requested" else "Current telemetry helper owner stop failed",
                "owner_mode=${ownerMode.name} accepted=${result.accepted} ${result.error.orEmpty()}".trim()
            )
        }
        return result.ok && result.accepted
    }

    private fun finishMainSessionAfterUserShutdown(): Boolean {
        // STOP runs concurrently: a helper that already exited cannot ACK this intent.
        // APP drain readiness covers local persistence; the shell separately proves helper absence.
        DirectStreamController.setDesired(CollectorHelperProtocol.STREAM_MAIN, false)
        DirectStreamController.releaseLease(CollectorHelperProtocol.STREAM_MAIN)
        val tripPaused = !::tripRuntime.isInitialized || runCatching { tripRuntime.pause("user_shutdown") }.isSuccess
        val sessionClosed = sessionId?.let { openedSessionId ->
            runCatching { store.endSession(openedSessionId, "user_shutdown") }
                .onFailure { error ->
                    runCatching {
                        store.recordEvent(
                            "session_end_error",
                            "Failed to close collection session",
                            "${error::class.java.simpleName}: ${error.message ?: "no message"}"
                        )
                    }
                }.isSuccess
        } ?: true
        if (sessionClosed) sessionId = null
        return tripPaused && sessionClosed
    }

    private fun remainingShutdownMs(deadlineElapsedMs: Long): Long =
        (deadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)

    private fun <T> completedFutureValue(future: java.util.concurrent.Future<T>?, fallback: T): T {
        if (future == null || !future.isDone) return fallback
        return try {
            future.get(0, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            fallback
        }
    }

    private fun disableRecoveryListenerForShutdown(): String? {
        val component = ComponentName(applicationContext, com.bydcollector.collector.system.CollectorNotificationListenerService::class.java)
        return try {
            val packageManager = packageManager
            val previous = packageManager.getComponentEnabledSetting(component)
            if (!settings.rememberShutdownListenerStateIfAbsent(previous)) return "could not persist prior component state"
            if (previous != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                packageManager.setComponentEnabledSetting(
                    component,
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    PackageManager.DONT_KILL_APP
                )
            }
            if (packageManager.getComponentEnabledSetting(component) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                "component disable state did not persist"
            } else null
        } catch (error: RuntimeException) {
            "${error::class.java.simpleName}: ${error.message ?: "PackageManager failed"}"
        }
    }

    private fun failUserShutdown(token: String, detail: String) {
        runCatching { settings.setUserShutdownPhase(CollectorSettings.SHUTDOWN_PHASE_ERROR, token, detail) }
        runCatching { store.recordEvent("user_shutdown_error", "User shutdown did not complete", detail) }
        userShutdownCoordinatorActive.set(false)
    }

    private fun debugStartStillCurrent(generation: Long): Boolean {
        return generation == debugWorkGeneration.get() &&
            !settings.isUserShutdownRequested() &&
            settings.isDebugPollingEnabled() &&
            !settings.isDebugManuallyStopped() &&
            !maintenanceBlocksRuntimeStart(debugRuntime = true)
    }

    private fun closeMainProjectionWindow() {
        if (projectionWindowKnownClosed) return
        if (businessUnavailable != null || !::businessStore.isInitialized) {
            deferredMainWindows.end(SystemClock.elapsedRealtime())
            projectionWindowKnownClosed = true
            return
        }
        businessStore.mainBusinessProjections.endSession(LivePollSource.liveBootId, SystemClock.elapsedRealtime())
        projectionWindowKnownClosed = true
    }

    private fun stopMain(reason: String) {
        try { closeMainProjectionWindow() } catch (e: Exception) {
            recordStartupEvent("projection_window_close_error", e.diagnosticDetail())
        }
        mainStartGeneration.incrementAndGet()
        mainHandler.removeCallbacks(mainStartRetryTask)
        mainStartRetryScheduled = false
        if (reason == "user_shutdown") {
            mainCallbackIntake.requestStopAfterCurrentBatch()
            callbackNormalizer.requestStopAfterCurrentPage()
        } else {
            mainCallbackIntake.stopAndJoin(0L)
            callbackNormalizer.stopAndJoin(0L)
        }
        if (reason != "service_destroyed" && reason != "database_maintenance" && reason != "user_shutdown" &&
            (!settings.isPollingEnabled() || settings.isMainManuallyStopped())
        ) {
            DirectStreamController.setDesiredLocally(CollectorHelperProtocol.STREAM_MAIN, false)
            reconcilePersistedHelperStateAsync()
        }
        val wasActive = mainRuntimeStatus != RuntimeActionStatus.STOPPED
        if (wasActive) setMainRuntime(RuntimeActionStatus.STOPPING)
        val wasPolling = poller.isRunning()
        if (wasPolling) {
            if (reason == "user_shutdown") poller.requestStopAfterCurrentCycle()
            else poller.stop()
        }
        if (reason != "user_shutdown") DirectStreamController.releaseLease(CollectorHelperProtocol.STREAM_MAIN)
        mainPollingRunning.set(false)
        if (reason != "user_shutdown") {
            sessionId?.let { openedSessionId ->
                runCatching { store.endSession(openedSessionId, reason) }
                    .onFailure { error ->
                        store.recordEvent(
                            "session_end_error",
                            "Failed to close collection session",
                            "${error::class.java.simpleName}: ${error.message ?: "no message"}"
                        )
                    }
            }
            sessionId = null
        }
        if (reason != "user_shutdown" && (wasPolling || reason == "service_destroyed")) {
            //publishes retained offline only after there was a real live mqtt runtime to retire
            disconnectOfflineAsync()
        }
        if (!settings.isPollingEnabled() || settings.isMainManuallyStopped() || reason == "service_destroyed") {
            setMainRuntime(RuntimeActionStatus.STOPPED)
        } else if (poller.isRunning() && reason != "user_shutdown") {
            setMainRuntime(RuntimeActionStatus.RUNNING)
        }
        publishDashboardRuntimeFlags()
    }

    private fun stopAppGapSpoolHelper(reason: String) {
        if (reason == "service_destroyed") return
        val helper = DirectVehicleHelperClient()
        val ownerMode = helper.ownerMode() ?: return
        val result = helper.requestStop(ownerMode)
        store.recordEvent(
            if (result.ok) "telemetry_helper_stop_requested" else "telemetry_helper_stop_failed",
            if (result.ok) "Current helper owner stop requested" else "Current helper owner stop failed",
            "reason=$reason owner_mode=${ownerMode.name} ${result.error.orEmpty()}".trim()
        )
    }

    private fun exportInfluxAfterNormalizedWrite(summary: NormalizedWriteSummary) {
        //exports history after normalized changes because influx is the long-term time-series channel
        if (summary.historyInsertedCount <= 0) return
        if (settings.isUserShutdownRequested() || !settings.isInfluxEnabled()) return
        requestInfluxCycle(newData = true)
    }

    private fun requestInfluxCycle(newData: Boolean = false) {
        if (settings.isUserShutdownRequested()) return
        if (!settings.isInfluxEnabled()) {
            recordInfluxGate("disabled")
            return
        }
        if (influxConnection.stopping) {
            recordInfluxGate("stopped")
            return
        }
        if (maintenanceBlocksRuntimeStart()) {
            recordInfluxGate("maintenance")
            return
        }
        if (!::influxCoordinator.isInitialized) {
            recordInfluxGate("missing_coordinator")
            return
        }
        val request = synchronized(influxQueueLock) {
            if (newData) influxCycleDemand.signal()
            if (influxRetryScheduled || influxWorkInFlight.get() > 0 || influxRequestQueued.get()) {
                recordInfluxGate(
                    "singleflight_occupied",
                    influxDiagnosticStateDetails(
                        influxWorkGeneration.get(),
                        queued = influxRequestQueued.get()
                    )
                )
                return
            }
            influxRequestRevision += 1
            val acquired = checkNotNull(
                influxCycleDemand.tryAcquire(influxRequestRevision, influxWorkGeneration.get())
            )
            influxRequestQueued.set(true)
            influxWorkQueuedAtElapsedMs = SystemClock.elapsedRealtime()
            acquired
        }
        recordInfluxDiagnostic(
            com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                "influx_work_queued",
                influxDiagnosticStateDetails(request.generation, queued = true)
            )
        )
        val coordinator = influxCoordinator
        val isCurrentRequest = {
            request.generation == influxWorkGeneration.get() && influxCoordinator === coordinator
        }
        val represented = AtomicBoolean(false)
        val accepted = executeInflux(
            errorCategory = "influx_cycle_error",
            expectedGeneration = request.generation,
            afterSettled = { settleInfluxCycle(request, represented.get()) }
        ) { transfer ->
            represented.set(true)
            coordinator.runOneCycle(force = false, transfer = transfer, isCurrent = isCurrentRequest)
        }
        if (!accepted) {
            recordInfluxGate(
                "queue_rejected",
                influxDiagnosticStateDetails(
                    workGeneration = request.generation.takeUnless { it == influxWorkGeneration.get() },
                    queued = influxRequestQueued.get()
                )
            )
        }
    }

    private fun settleInfluxCycle(request: InfluxCycleRequest, represented: Boolean) {
        val settlement = synchronized(influxQueueLock) {
            val result = influxCycleDemand.settle(request, represented)
            if (result.current) {
                influxRequestQueued.set(false)
                influxWorkQueuedAtElapsedMs = null
            }
            result
        }
        recordInfluxDiagnostic(
            com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                "influx_work_settled",
                influxDiagnosticStateDetails(
                    workGeneration = request.generation.takeUnless { settlement.current },
                    queued = influxRequestQueued.get()
                )
            )
        )
        if (settlement.current && represented) {
            postInfluxRetrySchedule(request.generation, request.revision)
        }
    }

    private fun influxDiagnosticStateDetails(workGeneration: Long?, queued: Boolean): Map<String, String> {
        val coordinator = if (::influxCoordinator.isInitialized) influxCoordinator else null
        return buildMap {
            put("running", running.get().toString())
            put("generation", influxWorkGeneration.get().toString())
            put("queued", queued.toString())
            put("inflight", influxWorkInFlight.get().toString())
            put("queued_at_elapsed_ms", influxWorkQueuedAtElapsedMs?.toString() ?: "none")
            put("work_generation", workGeneration?.toString() ?: "none")
            put("frozen", (coordinator?.sessionFrozen ?: false).toString())
            put("actual_route", coordinator?.activeRoute?.name ?: "none")
            put("endpoints", coordinator?.frozenEndpoints ?: "none")
        }
    }

    private fun recordInfluxDiagnostic(event: com.bydcollector.collector.influx.InfluxDiagnosticEvent) {
        influxRuntimeDiagnostics.record(event.copy(details = event.details + ("runtime_id" to influxDiagnosticRuntimeId)))
    }

    private fun recordInfluxGate(reason: String, details: Map<String, String> = emptyMap()) {
        influxRuntimeDiagnostics.gate(reason, details + ("runtime_id" to influxDiagnosticRuntimeId))
    }

    private fun postInfluxRetrySchedule(
        submittedGeneration: Long,
        requestRevision: Long
    ) {
        if (!isCurrentInfluxRequest(submittedGeneration, requestRevision)) {
            recordInfluxGate(
                "stale_generation",
                influxDiagnosticStateDetails(submittedGeneration, queued = influxRequestQueued.get())
            )
            return
        }
        val delayMs = try {
            influxCoordinator.retryDelayMs(newDataPending = synchronized(influxQueueLock) { influxCycleDemand.pending })
        } catch (error: RuntimeException) {
            try { recordInfluxDiagnostic(com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                "influx_retry_preparation_failed", mapOf("error" to error.diagnosticDetail("stage=influx_retry_preparation")))) }
            catch (logging: RuntimeException) { error.addSuppressed(logging); Log.e(TAG, error.diagnosticDetail()) }
            mainHandler.post { finishInfluxFailure(submittedGeneration, "retry_preparation:${error::class.java.simpleName}") }
            return
        }
        mainHandler.post {
            val applied = synchronized(influxQueueLock) {
                when (
                    influxFollowUpAction(
                        currentRequest = submittedGeneration == influxWorkGeneration.get() &&
                            requestRevision == influxRequestRevision,
                        retryDelayMs = delayMs,
                        followUpDemand = influxCycleDemand.pending
                    )
                ) {
                    InfluxFollowUpAction.IGNORE_STALE -> false
                    InfluxFollowUpAction.SCHEDULE_RETRY -> {
                        scheduleInfluxRetry(delayMs)
                        true
                    }
                    InfluxFollowUpAction.REQUEST_CYCLE -> {
                        requestInfluxCycle()
                        true
                    }
                    InfluxFollowUpAction.IDLE -> {
                        scheduleInfluxRetry(null)
                        true
                    }
                }
            }
            if (!applied) {
                recordInfluxGate(
                    "stale_generation",
                    influxDiagnosticStateDetails(submittedGeneration, queued = influxRequestQueued.get())
                )
                return@post
            }
            stopIfNoActiveRuntime()
        }
    }

    private fun isCurrentInfluxRequest(generation: Long, revision: Long): Boolean {
        return synchronized(influxQueueLock) {
            generation == influxWorkGeneration.get() && revision == influxRequestRevision
        }
    }

    private fun scheduleInfluxRetry(delayMs: Long?) {
        if (delayMs == null || !running.get() || settings.isUserShutdownRequested() ||
            !settings.isInfluxEnabled() || maintenanceBlocksRuntimeStart()) {
            cancelInfluxRetry("no_deadline_or_gate")
            return
        }
        val targetElapsedMs = SystemClock.elapsedRealtime() + delayMs
        if (influxRetryScheduled && influxRetryAtElapsedMs?.let { it <= targetElapsedMs } == true) return
        if (influxRetryScheduled) mainHandler.removeCallbacks(influxRetryTask)
        influxRetryScheduled = true
        influxRetryAtElapsedMs = targetElapsedMs
        recordInfluxDiagnostic(
            com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                "influx_retry_scheduled",
                mapOf(
                    "retry_deadline_elapsed_ms" to targetElapsedMs.toString(),
                    "delay_ms" to delayMs.toString(),
                    "generation" to influxWorkGeneration.get().toString(),
                    "reason" to "pending_or_backoff"
                )
            )
        )
        mainHandler.postDelayed(influxRetryTask, delayMs)
    }

    private fun cancelInfluxRetry(reason: String = "cancelled") {
        val wasScheduled = influxRetryScheduled
        mainHandler.removeCallbacks(influxRetryTask)
        influxRetryScheduled = false
        influxRetryAtElapsedMs = null
        if (wasScheduled) {
            recordInfluxDiagnostic(
                com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                    "influx_retry_cancelled",
                    mapOf(
                        "generation" to influxWorkGeneration.get().toString(),
                        "reason" to reason,
                        "retry_deadline_elapsed_ms" to "none",
                        "retry_deadline" to "none"
                    )
                )
            )
        }
    }

    private fun stopDebug(reason: String) {
        mainHandler.removeCallbacks(debugStartRetryTask)
        debugStartRetryScheduled = false
        if (reason == "user_shutdown") secondaryCallbackIntake.requestStopAfterCurrentBatch()
        else secondaryCallbackIntake.stopAndJoin(0L)
        if (reason != "service_destroyed" && reason != "debug_database_maintenance" && reason != "user_shutdown" &&
            (!settings.isDebugPollingEnabled() || settings.isDebugManuallyStopped())
        ) {
            DirectStreamController.setDesiredLocally(CollectorHelperProtocol.STREAM_SECONDARY, false)
            reconcilePersistedHelperStateAsync()
        }
        val stopGeneration = debugWorkGeneration.incrementAndGet()
        debugStartQueued.set(false)
        setDebugRuntime(DebugRuntimeStatus.STOPPING, generation = stopGeneration)
        if (reason == "user_shutdown") {
            val current = synchronized(debugPollerLock) { debugPoller }
            shutdownDebugPoller = current
            if (current != null) {
                debugPollerShutdownInProgress.set(true)
                current.requestStopAfterCurrentCycle(reason)
            } else {
                debugPollerShutdownInProgress.set(false)
                setDebugRuntime(DebugRuntimeStatus.STOPPED)
            }
            return
        }
        val detached = detachDebugPoller()
        if (detached != null) {
            debugPollerShutdownInProgress.set(true)
            if (!detached.isRunning()) debugPollerShutdownInProgress.set(false)
        }
        detached?.shutdown(reason)
        if (!settings.isDebugPollingEnabled() || settings.isDebugManuallyStopped()) {
            setDebugRuntime(DebugRuntimeStatus.STOPPED)
        }
    }

    private fun setMainRuntime(status: RuntimeActionStatus) {
        mainRuntimeStatus = status
        mainRuntimeStatusRef.set(status)
        publishDashboardRuntimeFlags()
    }

    private fun setMqttRuntime(status: RuntimeActionStatus) {
        val changed = mqttRuntimeStatus != status
        if (!changed && status == RuntimeActionStatus.RUNNING) {
            mqttConnection.publishRoute(mqttCoordinator.activeRoute)
            return
        }
        mqttRuntimeStatus = status
        mqttRuntimeStatusRef.set(status)
        publishDashboardRuntimeFlags()
        if (changed || status == RuntimeActionStatus.ERROR) scheduleIntegrationDashboardRefresh(refreshCounts = false)
    }

    private fun setInfluxRuntime(status: RuntimeActionStatus) {
        val changed = influxRuntimeStatus != status
        if (!changed && status == RuntimeActionStatus.RUNNING) {
            influxConnection.publishRoute(influxCoordinator.activeRoute)
            return
        }
        influxRuntimeStatus = status
        influxRuntimeStatusRef.set(status)
        publishDashboardRuntimeFlags()
        if (changed || status == RuntimeActionStatus.ERROR) scheduleIntegrationDashboardRefresh(refreshCounts = false)
    }

    private fun setDebugRuntime(
        status: DebugRuntimeStatus,
        error: String? = null,
        generation: Long? = null
    ) {
        if (generation != null && generation != debugWorkGeneration.get()) return
        debugRuntimeStatus = status
        debugRuntimeError = error
        debugRuntimeStatusRef.set(status)
        debugRunning.set(status == DebugRuntimeStatus.RUNNING)
        publishDashboardRuntimeFlags()
    }

    private fun isDebugPollerRunning(): Boolean {
        return synchronized(debugPollerLock) { debugPoller?.isRunning() == true }
    }

    private fun detachDebugPoller(): DirectDebugRoundRobinPoller? {
        return synchronized(debugPollerLock) {
            // Revoke on the runtime owner before any fallible join, not in a late callback
            // that could release a successor's consumer lease after the generation changes.
            DirectStreamController.releaseLease(CollectorHelperProtocol.STREAM_SECONDARY)
            val current = debugPoller
            debugPoller = null
            current
        }
    }

    private data class RuntimeSnapshot(
        val mainEnabled: Boolean,
        val debugEnabled: Boolean,
        val mqttEnabled: Boolean,
        val influxEnabled: Boolean,
        val telegramEnabled: Boolean,
        val debugRunning: Boolean
    )

    private fun runtimeSnapshot(): RuntimeSnapshot {
        return RuntimeSnapshot(
            mainEnabled = settings.isPollingEnabled(),
            debugEnabled = settings.isDebugPollingEnabled(),
            mqttEnabled = settings.isMqttEnabled(),
            influxEnabled = settings.isInfluxEnabled(),
            telegramEnabled = settings.isTelegramEnabled(),
            debugRunning = isDebugPollerRunning()
        )
    }

    private fun onDebugPollerStopped() {
        debugPollerShutdownInProgress.set(false)
        closeDebugStoreAfterLocalWorkers()
    }

    private fun closeDebugStoreAfterDebugStartExecutorStops() {
        CompletableFuture.runAsync {
            val terminated = try {
                debugStartExecutor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
            if (terminated) {
                debugStartInProgress.set(false)
                closeDebugStoreAfterLocalWorkers()
            }
        }
    }

    private fun closeDebugStoreAfterLocalWorkers() {
        if (!debugStoreCloseRequested.get() || debugStartInProgress.get() ||
            debugPollerShutdownInProgress.get() || isDebugPollerRunning() ||
            !secondaryCallbackFinished.get()
        ) return
        if (debugStoreCloseRequested.compareAndSet(true, false) && ::debugStore.isInitialized) {
            debugStore.close()
        }
    }

    private fun publishDashboardRuntimeFlags() {
        if (!::dashboardUiStateStore.isInitialized || !::settings.isInitialized) return
        if (::mqttCoordinator.isInitialized) mqttConnection.publishRoute(mqttCoordinator.activeRoute)
        if (::influxCoordinator.isInitialized) influxConnection.publishRoute(influxCoordinator.activeRoute)
        val access = AdbAuthorizationManager.currentSnapshot()
        dashboardUiStateStore.publishRuntimeFlags(
            DashboardRuntimeFlags(
                serviceRunning = running.get(),
                mainPollingRunning = mainPollingRunning.get(),
                mainRuntimeStatus = mainRuntimeStatus,
                debugPollingRunning = debugRunning.get(),
                debugRuntimeStatus = debugRuntimeStatus,
                debugRuntimeError = debugRuntimeError,
                pollingEnabled = settings.isPollingEnabled(),
                debugPollingEnabled = settings.isDebugPollingEnabled(),
                mqttEnabled = settings.isMqttEnabled(),
                mqttRuntimeStatus = mqttRuntimeStatus,
                influxEnabled = settings.isInfluxEnabled(),
                influxRuntimeStatus = influxRuntimeStatus,
                permissionsGranted = access.permissionsGranted,
                adbAuthorized = access.adbAuthorized,
                dbMaintenanceStatus = settings.dbMaintenanceStatus(),
                archiveStorageJobStatus = settings.archiveStorageJobStatus(),
                mainCallbackQueue = mainCollectionQueueState(),
                secondaryCallbackQueue = if (::secondaryCallbackIntake.isInitialized)
                    secondaryCallbackIntake.snapshotQueueState() else null
            )
        )
    }

    private val checkingRepair = AtomicBoolean()
    @Volatile private var failedStorageStamp: Pair<Any, Any>? = null
    private fun storageStamp(): Pair<Any, Any> {
        val business = businessStore.businessDatabase()
        val schema = business.compileStatement("PRAGMA schema_version").use { it.simpleQueryForLong() }
        return (business to schema) to BydCollectorApplication.trips(applicationContext).repairStamp()
    }

    private fun checkBusinessRepair() {
        if (!businessWorker.isWaitingForRepair() || !checkingRepair.compareAndSet(false, true)) return
        startupExecutor.execute {
            try {
                if (businessWorkerFailure == null) return@execute
                val previous = failedStorageStamp
                if (storageStamp() == previous || !running.get() || settings.isUserShutdownRequested()) return@execute
                businessStore.pendingBusinessInputs(1)
                BydCollectorApplication.trips(applicationContext).pendingBusinessPage()
                if (failedStorageStamp === previous && businessWorker.resumeAfterRepair()) {
                    recordStartupEvent("business_repair_resume", "Reopened or migrated storage, retrying pending input")
                }
            } catch (error: Exception) {
                recordStartupEvent("business_repair_check", error.diagnosticDetail())
            } finally {
                checkingRepair.set(false)
            }
        }
    }

    private fun recordBusinessInputFault(error: Throwable) {
        if (CallbackNormalizationWorker.isPersistentSqliteFault(error)) {
            failedStorageStamp = runCatching { storageStamp() }.onFailure(error::addSuppressed).getOrNull()
            val first = runCatching { businessStore.pendingBusinessInputs(1).firstOrNull()?.id }
                .onFailure(error::addSuppressed).getOrNull()
            val checkpoint = runCatching { businessStore.completedBusinessInputId() }
                .onFailure(error::addSuppressed).getOrNull()
            businessWorkerFailure = "stream=4 generation=$businessGeneration first=$first checkpoint=$checkpoint " +
                "last_progress_ms=$lastBusinessProgressMs cause=${error.javaClass.name}"
            recordStartupEvent("business_worker_blocked", error.diagnosticDetail(businessWorkerFailure.orEmpty()))
        }
        // Trips and Telegram processing can stall after telemetry collection has succeeded.
        // Keep the failure in diagnostics without reclassifying the collection queue.
        val pending = if (CallbackNormalizationWorker.isPersistentSqliteFault(error))
            "Business input remains pending; schema/constraint repair and worker restart required"
        else "Business input remains pending"
        store.recordEvent("business_input_error", pending, error.diagnosticDetail())
    }

    private fun mainCollectionQueueState(): com.bydcollector.collector.data.callback.CallbackQueueState? {
        if (!::mainCallbackIntake.isInitialized) return null
        val fault = mainPollFailure.get()?.let { "${it.category}: ${it.errorMessage.orEmpty()}" }
            ?: mainNormalizationFault
        return if (fault != null) com.bydcollector.collector.data.callback.CallbackQueueState(
            com.bydcollector.collector.data.callback.CallbackQueuePhase.ERROR, fault)
        else mainCallbackIntake.snapshotQueueState()
    }

    private fun reportKpiDiagnosticsIfDue() {
        val now = SystemClock.elapsedRealtime()
        if (lastKpiDiagnosticMs != Long.MIN_VALUE && now - lastKpiDiagnosticMs < 30_000L) return
        lastKpiDiagnosticMs = now
        val detail = "power_on=$kpiPowerOn interactive=$kpiInteractive live=$kpiLiveMode " +
            "source_status=$kpiFallbackReason " +
            "mailbox_snapshots=${kpiMailboxSnapshots.getAndSet(0L)} " +
            "ui_publications=${kpiUiPublications.getAndSet(0L)} " +
            "held_fields=${kpiFreshness.observations().size} validity=source_events"
        queueKpiDiagnostic("kpi_runtime_summary", detail)
    }

    private fun requestEcMeanRefresh(): Boolean {
        if (!startupCollectionGate.open) return false
        if (!::ecCurrentMeanProvider.isInitialized || !ecCurrentMeanProvider.refreshAsync()) return false
        ecMeanRefreshRequestedAtElapsedMs = SystemClock.elapsedRealtime()
        return true
    }

    private fun closeEcMeanProvider() {
        if (::ecCurrentMeanProvider.isInitialized) ecCurrentMeanProvider.close()
    }

    private fun ensureEcMeanProviderOpen() {
        if (!::ecCurrentMeanProvider.isInitialized ||
            ecCurrentMeanProvider.snapshot().status == EcMeanStatus.CLOSED
        ) {
            ecCurrentMeanProvider = EcCurrentMeanProvider()
            ecMeanRefreshRequestedAtElapsedMs = Long.MIN_VALUE
            requestEcMeanRefresh()
        }
    }

    private fun queueKpiDiagnostic(event: String, detail: String) {
        if (!kpiDiagnosticQueued.compareAndSet(false, true)) return
        try {
            dashboardMetricsExecutor.execute {
                try {
                    runCatching { store.recordEvent(event, "Independent KPI runtime", detail) }
                        .onFailure { Log.w(TAG, "KPI diagnostic unavailable", it) }
                } finally { kpiDiagnosticQueued.set(false) }
            }
        } catch (_: RejectedExecutionException) { kpiDiagnosticQueued.set(false) }
    }

    private fun signalKpiWorker() {
        synchronized(kpiWakeLock) {
            kpiWakeRevision++
            kpiWakeLock.notifyAll()
        }
    }

    private fun kpiWakeRevision(): Long = synchronized(kpiWakeLock) { kpiWakeRevision }

    private fun awaitKpiWorkerWake(observedRevision: Long, timeoutMs: Long) {
        if (timeoutMs <= 0L) return
        synchronized(kpiWakeLock) {
            if (kpiWakeRevision == observedRevision) kpiWakeLock.wait(timeoutMs)
        }
    }

    private fun invalidateKpiUiSources(): Long {
        val generation = kpiUiGeneration.incrementAndGet()
        synchronized(kpiPendingLock) {
            pendingKpiObservations.clear()
            pendingKpiUiGeneration = generation
            kpiIngestScheduled = false
        }
        mainHandler.removeCallbacks(kpiIngestTask)
        mainHandler.post {
            if (generation != kpiUiGeneration.get()) return@post
            kpiFreshness.clear()
            cancelKpiFrame()
            mainHandler.removeCallbacks(kpiPublishTask)
            kpiPublishScheduled = false
            lastKpiPublishAtMs = Long.MIN_VALUE
            if (kpiPowerOn) scheduleKpiPublication()
        }
        signalKpiWorker()
        return generation
    }

    private fun applyKpiSourceUpdate(update: KpiSourceUpdate, runtimeGeneration: Long): Long {
        val generation = if (update.helperGenerationChanged) invalidateKpiUiSources() else kpiUiGeneration.get()
        if (update.powerStateChanged) {
            commandPowerSource = update.powerState
            val level = update.powerState?.level
            val on = level != null && level > 0
            val changed = on != kpiPowerOn
            kpiPowerOn = on
            mainHandler.post {
                if (generation != kpiUiGeneration.get() || !isKpiRuntimeCurrent(runtimeGeneration)) return@post
                val power = update.powerState
                (applicationContext as BydCollectorApplication).updateRuntime.onVehiclePowerChanged(level,
                    "kpi boot=${power?.helperBootId} helper=${power?.helperGeneration} epoch=${power?.sourceEpoch} " +
                        "sequence=${power?.sourceRecordSequence} kind=${power?.sourceKind} " +
                        "reason=${power?.lossReason ?: update.sourceLosses.firstOrNull()?.reason ?: "source_update"}")
                if (level == null && ::dashboardUiStateStore.isInitialized) dashboardUiStateStore.clearVehicleKpis()
                if (level != null && settings.observeHaPower(level.toLong())) {
                    val demand = settings.runtimeDemand()
                    if (!demand.mqtt && mqttConnection.owned) stopMqttExport(manualStop = false)
                    if (!demand.influx && influxConnection.owned) stopInfluxExport(manualStop = false)
                }
                if (changed) {
                    kpiModeTask.run()
                    if (on) requestEcMeanRefresh()
                }
            }
            signalKpiWorker()
        }
        if (update.sourceLosses.isNotEmpty()) queueKpiDiagnostic("kpi_source_lost",
            update.sourceLosses.joinToString("; ") { it.toString() })
        queueDashboardVehicleKpis(update.observations, generation, update.invalidatedFieldKeys)
        return generation
    }

    private fun queueDashboardVehicleKpis(
        observations: List<NormalizedObservation>,
        sourceGeneration: Long = kpiUiGeneration.get(),
        invalidatedFieldKeys: Set<String> = emptySet()
    ) {
        if ((observations.isEmpty() && invalidatedFieldKeys.isEmpty()) ||
            sourceGeneration != kpiUiGeneration.get() || settings.isUserShutdownRequested()
        ) return
        synchronized(kpiPendingLock) {
            if (sourceGeneration != kpiUiGeneration.get()) return
            if (pendingKpiUiGeneration != sourceGeneration) {
                pendingKpiObservations.clear()
                pendingKpiUiGeneration = sourceGeneration
            }
            invalidatedFieldKeys.forEach { pendingKpiObservations[it] = null }
            observations.forEach { incoming ->
                val key = incoming.field.fieldKey
                val previous = pendingKpiObservations[key]
                val oldStamp = previous?.sourceStamp
                val newStamp = incoming.sourceStamp
                if (oldStamp != null && newStamp != null) {
                    when (NormalizedSourceOrdering.compare(newStamp, oldStamp, LivePollSource.liveBootId)) {
                        NormalizedSourceOrder.OLDER, NormalizedSourceOrder.EQUAL -> return@forEach
                        NormalizedSourceOrder.INCOMPARABLE -> if (newStamp.elapsedMs <= oldStamp.elapsedMs) return@forEach
                        NormalizedSourceOrder.NEWER -> Unit
                    }
                } else if (oldStamp != null && newStamp == null) {
                    return@forEach
                }
                pendingKpiObservations[key] = incoming
            }
            if (pendingKpiObservations.isNotEmpty() && !kpiIngestScheduled) {
                kpiIngestScheduled = true
                mainHandler.post(kpiIngestTask)
            }
        }
    }

    private fun cancelKpiFrame() {
        if (kpiFrameScheduled) kpiChoreographer.removeFrameCallback(kpiFrameCallback)
        kpiFrameScheduled = false
    }

    private fun scheduleKpiPublication() {
        if (!running.get() || !kpiPowerOn || !kpiInteractive || settings.isUserShutdownRequested()) return
        if (KpiUiVisibility.visible) {
            mainHandler.removeCallbacks(kpiPublishTask)
            kpiPublishScheduled = false
            if (!kpiFrameScheduled) {
                kpiFrameScheduled = true
                kpiChoreographer.postFrameCallback(kpiFrameCallback)
            }
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        if (lastKpiPublishAtMs == Long.MIN_VALUE || nowMs - lastKpiPublishAtMs >= KPI_PUBLISH_INTERVAL_MS) {
            mainHandler.removeCallbacks(kpiPublishTask)
            kpiPublishScheduled = false
            publishVehicleKpisNow()
        } else if (!kpiPublishScheduled) {
            kpiPublishScheduled = true
            mainHandler.postDelayed(kpiPublishTask, KPI_PUBLISH_INTERVAL_MS - (nowMs - lastKpiPublishAtMs))
        }
    }

    private fun publishVehicleKpisNow() {
        if (!running.get() || !kpiPowerOn || !kpiInteractive || settings.isUserShutdownRequested()) return
        val nowMs = SystemClock.elapsedRealtime()
        val observations = kpiFreshness.observations()
        val ecMeanKwhPer100Km = ecCurrentMeanProvider.snapshot().meanKwhPer100Km
        val rangeEstimate = VehicleKpiMapper.rangeEstimateFromObservations(observations, ecMeanKwhPer100Km)
        val rangeDecision = rangeEstimate.source to rangeEstimate.fallbackReason
        if (rangeDecision != lastKpiRangeDecision) {
            lastKpiRangeDecision = rangeDecision
            queueKpiDiagnostic(
                "kpi_range_source",
                "source=${rangeEstimate.source.name.lowercase()} reason=${rangeEstimate.fallbackReason?.name?.lowercase() ?: "none"}"
            )
        }
        lastKpiPublishAtMs = nowMs
        kpiUiPublications.incrementAndGet()
        dashboardUiStateStore.publishVehicleKpis(
            VehicleKpiMapper.fromObservations(observations, VehicleKpiLanguage.UK, ecMeanKwhPer100Km),
            VehicleKpiMapper.fromObservations(observations, VehicleKpiLanguage.EN, ecMeanKwhPer100Km)
        )
    }

    private fun clearDashboardVehicleKpis() {
        if (!::dashboardUiStateStore.isInitialized) return
        cancelKpiFrame()
        mainHandler.removeCallbacks(kpiModeTask)
        val generation = kpiUiGeneration.incrementAndGet()
        synchronized(kpiPendingLock) {
            pendingKpiObservations.clear()
            pendingKpiUiGeneration = generation
            kpiIngestScheduled = false
        }
        mainHandler.removeCallbacks(kpiIngestTask)
        mainHandler.removeCallbacks(kpiPublishTask)
        kpiPublishScheduled = false
        lastKpiPublishAtMs = Long.MIN_VALUE
        kpiFreshness.clear()
        dashboardUiStateStore.clearVehicleKpis()
    }

    private fun startKpiWorker() {
        if (kpiWorker?.isAlive == true) return
        ensureEcMeanProviderOpen()
        if (!kpiVisibilityListenerAttached) {
            androidx.core.content.ContextCompat.registerReceiver(this, kpiScreenReceiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
            KpiUiVisibility.addListener(kpiVisibilityListener)
            kpiVisibilityListenerAttached = true
        }
        val generation = kpiRuntimeGeneration.incrementAndGet()
        (applicationContext as BydCollectorApplication).updateRuntime.onVehiclePowerChanged(null, "kpi_started")
        val worker = Thread({ runKpiLoop(generation) }, "byd-kpi-reader").apply { isDaemon = true }
        kpiWorker = worker
        worker.start()
        signalKpiWorker()
    }

    private fun runKpiLoop(generation: Long) {
        val helper = DirectVehicleHelperClient()
        val launcher = DirectTelemetryClient(applicationContext, helper = helper,
            expectedOwnerMode = DirectHelperOwnerMode.APP_GAP_SPOOL, ensureStreamReady = { true })
        val sourceBuffer = KpiLiveSourceBuffer()
        var pendingSourceUpdate: KpiSourceUpdate? = null
        fun applySourceUpdate(update: KpiSourceUpdate) {
            pendingSourceUpdate = update
            applyKpiSourceUpdate(update, generation)
            pendingSourceUpdate = null
        }
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val helperWasReady = AtomicBoolean(false)
        var callbackWorker: KpiCallbackDrainWorker? = null
        var lastFault: String? = null
        var lastFaultAt = Long.MIN_VALUE
        var observedEcMeanSnapshot = ecCurrentMeanProvider.snapshot()
        try {
            callbackWorker = KpiCallbackDrainWorker(
                helper = helper,
                onSubscription = { result ->
                    if (isKpiRuntimeCurrent(generation)) {
                        kpiFallbackReason = result.listenerError?.take(256) ?: "listener_${result.listenerStatus}"
                        pendingSourceUpdate = null
                        applySourceUpdate(sourceBuffer.acceptSubscription(
                            result.helperBootId, result.helperGeneration, result.listenerStatus))
                    }
                },
                onSnapshot = { snapshot ->
                    if (isKpiRuntimeCurrent(generation)) {
                        pendingSourceUpdate?.let(::applySourceUpdate)
                        kpiFallbackReason = snapshot.listenerError?.take(256) ?: "listener_${snapshot.listenerStatus}"
                        applySourceUpdate(sourceBuffer.acceptMailbox(snapshot, SystemClock.elapsedRealtime()))
                        kpiMailboxSnapshots.incrementAndGet()
                    }
                },
                onListenerStatus = { status ->
                    kpiFallbackReason = "listener_$status"
                },
                onTransportLoss = { reason ->
                    if (isKpiRuntimeCurrent(generation)) {
                        kpiFallbackReason = reason.take(256)
                        queueKpiDiagnostic("kpi_transport_error", reason)
                        helperWasReady.set(false)
                        signalKpiWorker()
                    }
                },
                onConsumerFailure = { reason ->
                    if (isKpiRuntimeCurrent(generation)) {
                        kpiFallbackReason = reason.take(256)
                        queueKpiDiagnostic("kpi_consumer_error", reason)
                    }
                },
                onCleanupDiagnostic = { event, detail ->
                    // Cleanup outlives the KPI generation and must not be coalesced away.
                    store.recordEvent(event, "KPI subscription cleanup", detail)
                },
                onConfirmedSourceLoss = { loss ->
                    if (isKpiRuntimeCurrent(generation)) {
                        pendingSourceUpdate = null
                        applySourceUpdate(sourceBuffer.confirmedHelperDeath(
                            loss.helperBootId, loss.helperGeneration, loss.reason ?: "helper_binder_died",
                            loss.diagnostic, requireNotNull(loss.observedWallMs),
                            requireNotNull(loss.observedElapsedMs)))
                        helperWasReady.set(false)
                        signalKpiWorker()
                    }
                }
            ).also { it.start(); it.setActive(true) }
            kpiDrainWorker = callbackWorker
            while (isKpiRuntimeCurrent(generation)) {
                val observedWakeRevision = kpiWakeRevision()
                try {
                    if (!helperWasReady.get()) {
                        val launchFailure = launcher.ensureHelperReady()
                        if (launchFailure != null) error("${launchFailure.category}: ${launchFailure.message}")
                        com.bydcollector.collector.apn3.Apn3Client.wake()
                        helperWasReady.set(true)
                        callbackWorker?.requestReconnect()
                    }
                    val interactive = powerManager.isInteractive
                    val live = kpiPowerOn && interactive && KpiUiVisibility.visible
                    if (interactive != kpiInteractive || live != kpiLiveMode) {
                        kpiInteractive = interactive
                        kpiLiveMode = live
                        mainHandler.post(kpiModeTask)
                    }
                    val nowElapsed = SystemClock.elapsedRealtime()
                    if (kpiPowerOn || settings.isTelegramEnabled()) {
                        val lastRefresh = ecMeanRefreshRequestedAtElapsedMs
                        if (lastRefresh == Long.MIN_VALUE || nowElapsed - lastRefresh >= EC_MEAN_MAX_AGE_MS) {
                            requestEcMeanRefresh()
                        }
                    }
                    val ecSnapshot = ecCurrentMeanProvider.snapshot()
                    if (ecSnapshot.meanKwhPer100Km != observedEcMeanSnapshot.meanKwhPer100Km ||
                        ecSnapshot.status != observedEcMeanSnapshot.status ||
                        ecSnapshot.sourcePath != observedEcMeanSnapshot.sourcePath
                    ) {
                        observedEcMeanSnapshot = ecSnapshot
                        mainHandler.post {
                            if (isKpiRuntimeCurrent(generation) && kpiFreshness.observations().isNotEmpty()) {
                                scheduleKpiPublication()
                            }
                        }
                    }
                    lastFault = null
                    // Only a local EC-mean refresh deadline. Native reads are helper initial/recovery events.
                    awaitKpiWorkerWake(observedWakeRevision, EC_MEAN_MAX_AGE_MS.coerceAtMost(30_000L))
                } catch (interrupted: InterruptedException) {
                    throw interrupted
                } catch (error: Exception) {
                    helperWasReady.set(false)
                    val detail = error.diagnosticDetail()
                    val now = SystemClock.elapsedRealtime()
                    if (detail != lastFault || lastFaultAt == Long.MIN_VALUE || now - lastFaultAt >= 30_000L) {
                        kpiFallbackReason = detail.take(256)
                        queueKpiDiagnostic("kpi_reader_error", detail)
                        lastFault = detail
                        lastFaultAt = now
                    }
                    awaitKpiWorkerWake(observedWakeRevision, 2_000L)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            val stoppedGeneration = if (kpiRuntimeGeneration.compareAndSet(generation, generation + 1L)) generation + 1L else null
            mainHandler.post {
                if (stoppedGeneration != null && isKpiRuntimeCurrent(stoppedGeneration)) {
                    (applicationContext as BydCollectorApplication).updateRuntime.onVehiclePowerChanged(null, "kpi_stopped")
                }
            }
            kpiLiveMode = false
            kpiInteractive = false
            callbackWorker?.setActive(false)
            if (callbackWorker?.closeAndJoin(0L) == true && kpiDrainWorker === callbackWorker) kpiDrainWorker = null
            if (kpiWorker === Thread.currentThread()) kpiWorker = null
        }
    }

    private fun isKpiRuntimeCurrent(generation: Long): Boolean = running.get() &&
        generation == kpiRuntimeGeneration.get() && !settings.isUserShutdownRequested()

    private fun requestDashboardMetricsRefresh() {
        if (!startupCollectionGate.open) return
        (applicationContext as BydCollectorApplication).requestDashboardMetricsRefresh()
    }

    private fun scheduleDatabaseFootprintRefresh(force: Boolean) {
        if (!startupCollectionGate.open) return
        if (!::dashboardUiStateStore.isInitialized) return
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && nowMs - lastDatabaseFootprintAtMs < DATABASE_FOOTPRINT_INTERVAL_MS) return
        if (!databaseFootprintQueued.compareAndSet(false, true)) return
        val generation = dashboardMetricsGeneration.get()
        try {
            dashboardMetricsExecutor.execute {
                try {
                    val mainBytes = sqliteFootprintBytes(applicationContext.getDatabasePath(com.bydcollector.collector.data.local.TelemetryDatabaseHelper.DATABASE_NAME))
                    val debugBytes = sqliteFootprintBytes(DirectDebugDatabaseResolver.databaseFile(applicationContext))
                    val tripsBytes = sqliteFootprintBytes(applicationContext.getDatabasePath(com.bydcollector.collector.data.trips.TripDatabaseHelper.DATABASE_NAME))
                    if (generation == dashboardMetricsGeneration.get()) {
                        dashboardUiStateStore.publishDatabaseFootprints(mainBytes, debugBytes, tripsBytes)
                        lastDatabaseFootprintAtMs = SystemClock.elapsedRealtime()
                    }
                } finally {
                    databaseFootprintQueued.set(false)
                }
            }
        } catch (error: RejectedExecutionException) {
            databaseFootprintQueued.set(false)
            Log.w(TAG, "Dashboard database-footprint refresh rejected", error)
        }
    }

    private fun requestIntegrationQueueRefresh() {
        (applicationContext as BydCollectorApplication).requestDashboardQueueMetricsRefresh()
    }

    private fun scheduleIntegrationDashboardRefresh(refreshCounts: Boolean = true) {
        if (!startupCollectionGate.open) return
        if (!::dashboardStateProvider.isInitialized) return
        if (refreshCounts) (applicationContext as BydCollectorApplication).requestDashboardMetricsRefresh()
        integrationDashboardReadRevision.incrementAndGet()
        if (!integrationDashboardRefreshQueued.compareAndSet(false, true)) {
            integrationDashboardRefreshPending.set(true)
            return
        }
        val generation = dashboardMetricsGeneration.get()
        try {
            dashboardMetricsExecutor.execute {
                try {
                    if (generation != dashboardMetricsGeneration.get()) return@execute
                    val readRevision = integrationDashboardReadRevision.get()
                    val measuredAt = SystemClock.elapsedRealtime()
                    val storageGeneration = dashboardUiStateStore.storageGenerationSnapshot()
                    dashboardStateProvider.invalidateIntegrationRuntime()
                    val previous = dashboardUiStateStore.currentTab(AppTab.HA)
                        ?: dashboardUiStateStore.currentChrome()
                    val state = dashboardStateProvider.load(
                        profile = com.bydcollector.collector.ui.DashboardLoadProfile.HA,
                        previous = previous,
                        includePollHealth = false
                    )
                    if (generation == dashboardMetricsGeneration.get() &&
                        readRevision == integrationDashboardReadRevision.get()) {
                        dashboardUiStateStore.publishIntegrationRuntime(state, measuredAt, storageGeneration)
                    }
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Dashboard integration refresh failed", error)
                } finally {
                    integrationDashboardRefreshQueued.set(false)
                    if (integrationDashboardRefreshPending.getAndSet(false)) {
                        scheduleIntegrationDashboardRefresh(refreshCounts = false)
                    }
                }
            }
        } catch (error: RejectedExecutionException) {
            integrationDashboardRefreshQueued.set(false)
            integrationDashboardRefreshPending.set(false)
            Log.w(TAG, "Dashboard integration refresh rejected", error)
        }
    }

    private fun requestAccessSelfCheck(source: String) {
        AdbAuthorizationManager.request(
            context = applicationContext,
            store = store,
            source = source,
            mode = AccessCheckMode.NORMAL,
            helperOwnerMode = settings.mainHelperOwnerMode()
        )
    }

    private fun reconcileAccessSelfCheckSchedule() {
        if (!settings.hasActiveAccessWork()) {
            mainHandler.removeCallbacks(accessSelfCheckTask)
            accessSelfCheckScheduled = false
            return
        }
        scheduleAccessSelfCheck()
    }

    private fun scheduleAccessSelfCheck() {
        if (accessSelfCheckScheduled) return
        accessSelfCheckScheduled = true
        mainHandler.postDelayed(accessSelfCheckTask, ACCESS_SELF_CHECK_INTERVAL_MS)
    }

    private data class DetachedMaintenanceRuntime(
        val mainPoller: TelemetryPoller? = null,
        val debugPoller: DirectDebugRoundRobinPoller? = null,
        val openedSessionId: Long? = null,
        val secondaryWasRunning: Boolean = false,
        val mainWasRunning: Boolean = false
    )

    private fun stopRuntimeForMaintenance(operation: DbMaintenanceOperation) {
        check(!isRuntimeOwner()) { "Database maintenance must not wait for workers on the main handler" }
        if (operation != DbMaintenanceOperation.DEBUG_ARCHIVE) {
            mainBusinessProjectionWorker.requestStopAfterCurrentPage()
            check(mainBusinessProjectionWorker.awaitStopped(2_000L)) { "Main business projection worker did not stop" }
        }
        val detached = runOnRuntimeOwnerBlocking {
            prepareRuntimeStopForMaintenance(operation)
        }
        maintenanceDetachedRuntime = detached
        if (detached.mainPoller?.awaitStopped(2_000L) == false) {
            maintenanceRuntimeRestoreAllowed.set(false)
            error("Main poller did not stop for database maintenance")
        }
        if (detached.debugPoller?.awaitTermination(2_000L) == false) {
            maintenanceRuntimeRestoreAllowed.set(false)
            error("Debug poller did not stop for database maintenance")
        }
        val intakeStopped = if (operation == DbMaintenanceOperation.DEBUG_ARCHIVE) {
            secondaryCallbackIntake.awaitStopped(2_000L)
        } else mainCallbackIntake.awaitStopped(2_000L) && callbackNormalizer.awaitStopped(2_000L)
        if (!intakeStopped) {
            maintenanceRuntimeRestoreAllowed.set(false)
            error("Callback workers did not stop for database maintenance")
        }
    }

    private fun drainRuntimeForMaintenance(operation: DbMaintenanceOperation) {
        val detached = checkNotNull(maintenanceDetachedRuntime) { "Collection stop was not completed" }
        if (operation == DbMaintenanceOperation.DEBUG_ARCHIVE) {
            prepareSecondaryArchive(detached.secondaryWasRunning)
            return
        }
        check(businessLegacyReady && businessUnavailable == null) { "Archive requires completed BUSINESS cutover" }
        prepareMainArchive(detached)
        do {
            maintenanceCoordinator.checkDrainCancelled(operation)
            val pending = store.normalizePendingCallbackPage(vehicleStateNormalizer)
            maintenanceCoordinator.reportDrainProgress(operation, if (pending.hasMore) null else 0,
                "нормалізація", "normalization", pending.processedCount > 0)
        } while (pending.hasMore)
        synchronized(businessDrainLock) {
            // Finish exactly the prefix already acquired before the archive, including undigested pages.
            val through = businessStore.businessDatabase().rawQuery(
                "SELECT MAX(id) FROM business_input_journal", null
            ).use { it.moveToFirst(); it.getLong(0) }
            while (businessStore.completedBusinessInputId() < through) {
                maintenanceCoordinator.checkDrainCancelled(operation)
                check(::tripRuntime.isInitialized && drainBusinessPageLocked(true, null) == true) {
                    "Archive waiting for unfinished BUSINESS inputs through $through"
                }
            }
            check(!businessStore.hasDeferredEnergy()) { "Archive waiting for deferred energy" }
            while (drainMainBusinessProjection(maintenance = true)) maintenanceCoordinator.checkDrainCancelled(operation)
            check(businessStore.mainBusinessProjections.next(store.businessInputGeneration()) == null)
        }
        detached.openedSessionId?.let { openedSessionId ->
            runCatching { store.endSession(openedSessionId, "database_maintenance") }
        }
        resetMqttExecutorForMaintenance()
        resetInfluxExecutorForMaintenance()
        resetKeepAliveSupervisorForMaintenance()
    }

    private fun resetKeepAliveSupervisorForMaintenance() {
        val previous = keepAliveSupervisor
        if (!previous.shutdownAndAwait(2_000L)) {
            maintenanceRuntimeRestoreAllowed.set(false)
            error("Keep-alive worker did not stop before database maintenance")
        }
        runOnRuntimeOwnerBlocking {
            requireRuntimeOwner()
            if (keepAliveSupervisor !== previous) {
                maintenanceRuntimeRestoreAllowed.set(false)
                error("Keep-alive supervisor changed during database maintenance")
            }
            keepAliveSupervisor = KeepAliveSupervisor(applicationContext, store)
        }
    }

    private fun prepareRuntimeStopForMaintenance(operation: DbMaintenanceOperation): DetachedMaintenanceRuntime {
        requireRuntimeOwner()
        if (operation == DbMaintenanceOperation.DEBUG_ARCHIVE) {
            mainHandler.removeCallbacks(debugStartRetryTask)
            debugStartRetryScheduled = false
            secondaryCallbackIntake.requestStopAfterCurrentBatch()
            val stopGeneration = debugWorkGeneration.incrementAndGet()
            val detachedDebugPoller = detachDebugPoller()
            val wasRunning = detachedDebugPoller?.isRunning() == true
            detachedDebugPoller?.requestStopAfterCurrentCycle("debug_database_maintenance")
            setDebugRuntime(DebugRuntimeStatus.STOPPING, generation = stopGeneration)
            setDebugRuntime(DebugRuntimeStatus.STOPPED)
            return DetachedMaintenanceRuntime(
                debugPoller = detachedDebugPoller,
                secondaryWasRunning = wasRunning
            )
        }

        cancelMqttRetry()
        mainStartGeneration.incrementAndGet()
        cancelInfluxRetry("maintenance")
        cancelTelegramTick()
        mainHandler.removeCallbacks(mainStartRetryTask)
        mainStartRetryScheduled = false
        mainCallbackIntake.requestStopAfterCurrentBatch()
        callbackNormalizer.requestStopAfterCurrentPage()
        DirectStreamController.releaseLease(CollectorHelperProtocol.STREAM_MAIN)
        if (mainRuntimeStatus != RuntimeActionStatus.STOPPED) setMainRuntime(RuntimeActionStatus.STOPPING)
        closeMainProjectionWindow()
        val wasRunning = poller.isRunning()
        poller.requestStopAfterCurrentCycle()
        val openedSessionId = sessionId
        sessionId = null
        mainPollingRunning.set(false)
        setMainRuntime(RuntimeActionStatus.STOPPED)
        mqttRuntimeActive.set(false)
        publishDashboardRuntimeFlags()
        return DetachedMaintenanceRuntime(
            mainPoller = poller,
            openedSessionId = openedSessionId,
            mainWasRunning = wasRunning
        )
    }

    private fun prepareMainArchive(detached: DetachedMaintenanceRuntime) {
        val operation = DbMaintenanceOperation.ARCHIVE
        val helper = DirectVehicleHelperClient()
        if (!detached.mainWasRunning) {
            check(!settings.isPollingEnabled() || settings.isMainManuallyStopped()) {
                "Main archive requires the enabled collector to be running; restart it before archiving"
            }
            check(DirectStreamController.setDesired(CollectorHelperProtocol.STREAM_MAIN, false)) {
                "Main archive could not quiesce the stopped helper stream"
            }
            // Stopped-stream transport is lease-protected. Do not turn collection on to inspect it.
            // Raw helper files stay intact and are replayed by the next explicitly started collector.
            maintenanceCoordinator.recordDrainWarning(
                "Main collection was stopped: any retained helper backlog remains outside this archive for the next collection start"
            )
            return
        }
        fenceArchiveStream(CollectorHelperProtocol.STREAM_MAIN)
        drainArchiveCallbacks(helper, operation, CollectorHelperProtocol.STREAM_MAIN)
        val archiveSession = checkNotNull(detached.openedSessionId) { "Main archive session is missing" }
        val replay = TelemetryWorkerReplayCoordinator(
            store = store,
            ensureHelper = { null }, // The exact stream has already acknowledged pause/fence.
            pendingSamples = helper::pendingWorkerSamples,
            acknowledgeSample = { identity, at ->
                helper.acknowledgeWorkerSample(identity, at).also { ack ->
                    if (ack.ok) maintenanceCoordinator.reportDrainProgress(operation, null,
                        "знімки телеметрії", "legacy snapshots", true)
                }
            },
            successfulPollObserver = createSuccessfulPollObserver(),
            isActive = { running.get() && !Thread.currentThread().isInterrupted }
        )
        replay.drainFencedTail(archiveSession) {
            maintenanceCoordinator.checkDrainCancelled(operation)
        }
        maintenanceCoordinator.reportDrainProgress(operation, 0, "знімки телеметрії", "legacy snapshots", false)
    }

    private fun fenceArchiveStream(stream: Int) {
        check(DirectStreamController.setConsumerReady(stream, true) {
            running.get() && !Thread.currentThread().isInterrupted
        }) { "Archive consumer readiness failed" }
        // A lost pause reply may still have paused the helper; restoration must attempt resume.
        archiveFenceRequested.set(stream)
        check(DirectStreamController.pauseAndFence(stream)) { "Archive pause/fence failed" }
    }

    private fun drainArchiveCallbacks(helper: DirectVehicleHelperClient, operation: DbMaintenanceOperation, stream: Int) {
        val status = helper.callbackSpoolStatus(stream)
        check(status.ok) { "Archive callback status unavailable: status=${status.status}; ${status.error}" }
        var remaining = status.takeIf { it.ok && it.liveRetainedBytes == 0L }?.readyBatches?.toLong()
        val drain = callbackDrain(helper, stream)
        while (true) {
            maintenanceCoordinator.checkDrainCancelled(operation)
            maintenanceCoordinator.reportDrainProgress(operation, remaining, "callback-пакети", "callback batches", false)
            val result = drain.drain(maxBatches = 1)
            check(result.blockedReason == null) { result.blockedReason ?: "Archive callback replay failed" }
            if (result.drained) {
                maintenanceCoordinator.reportDrainProgress(operation, 0, "callback-пакети", "callback batches", false)
                return
            }
            check(result.kind == com.bydcollector.collector.data.callback.CallbackDrainKind.PROGRESS) {
                "Archive callback replay did not progress"
            }
            remaining = remaining?.minus(1)?.coerceAtLeast(0L)
            maintenanceCoordinator.reportDrainProgress(operation, remaining, "callback-пакети", "callback batches", true)
        }
    }

    private fun prepareSecondaryArchive(wasRunning: Boolean) {
        val helper = DirectVehicleHelperClient()
        if (!wasRunning) {
            check(!settings.isDebugPollingEnabled() || settings.isDebugManuallyStopped()) {
                "Secondary archive requires the enabled collector to be running; restart it before archiving"
            }
            check(DirectStreamController.setDesired(CollectorHelperProtocol.STREAM_SECONDARY, false)) {
                "Secondary archive could not quiesce the stopped helper stream"
            }
            val backlog = helper.secondarySpoolStatus()
            check(backlog.ok) {
                "Secondary archive cannot prove the stopped backlog is empty: ${backlog.error ?: backlog.status}"
            }
            check(!backlog.pending) {
                "Secondary archive blocked by retained backlog; Start secondary collection to drain it first"
            }
            val callbackBacklog = helper.callbackSpoolStatus(CollectorHelperProtocol.STREAM_SECONDARY)
            check(callbackBacklog.ok && callbackBacklog.readyBatches == 0 && callbackBacklog.liveRetainedBytes == 0L) {
                "Secondary archive blocked by callback backlog or unavailable status: " +
                    "status=${callbackBacklog.status}; ${callbackBacklog.error}; Start secondary collection first"
            }
            return
        }

        fenceArchiveStream(CollectorHelperProtocol.STREAM_SECONDARY)
        val operation = DbMaintenanceOperation.DEBUG_ARCHIVE
        val catalogStatus = helper.secondarySpoolStatus()
        val catalogVersion = checkNotNull(catalogStatus.catalogVersion) {
            "Secondary catalog negotiation failed: ${catalogStatus.error ?: catalogStatus.status}"
        }
        val expectedCatalogCount = checkNotNull(DirectDebugParameterAsset.parameterCountForCatalog(catalogVersion)) {
            "Unsupported secondary catalog from helper: $catalogVersion"
        }
        check(catalogStatus.catalogFieldCount == expectedCatalogCount) {
            "Secondary catalog count mismatch: version=$catalogVersion expected=$expectedCatalogCount " +
                "actual=${catalogStatus.catalogFieldCount}"
        }
        val parameters = DirectDebugParameterAsset.loadForCatalog(applicationContext, catalogVersion)
        check(parameters.size == catalogStatus.catalogFieldCount) {
            "Secondary catalog asset mismatch: version=$catalogVersion expected=${catalogStatus.catalogFieldCount} " +
                "actual=${parameters.size}"
        }
        val archiveSessionId = debugStore.openSession(parameters, parameters.size, catalogVersion)
        try {
            drainArchiveCallbacks(helper, operation, CollectorHelperProtocol.STREAM_SECONDARY)
            var remaining = helper.secondarySpoolStatus().takeIf { it.ok && !it.inFlight }?.readyRecords?.toLong()
            fun progress(affected: Int) {
                remaining = remaining?.minus(affected)?.coerceAtLeast(0L)
                maintenanceCoordinator.reportDrainProgress(operation, remaining, "вторинні записи", "secondary records", affected > 0)
            }
            progress(0)
            val replay = SecondaryReplayCoordinator(
                fetchPage = { descriptor, offset, limit ->
                    maintenanceCoordinator.checkDrainCancelled(operation)
                    helper.secondarySpoolPage(descriptor, offset, limit)
                },
                acknowledge = { descriptor ->
                    helper.acknowledgeSecondarySpool(descriptor).also { if (it.ok) progress(it.affected) }
                },
                quarantine = { descriptor, reason ->
                    helper.quarantineSecondarySpool(descriptor, reason).also { if (it.ok) progress(it.affected) }
                },
                importRecord = { record, digest ->
                    debugStore.importSecondaryRecord(archiveSessionId, record, digest)
                }
            ).drain()
            check(replay.drained) { replay.blockedReason ?: "Secondary archive replay did not drain" }
            maintenanceCoordinator.reportDrainProgress(operation, 0, "вторинні записи", "secondary records", false)
        } finally {
            debugStore.endSession(archiveSessionId, "debug_database_maintenance")
        }
    }

    private fun restoreRuntimeAfterMaintenance(operation: DbMaintenanceOperation, snapshot: RuntimeSnapshot) {
        requireRuntimeOwner()
        settings.storageCutoverJournal()?.let { journal ->
            // A retry must not consume transferred receipts before restart recovery settles the journal.
            if ((journal.family == DirectDebugDatabaseHelper.SCHEMA_FAMILY) ==
                (operation == DbMaintenanceOperation.DEBUG_ARCHIVE)) return
        }
        restoringRuntime.set(true)
        try {
            if (settings.isUserShutdownRequested()) {
                // Keep the user's configured behavior intact; the shutdown coordinator owns teardown.
                return
            }
            if (operation == DbMaintenanceOperation.DEBUG_ARCHIVE) {
                if (
                    snapshot.debugRunning &&
                    settings.isDebugPollingEnabled() &&
                    !settings.isDebugManuallyStopped()
                ) {
                    startDebugIfNeeded(DEBUG_REASON_AUTOSTART)
                }
                return
            }
            if (!deferredEnergyWorker.isRunning()) check(deferredEnergyWorker.start())
            startKpiWorker()
            settings.setPollingEnabled(snapshot.mainEnabled)
            settings.setMqttEnabled(snapshot.mqttEnabled)
            settings.setInfluxEnabled(snapshot.influxEnabled)
            settings.setTelegramEnabled(snapshot.telegramEnabled)
            val collectionRuntimeRestored = snapshot.mainEnabled || settings.isDebugPollingEnabled() ||
                settings.keepAliveConfig().anyEnabled || snapshot.telegramEnabled
            if (collectionRuntimeRestored) {
                reconcileCollection()
            }
            if (snapshot.mqttEnabled && !settings.isMqttManuallyStopped()) startMqttExport(clearManualStop = false)
            if (
                snapshot.influxEnabled &&
                !settings.isInfluxManuallyStopped() &&
                !collectionRuntimeRestored
            ) startInfluxExport(clearManualStop = false)
            if (!snapshot.mqttEnabled && !snapshot.influxEnabled) stopIfNoActiveRuntime()
        } finally {
            restoringRuntime.set(false)
        }
    }

    private fun rebuildStoreBackedRuntime(newStore: TelemetryStore) {
        requireRuntimeOwner()
        dashboardMetricsGeneration.incrementAndGet()
        dashboardUiStateStore.invalidateRowCounts()
        store = newStore
        projectionWindowKnownClosed = true
        store.useExternalBusinessOwner()
        refreshMainHandoff(if (businessUnavailable == null) businessStore else null)
        settings = CollectorSettings(applicationContext, store)
        dashboardStateProvider = DashboardStateProvider(applicationContext, { store }, settings)
        keepAliveSupervisor.shutdown()
        keepAliveSupervisor = KeepAliveSupervisor(applicationContext, store)
        mqttCoordinator = createMqttCoordinator(processMqttClientFacade)
        influxCoordinator = createInfluxCoordinator()
        telegramCoordinator = createTelegramCoordinator()
        poller = createTelemetryPoller()
        // Workers resume only after the cutover journal has been safely settled.
        lastDatabaseFootprintAtMs = Long.MIN_VALUE
        requestDashboardMetricsRefresh()
        scheduleDatabaseFootprintRefresh(force = true)
        scheduleIntegrationDashboardRefresh()
    }

    private fun rebindDebugStoreAfterMaintenance(newStore: DirectDebugStore, storageReady: Boolean) {
        requireRuntimeOwner()
        debugStore = newStore
        debugStorageReady = storageReady
        (applicationContext as BydCollectorApplication).setDebugStorageReadyAfterMaintenance(debugStorageReady)
        dashboardMetricsGeneration.incrementAndGet()
        dashboardUiStateStore.invalidateRowCounts()
        lastDatabaseFootprintAtMs = Long.MIN_VALUE
        requestDashboardMetricsRefresh()
        scheduleDatabaseFootprintRefresh(force = true)
    }

    private fun acquireWakeLock() {
        requireRuntimeOwner()
        val current = wakeLock
        if (current?.isHeld == true) return

        //uses a partial wake lock because dilink may keep the tablet alive while still idling app threads
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "bydcollector:collection"
        )
        wakeLock?.setReferenceCounted(false)
        wakeLock?.acquire()
        store.recordEvent("wake_lock_acquired", "Collector partial wake lock acquired")
    }

    private fun releaseWakeLock() {
        requireRuntimeOwner()
        val current = wakeLock
        if (current?.isHeld == true) {
            current.release()
            store.recordEvent("wake_lock_released", "Collector partial wake lock released")
        }
        wakeLock = null
    }

    private fun handlePollCycleResult(result: com.bydcollector.collector.data.polling.PollCycleResult) {
        if (result.pollRowsPersisted > 0L) scheduleDatabaseFootprintRefresh(force = false)
        // Busy transport is neither a fresh sample nor a collection failure.
        if (result.deferred) {
            // NoReadDue confirms a responsive getter, but says nothing about a failed DB write.
            if (result.nextDueDelayMs != null) mainPollFailure.get()?.let { previous ->
                if (previous.category != "db_write_error") mainPollFailure.compareAndSet(previous, null)
            }
            return
        }
        mainPollFailure.set(result.takeUnless { it.ok || it.fieldFailureOnly })
        if (result.fieldFailureOnly) return // Original raw failure and quality already persisted by the poll coordinator.
        val completedAt = DisplayTimeFormatter.formatNullable(result.timestamp ?: java.time.Instant.now().toString())
        val errorSummary = if (result.ok) null else PollingErrorSummaries.summary(result.category, result.errorMessage)
        dashboardUiStateStore.publishMainPollState(
            DashboardMainPollState(
                activeSessionId = sessionId,
                lastSuccessAt = if (result.ok) completedAt else dashboardUiStateStore.mainPollSnapshot()?.lastSuccessAt,
                lastError = errorSummary ?: dashboardUiStateStore.mainPollSnapshot()?.lastError,
                lastErrorAt = if (result.ok) dashboardUiStateStore.mainPollSnapshot()?.lastErrorAt else completedAt,
                lastPollStatus = if (result.ok) {
                    completedAt?.let { "ok at $it" } ?: "ok"
                } else {
                    completedAt?.let { "Polling error: $errorSummary at $it" } ?: "Polling error: $errorSummary"
                },
                elapsedMs = result.elapsedMs,
                requestCount = result.requestCount
            )
        )
        // A failed/pending cycle leaves the last valid KPI until its source-age deadline.
        val text = if (result.ok) {
            notificationText(
                mainEnabled = true,
                debugEnabled = isDebugPollerRunning(),
                keepAliveEnabled = settings.keepAliveConfig().anyEnabled,
                telegramEnabled = settings.isTelegramEnabled()
            )
        } else {
            "Polling error: ${PollingErrorSummaries.summary(result.category)}"
        }
        updateNotification(text)
        publishDashboardRuntimeFlags()
        publishStatusHeartbeat(result, force = !result.ok)
    }

    private fun publishChangedCategoriesAsync(categories: Set<String>) {
        if (categories.isEmpty()) return
        if (settings.isUserShutdownRequested() || !settings.isMqttEnabled()) return
        mqttRuntimeActive.set(true)
        //queues latest state for mqtt so transient broker outages do not lose the newest ha value
        executeMqtt("mqtt_changed_publish_error") {
            mqttCoordinator.queueChangedCategoriesAndFlush(categories, transfer = it)
        }
    }

    private fun startMqttExport(clearManualStop: Boolean = true) {
        if (mainUnavailable != null) { setMqttRuntime(RuntimeActionStatus.ERROR); return }
        if (settings.isUserShutdownRequested()) return
        if (!settings.runtimeDemand().mqtt) { if (!mqttRuntimeActive.get()) mqttConnection.release(); return }
        if (mqttConnection.stopping || mqttOfflineQueued.get()) return
        if (maintenanceBlocksRuntimeStart() ||
            (clearManualStop && (!settings.isMqttEnabled() || settings.isMqttManuallyStopped()))) {
            if (!mqttRuntimeActive.get()) mqttConnection.release()
            return
        }
        com.bydcollector.collector.ha.HaRunSession.process.start(com.bydcollector.collector.ha.HaExportChannel.MQTT)
        mqttConnection.reserve()
        mqttTerminalError = false
        mqttTransfer.advance()
        mqttCoordinator.resetStorageRecovery()
        if (clearManualStop) settings.setMqttManuallyStopped(false)
        settings.setMqttEnabled(true)
        setMqttRuntime(RuntimeActionStatus.STARTING)
        publishDashboardRuntimeFlags()
        ensureForegroundForChannel("MQTT export running")
        mqttRuntimeActive.set(true)
        executeMqtt("mqtt_start_error") {
            mqttCoordinator.startLiveExport(it)
        }
    }

    private fun stopMqttExport(manualStop: Boolean = true) {
        if (settings.isUserShutdownRequested()) return
        if (manualStop && settings.isMqttEnabled() && !settings.isMqttManuallyStopped()) return
        com.bydcollector.collector.ha.HaRunSession.process.stop(com.bydcollector.collector.ha.HaExportChannel.MQTT)
        mqttConnection.beginStop()
        mqttTransfer.advance()
        mqttCoordinator.resetStorageRecovery()
        setMqttRuntime(RuntimeActionStatus.STOPPING)
        if (manualStop) settings.setMqttManuallyStopped(true)
        cancelMqttRetry()
        settings.setMqttEnabled(false)
        publishDashboardRuntimeFlags()
        scheduleIntegrationDashboardRefresh()
        disconnectOfflineAsync()
        mqttRuntimeActive.set(false)
        if (!mqttOfflineQueued.get()) {
            if (mqttRuntimeStatus == RuntimeActionStatus.STOPPING) {
                mqttConnection.release()
                setMqttRuntime(RuntimeActionStatus.STOPPED)
            }
            stopIfNoActiveRuntime()
        }
    }

    private fun startInfluxExport(clearManualStop: Boolean = true) {
        if (mainUnavailable != null) { setInfluxRuntime(RuntimeActionStatus.ERROR); return }
        if (settings.isUserShutdownRequested()) return
        if (!settings.runtimeDemand().influx) { if (influxWorkInFlight.get() == 0) influxConnection.release(); return }
        if (influxConnection.stopping) return
        if (maintenanceBlocksRuntimeStart() ||
            (clearManualStop && (!settings.isInfluxEnabled() || settings.isInfluxManuallyStopped()))) {
            if (influxWorkInFlight.get() == 0) influxConnection.release()
            return
        }
        com.bydcollector.collector.ha.HaRunSession.process.start(com.bydcollector.collector.ha.HaExportChannel.INFLUX)
        influxConnection.reserve()
        influxTerminalError = false
        settings.setInfluxEnabled(true)
        if (!clearManualStop) {
            val workActive = influxRequestQueued.get() || influxWorkInFlight.get() > 0
            when (
                influxRecoveryAction(
                    sessionInitialized = influxCoordinator.sessionFrozen,
                    workActive = workActive,
                    retryScheduled = influxRetryScheduled
                )
            ) {
                InfluxRecoveryAction.PRESERVE -> return
                InfluxRecoveryAction.REQUEST_CYCLE -> {
                    requestInfluxCycle()
                    return
                }
                InfluxRecoveryAction.INITIALIZE -> Unit
            }
        }
        advanceInfluxGeneration()
        if (clearManualStop) settings.setInfluxManuallyStopped(false)
        setInfluxRuntime(RuntimeActionStatus.STARTING)
        publishDashboardRuntimeFlags()
        ensureForegroundForChannel("Influx export running")
        val submittedGeneration = influxWorkGeneration.get()
        val requestRevision = synchronized(influxQueueLock) {
            influxRequestRevision += 1
            influxRequestRevision
        }
        val coordinator = influxCoordinator
        val isCurrentRequest = {
            submittedGeneration == influxWorkGeneration.get() && influxCoordinator === coordinator
        }
        val represented = AtomicBoolean(false)
        val accepted = executeInflux(
            errorCategory = "influx_start_error",
            expectedGeneration = submittedGeneration,
            afterSettled = {
                if (represented.get()) {
                    postInfluxRetrySchedule(submittedGeneration, requestRevision)
                }
            }
        ) { transfer ->
            represented.set(true)
            if (clearManualStop) {
                coordinator.startExport(transfer, isCurrentRequest)
            } else {
                coordinator.resumeExport(transfer, isCurrentRequest)
            }
        }
        if (!accepted) stopIfNoActiveRuntime()
    }

    private fun maybeActivateTailscaleAfterHaFailure(channel: String) {
        if (HaTailscaleRuntime.current()?.enabled == true) return
        val endpoint = when (channel) {
            "mqtt" -> settings.mqttConfig(includeCredentials = false).let { HaEndpoint(channel, it.host, it.port) }
            "influx" -> settings.influxConfig(includeCredentials = false).let { HaEndpoint(channel, it.host, it.port) }
            else -> return
        }
        val decision = tailscaleGate.maybeActivate(endpoint)
        if (decision.category == "tailscale_activation_disabled") return
        store.recordEvent(
            category = decision.category,
            message = decision.message,
            detail = "channel=$channel host=${endpoint.host} port=${endpoint.port}"
        )
    }

    private fun scheduleTailscaleActivation(): com.bydcollector.collector.ha.TailscaleActivationResult {
        if (!tailscaleSequenceActive.compareAndSet(false, true)) {
            return com.bydcollector.collector.ha.TailscaleActivationResult(false, "tailscale_sequence_already_running")
        }
        return try {
            tailscaleExecutor.execute {
                try {
                    TailscaleActivator.runDelayedSequence(
                        isEnabled = { settings.isTailscaleActivationEnabled() && HaTailscaleRuntime.current()?.enabled != true },
                        sleeper = { Thread.sleep(it) },
                        launch = { TailscaleActivator.reactivate(applicationContext) },
                        restoreForeground = { target ->
                            TailscaleActivator.restoreForeground(applicationContext, target)
                        },
                        onEvent = { category, message ->
                            runCatching { store.recordEvent(category, message) }
                        }
                    )
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                } finally {
                    tailscaleSequenceActive.set(false)
                }
            }
            com.bydcollector.collector.ha.TailscaleActivationResult(true, "tailscale_activation_scheduled")
        } catch (error: RejectedExecutionException) {
            tailscaleSequenceActive.set(false)
            com.bydcollector.collector.ha.TailscaleActivationResult(
                false,
                "tailscale_sequence_rejected: ${error.message ?: "no message"}"
            )
        }
    }

    private fun ensureForegroundForChannel(text: String) {
        lastNotificationText = text
        startForeground(NOTIFICATION_ID, buildNotification(text))
        acquireWakeLock()
    }

    private fun stopInfluxExport(manualStop: Boolean = true) {
        if (manualStop && settings.isInfluxEnabled() && !settings.isInfluxManuallyStopped()) return
        com.bydcollector.collector.ha.HaRunSession.process.stop(com.bydcollector.collector.ha.HaExportChannel.INFLUX)
        recordInfluxGate("stopped")
        influxConnection.beginStop()
        advanceInfluxGeneration()
        setInfluxRuntime(RuntimeActionStatus.STOPPING)
        if (manualStop) settings.setInfluxManuallyStopped(true)
        settings.setInfluxEnabled(false)
        publishDashboardRuntimeFlags()
        scheduleIntegrationDashboardRefresh()
        queueInfluxStop(stopServiceWhenIdle = true)
    }

    private fun queueInfluxStop(stopServiceWhenIdle: Boolean = false) {
        cancelInfluxRetry()
        val accepted = executeInflux(
            errorCategory = "influx_stop_error",
            activateTailscaleOnFailure = false,
            isStop = true,
            afterComplete = {
                if (stopServiceWhenIdle) mainHandler.post {
                    stopIfNoActiveRuntime()
                }
            }
        ) {
            try {
                influxCoordinator.stopExport()
            } finally {
                mainHandler.post {
                    if (!settings.isInfluxEnabled()) influxConnection.release()
                    publishDashboardRuntimeFlags()
                }
            }
        }
        if (!accepted) influxConnection.stopSubmissionFailed()
    }

    private var mqttTerminalError = false
    private var influxTerminalError = false

    private fun finishMqttFailure(generation: Long, reason: String) {
        if (!running.get() || generation != mqttWorkGeneration.get() || mqttConnection.stopping) return
        mqttTerminalError = true
        settings.setMqttManuallyStopped(true)
        runCatching { store.recordEvent("mqtt_terminal_failure", "MQTT run ended", reason) }
        stopMqttExport(manualStop = false)
        setMqttRuntime(RuntimeActionStatus.ERROR)
    }

    private fun finishInfluxFailure(generation: Long, reason: String) {
        if (!running.get() || generation != influxWorkGeneration.get() || influxConnection.stopping) return
        influxTerminalError = true
        settings.setInfluxManuallyStopped(true)
        com.bydcollector.collector.ha.HaRunSession.process.stop(com.bydcollector.collector.ha.HaExportChannel.INFLUX)
        settings.setInfluxEnabled(false)
        influxConnection.beginStop()
        advanceInfluxGeneration()
        cancelInfluxRetry("terminal_failure")
        recordInfluxGate("terminal_failure", mapOf("category" to reason))
        setInfluxRuntime(RuntimeActionStatus.ERROR)
        releaseTerminalInfluxOwner()
    }

    private fun releaseTerminalInfluxOwner() {
        if (!influxTerminalError || !influxConnection.stopping || influxWorkInFlight.get() != 0) return
        // Every submitted task has settled; no new SQL operation is needed to unlock a broken database.
        influxCoordinator.endSession()
        synchronized(influxExecutorLock) {
            if (influxExecutor.isShutdown && running.get()) influxExecutor = namedSingleThreadExecutor("byd-influx")
        }
        influxConnection.release()
        publishDashboardRuntimeFlags()
        scheduleIntegrationDashboardRefresh()
    }

    private fun reconcileTelegramRuntime(unblockBlocked: Boolean = false) {
        if (maintenanceBlocksRuntimeStart()) return
        reconcileTelegramCommands()
        if (!settings.isTelegramEnabled()) {
            telegramRecoveryCoalescer.invalidate()
            if (!telegramDeliveryRuntime.hasInFlightDelivery) {
                cancelTelegramTick()
                val coordinator = telegramCoordinator
                if (coordinator == null) {
                    stopIfNoActiveRuntime()
                } else {
                    executeTelegram(
                        "telegram_reset_error",
                        onSettled = { mainHandler.post { stopIfNoActiveRuntime() } }
                    ) {
                        if (!settings.isTelegramEnabled() && !telegramDeliveryRuntime.hasInFlightDelivery &&
                            telegramCoordinator === coordinator
                        ) coordinator.integrationDisabled()
                    }
                }
                return
            }
        }
        val coordinator = telegramCoordinator
        if (coordinator == null) {
            scheduleTelegramTick()
            settings.setTelegramConnectionStatus(
                "storage_error",
                BydCollectorApplication.TELEGRAM_STORAGE_ERROR
            )
            // Reuse the existing owner/watchdog events; SQLite repair never runs on the UI thread.
            ensureForegroundForChannel("Recovering Telegram storage")
            CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store)
            if (!telegramStorageRecoveryInFlight.compareAndSet(false, true)) return
            executeTelegram(
                errorCategory = "telegram_storage_recovery_error",
                onSuccess = { recovered, generation ->
                    mainHandler.post {
                        if (!telegramRecoveryRuntimeAvailable(generation)) return@post
                        if (recovered != null && telegramCoordinator == null) {
                            telegramCoordinator = recovered
                            reconcileTelegramRuntime(unblockBlocked)
                        }
                        scheduleIntegrationDashboardRefresh()
                    }
                },
                onSettled = { telegramStorageRecoveryInFlight.set(false) }
            ) {
                if ((!settings.isTelegramEnabled() && !telegramDeliveryRuntime.hasInFlightDelivery) ||
                    settings.isUserShutdownRequested()) null
                else (applicationContext as BydCollectorApplication).reconcileTelegramStorage(store)
                    ?.let { createTelegramCoordinator() }
            }
            return
        }
        telegramDeliveryRuntime.retryPendingResult()
        if (settings.isTelegramEnabled()) {
            ensureForegroundForChannel("Telegram notifications enabled")
            requestTelegramPage()
            requestTelegramRecovery(
                if (unblockBlocked) RECOVERY_STARTUP_CREDENTIALS else RECOVERY_STARTUP
            )
        } else {
            ensureForegroundForChannel("Recovering Telegram storage")
        }
        scheduleTelegramTick()
        CollectorAutoStart.scheduleWatchdog(applicationContext, settings, store)
    }

    private fun reconcileTelegramCommands() {
        val app = applicationContext as BydCollectorApplication
        app.telegramCommandRuntime.reconcile(this) {
            val done = CompletableFuture<Unit>()
            val coordinator = telegramCoordinator
            if (coordinator == null || !telegramCommandWorkInFlight.compareAndSet(false, true)) {
                done.complete(Unit)
            } else executeTelegram("telegram_command_work_error", onSettled = {
                telegramCommandWorkInFlight.set(false)
                done.complete(Unit)
            }) {
                if (telegramCoordinator === coordinator && settings.isTelegramEnabled() && settings.isTelegramCommandsEnabled()) {
                    app.withBusinessDatabaseRead {
                        val tripStore = BydCollectorApplication.trips(app)
                        val uk = settings.uiLanguageCode() != "en"
                        val power = commandPowerSource
                        val runtime = mapOf(
                            "app_version" to BuildConfig.VERSION_NAME,
                            "main_status" to mainRuntimeStatus().name.lowercase(),
                            "secondary_status" to debugRuntimeStatus().name.lowercase(),
                            "mqtt_status" to mqttRuntimeStatus().name.lowercase(),
                            "influx_status" to influxRuntimeStatus().name.lowercase(),
                            "telegram_queue" to (app.telegramStoreOrNull()?.commands?.queueSize()?.toString() ?: "n/a"),
                            "vehicle_state" to when (power?.level) {
                                null -> "n/a"
                                0 -> if (uk) "вимкнено" else "off"
                                else -> if (uk) "увімкнено" else "on"
                            },
                            "time" to com.bydcollector.collector.telegram.TelegramCommandReports.time(java.time.Instant.now().toString())
                        )
                        coordinator.processCommands(runtime, power?.takeIf { it.level != null }?.observedWallMs,
                            { tripStore.commandLastLocation()?.let(::telegramLocationSnapshot) }) {
                            tripStore.diagnosticLatestClosedSession()
                        }
                        coordinator.flushPending()
                    }
                    mainHandler.post { scheduleTelegramTick() }
                }
            }
            done
        }
    }

    private fun testTelegramConnection() {
        val coordinator = telegramCoordinator
        if (coordinator == null) {
            settings.setTelegramConnectionStatus(
                "storage_error",
                BydCollectorApplication.TELEGRAM_STORAGE_ERROR
            )
            mainHandler.post { stopIfNoActiveRuntime() }
            return
        }
        ensureForegroundForChannel("Testing Telegram connection")
        executeTelegram(
            errorCategory = "telegram_test_error",
            onSuccess = { _, generation -> postTelegramTickSchedule(null, generation) },
            onFailedAction = {
                settings.setTelegramConnectionStatus("failed", "telegram_test_error")
                mainHandler.post { stopIfNoActiveRuntime() }
            },
        ) {
            coordinator.testConnection()
        }
    }

    /** Posts a nonblocking hint; all lifecycle/setting checks happen on the runtime owner. */
    private fun requestTelegramRecovery(
        trigger: String,
        expectedGeneration: Long? = null,
        key: String = trigger,
        replacePendingKey: String? = null
    ) {
        val generation = expectedGeneration ?: telegramWorkGeneration.get()
        if (!running.get() || generation != telegramWorkGeneration.get()) return
        mainHandler.post { enqueueTelegramRecovery(trigger, generation, key, replacePendingKey) }
    }

    private fun enqueueTelegramRecovery(
        trigger: String,
        generation: Long,
        key: String = trigger,
        replacePendingKey: String? = null
    ) {
        if (!telegramRecoveryRuntimeAvailable(generation)) return
        val request = telegramRecoveryCoalescer.request(trigger, key, replacePendingKey) ?: return
        submitTelegramRecovery(request, generation)
    }

    private fun telegramRecoveryRuntimeAvailable(expectedGeneration: Long): Boolean {
        if (
            !running.get() ||
            expectedGeneration != telegramWorkGeneration.get() ||
            !::settings.isInitialized ||
            (!settings.isTelegramEnabled() && !telegramDeliveryRuntime.hasInFlightDelivery) ||
            settings.isUserShutdownRequested()
        ) return false
        return !maintenanceBlocksRuntimeStart()
    }

    private fun submitTelegramRecovery(request: TelegramRecoveryRequest, generation: Long) {
        val coordinator = telegramCoordinator
        if (coordinator == null) {
            telegramRecoveryCoalescer.invalidate()
            return
        }
        try {
            executeOrderedTelegram(
                errorCategory = "telegram_recovery_error",
                coordinator = coordinator,
                onSuccess = ::postTelegramTickSchedule,
                onSettled = { completeTelegramRecovery(request.token, generation) }
            ) {
                if (
                    !running.get() ||
                    generation != telegramWorkGeneration.get() ||
                    telegramCoordinator !== coordinator ||
                    !telegramRecoveryCoalescer.isCurrent(request.token) ||
                    !settings.isTelegramEnabled() ||
                    settings.isUserShutdownRequested() ||
                    maintenanceBlocksRuntimeStart()
                ) return@executeOrderedTelegram null
                if (RECOVERY_STARTUP_CREDENTIALS in request.reasons) coordinator.credentialsChanged()
                if (!telegramRecoveryCoalescer.isCurrent(request.token)) return@executeOrderedTelegram null
                coordinator.recoverPending(request.trigger)
            }
        } catch (_: RuntimeException) {
            telegramRecoveryCoalescer.invalidate(request.token)
        }
    }

    private fun completeTelegramRecovery(requestToken: Long, submittedGeneration: Long) {
        if (submittedGeneration != telegramWorkGeneration.get()) {
            telegramRecoveryCoalescer.invalidate(requestToken)
            return
        }
        val next = telegramRecoveryCoalescer.complete(requestToken) ?: return
        val generation = submittedGeneration
        mainHandler.post {
            if (!telegramRecoveryRuntimeAvailable(generation)) {
                telegramRecoveryCoalescer.invalidate(next.token)
                return@post
            }
            submitTelegramRecovery(next, generation)
        }
    }

    private fun registerTelegramNetworkCallback() {
        if (telegramNetworkCallbackRegistered) return
        val manager = applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val generation = telegramWorkGeneration.get()
                if (!running.get()) return
                if (telegramNetworkRecoveryEdge.onAvailable(network.toString())) {
                    postTelegramNetworkRecoveryHint(generation, telegramNetworkRecoveryRevision.incrementAndGet())
                }
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                val generation = telegramWorkGeneration.get()
                if (!running.get()) return
                if (telegramNetworkRecoveryEdge.onCapabilitiesChanged(network.toString(), telegramNetworkCapabilities(capabilities))) {
                    postTelegramNetworkRecoveryHint(generation, telegramNetworkRecoveryRevision.incrementAndGet())
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val generation = telegramWorkGeneration.get()
                if (!running.get()) return
                if (telegramNetworkRecoveryEdge.onLinkPropertiesChanged(network.toString(), telegramNetworkLinks(linkProperties))) {
                    postTelegramNetworkRecoveryHint(generation, telegramNetworkRecoveryRevision.incrementAndGet())
                }
            }

            override fun onLost(network: Network) {
                telegramNetworkRecoveryEdge.onLost(network.toString())
            }
        }
        try {
            manager.registerDefaultNetworkCallback(callback)
            telegramNetworkManager = manager
            telegramNetworkCallback = callback
            telegramNetworkCallbackRegistered = true
        } catch (error: RuntimeException) {
            Log.w(TAG, "Telegram network callback registration failed", error)
        }
    }

    private fun unregisterTelegramNetworkCallback() {
        val manager = telegramNetworkManager
        val callback = telegramNetworkCallback
        telegramNetworkCallbackRegistered = false
        telegramNetworkManager = null
        telegramNetworkCallback = null
        telegramNetworkRecoveryEdge.reset()
        if (manager != null && callback != null) {
            runCatching { manager.unregisterNetworkCallback(callback) }
                .onFailure { error -> Log.w(TAG, "Telegram network callback unregister failed", error) }
        }
    }

    private fun postTelegramNetworkRecoveryHint(generation: Long, revision: Long) {
        // Check before posting as well as inside the owner callback: teardown and
        // maintenance may advance the generation between those two points.
        if (!running.get() || generation != telegramWorkGeneration.get()) return
        mainHandler.post {
            if (!running.get() || generation != telegramWorkGeneration.get()) return@post
            if (!maintenanceBlocksRuntimeStart() && settings.isTelegramEnabled() &&
                settings.isTelegramCommandsEnabled() && !settings.isUserShutdownRequested()) {
                (applicationContext as BydCollectorApplication).telegramCommandRuntime.networkRecovered(this, revision)
            }
            enqueueTelegramRecovery(
                trigger = RECOVERY_NETWORK,
                generation = generation,
                key = "$RECOVERY_NETWORK:$revision",
                replacePendingKey = RECOVERY_NETWORK
            )
        }
    }

    private fun telegramNetworkCapabilities(capabilities: NetworkCapabilities): TelegramNetworkCapabilitiesFingerprint {
        return TelegramNetworkCapabilitiesFingerprint(
            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            validated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            notRestricted = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED),
            vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            cellular = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            ethernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        )
    }

    private fun telegramNetworkLinks(linkProperties: LinkProperties): TelegramNetworkLinkFingerprint {
        return TelegramNetworkLinkFingerprint(
            dnsServers = linkProperties.dnsServers.map { it.hostAddress.orEmpty() }.sorted().toList(),
            routes = linkProperties.routes.map { it.toString() }.sorted().toList(),
            linkAddresses = linkProperties.linkAddresses.map { it.toString() }.sorted().toList(),
            interfaceName = linkProperties.interfaceName,
            domains = linkProperties.domains,
            mtu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) linkProperties.mtu else 0
        )
    }

    private fun scheduleTelegramTick(deadlineAtMs: Long? = null) {
        if (
            !running.get() ||
            settings.isUserShutdownRequested() ||
            (!settings.isTelegramEnabled() && !telegramDeliveryRuntime.hasInFlightDelivery) ||
            maintenanceBlocksRuntimeStart()
        ) return
        val nowMs = System.currentTimeMillis()
        val regularAtMs = nowMs + TELEGRAM_TICK_INTERVAL_MS
        val targetAtMs = deadlineAtMs?.let { minOf(it, regularAtMs) } ?: regularAtMs
        if (telegramTickScheduled && telegramTickAtMs?.let { it <= targetAtMs } == true) return
        if (telegramTickScheduled) mainHandler.removeCallbacks(telegramTickTask)
        telegramTickScheduled = true
        telegramTickAtMs = targetAtMs
        mainHandler.postDelayed(telegramTickTask, (targetAtMs - nowMs).coerceAtLeast(0L))
    }

    private fun postTelegramTickSchedule(deadlineAtMs: Long?, submittedGeneration: Long) {
        mainHandler.post {
            if (submittedGeneration != telegramWorkGeneration.get()) return@post
            if (running.get() && !settings.isTelegramEnabled() && !telegramDeliveryRuntime.hasInFlightDelivery) {
                reconcileTelegramRuntime()
                return@post
            }
            scheduleTelegramTick(deadlineAtMs)
            if (running.get()) stopIfNoActiveRuntime()
        }
    }

    private fun cancelTelegramTick() {
        mainHandler.removeCallbacks(telegramTickTask)
        telegramTickScheduled = false
        telegramTickAtMs = null
    }

    private fun currentRuntimeLiveness(): RuntimeLiveness {
        return RuntimeLiveness(
            main = poller.isRunning(),
            debug = isDebugPollerRunning(),
            keepAlive = settings.keepAliveConfig().anyEnabled,
            mqtt = mqttRuntimeActive.get() || mqttConnection.owned,
            telegram = settings.isTelegramEnabled() || telegramDeliveryRuntime.hasInFlightDelivery,
            influxQueued = influxRequestQueued.get(),
            influxInFlight = influxWorkInFlight.get() > 0,
            influxRetryScheduled = influxRetryScheduled,
            business = ::businessIntake.isInitialized && businessIntake.isRunning(),
            kpi = kpiWorker?.isAlive == true,
            influxOwned = influxConnection.owned,
            maintenance = maintenanceActive.get(),
            archiveStorage = archiveStorageOperations.isActive()
        )
    }

    private fun hasRuntimeOwner(): Boolean {
        return settings.runtimeDemand().any || currentRuntimeLiveness().active
    }

    private fun restoreNotificationAfterKeepAliveStop() {
        if (!hasRuntimeOwner()) return
        updateNotification(
            notificationText(
                mainEnabled = poller.isRunning(),
                debugEnabled = isDebugPollerRunning(),
                keepAliveEnabled = settings.keepAliveConfig().anyEnabled,
                telegramEnabled = settings.isTelegramEnabled()
            )
        )
    }

    private fun stopIfNoActiveRuntime() {
        if (settings.isUserShutdownRequested() || userShutdownCoordinatorActive.get()) return
        if (kpiWorker?.isAlive == true) return
        val liveness = currentRuntimeLiveness()
        if (liveness.active) return
        if (!settings.runtimeDemand().requiresPersistentOwner && !settings.hasPendingWifiPolicy()) {
            CollectorAutoStart.cancelScheduled(applicationContext)
        }
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun handleMainStartFailure(error: RuntimeException) {
        try { closeMainProjectionWindow() } catch (close: Exception) { error.addSuppressed(close) }
        mainStartInProgress.set(false)
        Log.e(TAG, "Main collector start failed", error)
        store.recordEvent("main_start_error", "Main collector start failed", error.diagnosticDetail())
        if (::poller.isInitialized) poller.stop()
        if (::mainCallbackIntake.isInitialized) mainCallbackIntake.stopAndJoin(0L)
        if (::callbackNormalizer.isInitialized) callbackNormalizer.stopAndJoin(0L)
        mainPollingRunning.set(false)
        sessionId?.let { openedSessionId ->
            runCatching { store.endSession(openedSessionId, "main_start_error") }
                .onFailure { endError ->
                    store.recordEvent("session_end_error", "Failed to close Main session", endError.diagnosticDetail())
                }
        }
        sessionId = null
        DirectStreamController.releaseLease(CollectorHelperProtocol.STREAM_MAIN)
        setMainRuntime(RuntimeActionStatus.ERROR)
        updateNotification("Polling error: ${PollingErrorSummaries.summary("service_start_error")}")
        startOptionalStartupWork()
    }

    private fun postMqttRetrySchedule(submittedGeneration: Long) {
        if (submittedGeneration != mqttWorkGeneration.get()) return
        val delayMs = try {
            mqttCoordinator.retryDelayMs { submittedGeneration == mqttWorkGeneration.get() && !settings.isUserShutdownRequested() }
        } catch (error: RuntimeException) {
            recordChannelFailure(
                "mqtt_retry_preparation_error",
                "MQTT retry preparation failed",
                error.diagnosticDetail("stage=mqtt_retry_preparation")
            )
            mainHandler.post { finishMqttFailure(submittedGeneration, "retry_preparation:${error::class.java.simpleName}") }
            return
        }
        mainHandler.post {
            if (submittedGeneration != mqttWorkGeneration.get()) return@post
            scheduleMqttRetry(delayMs)
        }
    }

    private fun scheduleMqttRetry(delayMs: Long?) {
        if (delayMs == null || !running.get() || settings.isUserShutdownRequested() ||
            !settings.isMqttEnabled() || maintenanceBlocksRuntimeStart()) {
            cancelMqttRetry()
            return
        }
        val targetElapsedMs = SystemClock.elapsedRealtime() + delayMs
        if (mqttRetryScheduled && mqttRetryAtElapsedMs?.let { it <= targetElapsedMs } == true) return
        if (mqttRetryScheduled) mainHandler.removeCallbacks(mqttRetryTask)
        mqttRetryScheduled = true
        mqttRetryAtElapsedMs = targetElapsedMs
        mainHandler.postDelayed(mqttRetryTask, delayMs)
    }

    private fun cancelMqttRetry() {
        mainHandler.removeCallbacks(mqttRetryTask)
        mqttRetryScheduled = false
        mqttRetryAtElapsedMs = null
    }

    private fun flushPendingMqttAsync(force: Boolean) {
        if (settings.isUserShutdownRequested() || !settings.isMqttEnabled()) return
        mqttRuntimeActive.set(true)
        executeMqtt("mqtt_flush_error") {
            mqttCoordinator.flushPending(force = force, transfer = it)
        }
    }

    private fun publishStatusHeartbeat(
        result: com.bydcollector.collector.data.polling.PollCycleResult? = null,
        force: Boolean = false
    ) {
        if (settings.isUserShutdownRequested() || !settings.isMqttEnabled()) return
        val now = SystemClock.elapsedRealtime()
        //throttles status chatter while still forcing immediate error visibility
        if (!force && now - lastStatusHeartbeatAtMs < STATUS_HEARTBEAT_INTERVAL_MS) return
        lastStatusHeartbeatAtMs = now
        mqttRuntimeActive.set(true)
        executeMqtt("mqtt_status_publish_error") {
            mqttCoordinator.queueStatusAndFlush(statusHeartbeat(result), force = force, transfer = it)
        }
    }

    private fun statusHeartbeat(result: com.bydcollector.collector.data.polling.PollCycleResult?): HaMqttStatus {
        val health = store.healthSnapshot(
            running = poller.isRunning(),
            detail = HealthSnapshotDetail.SUMMARY,
            includeCounts = false
        )
        val queue = mainCollectionQueueState()
        val failed = queue?.phase == com.bydcollector.collector.data.callback.CallbackQueuePhase.ERROR ||
            (queue == null && result?.ok == false && !result.fieldFailureOnly)
        val callbackSuccess = lastMainCallbackCommitWallMs.get().takeIf { it > 0L }?.let(java.time.Instant::ofEpochMilli)
        val lastSuccess = listOfNotNull(callbackSuccess, health.lastSuccessAt?.let {
            runCatching { java.time.Instant.parse(it) }.getOrNull()
        }).maxOrNull()?.toString() ?: health.lastSuccessAt
        return HaMqttStatus(
            availability = "online",
            polling = poller.isRunning(),
            collectorStatus = if (failed) "polling_error" else "polling",
            adb = if (AdbAuthorizationManager.currentSnapshot().adbAuthorized) "authorized" else "not_authorized",
            helper = DirectBridgeManager.status(),
            lastSuccessAt = lastSuccess,
            lastError = if (failed) queue?.reason ?: result?.errorMessage ?: health.lastError else health.lastError,
            categories = mqttCategoryStatus()
        )
    }

    private fun mqttCategoryStatus(): Map<String, String> {
        val enabled = settings.mqttConfig(includeCredentials = false).enabledCategories
        return (HaMqttConfig.VISIBLE_CATEGORIES + enabled)
            .sorted()
            .associateWith { category -> if (enabled.contains(category)) "enabled" else "disabled" }
    }

    private fun disconnectOfflineAsync() {
        if (settings.isUserShutdownRequested()) return
        if (!mqttRuntimeActive.get() && !settings.isMqttEnabled() && !mqttConnection.owned) return
        if (!mqttOfflineQueued.compareAndSet(false, true)) return
        try {
            resetMqttExecutorForOffline { previous ->
                completeMqttOffline(previous)
            }
        } catch (error: RejectedExecutionException) {
            mqttOfflineQueued.set(false)
            mqttConnection.stopSubmissionFailed()
            store.recordEvent(
                "mqtt_offline_publish_error",
                "MQTT offline publish rejected",
                error.diagnosticDetail("MQTT offline dispatch")
            )
            if (!settings.isMqttEnabled() && mqttRuntimeStatus == RuntimeActionStatus.STOPPING) {
                setMqttRuntime(RuntimeActionStatus.ERROR)
            }
        }
    }

    private fun completeMqttOffline(previous: ExecutorService) {
        var completedOk = false
        try {
            if (!awaitMqttWorkerTermination(previous, MQTT_MAINTENANCE_STOP_TIMEOUT_MS)) {
                store.recordEvent(
                    "mqtt_offline_publish_error",
                    "MQTT previous worker stop timed out; closing its client session"
                )
            }
            runCatching { HaTransportGate.operation { mqttCoordinator.disconnectOffline() } }
                .onSuccess { result ->
                    completedOk = result.ok
                    if (!result.ok) {
                        store.recordEvent(
                            "mqtt_offline_publish_error",
                            "MQTT offline publish failed",
                            "${result.category}: ${result.message}"
                        )
                    }
                }
                .onFailure { error ->
                    store.recordEvent(
                        "mqtt_offline_publish_error",
                        "MQTT offline publish failed",
                        error.diagnosticDetail("MQTT offline disconnect")
                    )
                }
        } finally {
            mqttOfflineQueued.set(false)
            HaTailscaleRuntime.current()?.releaseIfIdle()
            mainHandler.post {
                if (!settings.isMqttEnabled()) mqttConnection.release()
                if (!settings.isMqttEnabled() && (mqttRuntimeStatus == RuntimeActionStatus.STOPPING || mqttTerminalError)) {
                    setMqttRuntime(if (completedOk && !mqttTerminalError) RuntimeActionStatus.STOPPED else RuntimeActionStatus.ERROR)
                    stopIfNoActiveRuntime()
                }
                scheduleIntegrationDashboardRefresh()
            }
        }
    }

    private fun executeMqtt(
        errorCategory: String,
        activateTailscaleOnFailure: Boolean = true,
        action: ((HaTransferEvent) -> Unit) -> MqttActionResult
    ): Boolean {
        val submitted = mqttWorkGeneration.get()
        val transfer = mqttTransfer.observer(submitted)
        val terminal = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val localStorageFailure = AtomicBoolean(false)
        if (settings.isMqttEnabled() && !maintenanceBlocksRuntimeStart()) mqttConnection.reserve()
        return executeChannel(
            channelName = "MQTT",
            errorCategory = errorCategory,
            executorLock = mqttExecutorLock,
            executor = { mqttExecutor },
            generation = mqttWorkGeneration,
            canExecute = {
                !settings.isUserShutdownRequested() && settings.isMqttEnabled() &&
                    !mqttConnection.stopping && !maintenanceBlocksRuntimeStart()
            },
            action = { HaTransportGate.operation {
                if (submitted != mqttWorkGeneration.get() || !settings.isMqttEnabled() || settings.isUserShutdownRequested()) {
                    return@operation MqttActionResult.ok("MQTT work superseded during transport handover")
                }
                mqttCoordinator.runWithStorageRecovery(
                    errorCategory,
                    isCurrent = { submitted == mqttWorkGeneration.get() && !settings.isUserShutdownRequested() },
                    transfer = transfer
                ) { action(transfer) }.also {
                    localStorageFailure.set(it.category in setOf("mqtt_sqlite_busy", "mqtt_storage_error", "mqtt_credentials_unavailable"))
                }
            } },
            onSuccess = { result, submittedGeneration ->
                if (!result.ok && !result.retryable) terminal.set(result.category)
                if (submittedGeneration == mqttWorkGeneration.get()) {
                    if (result.ok && settings.isMqttEnabled()) {
                        setMqttRuntime(RuntimeActionStatus.RUNNING)
                    } else if (!result.ok && settings.isMqttEnabled()) {
                        setMqttRuntime(RuntimeActionStatus.ERROR)
                    }
                }
                if (terminal.get() == null) postMqttRetrySchedule(submittedGeneration)
            },
            onException = { terminal.set("exception:${it::class.java.simpleName}") },
            onSettled = {
                transfer(HaTransferEvent.SETTLED)
                terminal.get()?.let { reason -> mainHandler.post { finishMqttFailure(submitted, reason) } }
            },
            onComplete = ::requestIntegrationQueueRefresh,
            onFailedAction = {
                if (submitted == mqttWorkGeneration.get() && settings.isMqttEnabled() && !mqttConnection.stopping) {
                    transfer(HaTransferEvent.BACKOFF)
                    setMqttRuntime(RuntimeActionStatus.ERROR)
                    if (activateTailscaleOnFailure && !localStorageFailure.get()) maybeActivateTailscaleAfterHaFailure("mqtt")
                }
            }
        ) { result ->
            ChannelActionStatus(result.ok, result.category, result.message)
        }
    }

    private fun resetMqttExecutorForOffline(action: (ExecutorService) -> Unit) {
        mqttTransfer.advance()
        synchronized(mqttExecutorLock) {
            val previous = mqttExecutor.also { it.shutdownNow() }
            val replacement = namedSingleThreadExecutor("byd-mqtt")
            try {
                replacement.execute { action(previous) }
                mqttExecutor = replacement
            } catch (error: RejectedExecutionException) {
                replacement.shutdownNow()
                //Keep the next MQTT action on a fresh executor even when the first submission rejects.
                mqttExecutor = namedSingleThreadExecutor("byd-mqtt")
                throw error
            }
        }
    }

    private fun resetMqttExecutorForMaintenance() {
        val previous = runOnRuntimeOwnerBlocking {
            requireRuntimeOwner()
            mqttTransfer.advance()
            synchronized(mqttExecutorLock) {
                mqttExecutor.also {
                    if (mqttOfflineQueued.get()) it.shutdown() else it.shutdownNow()
                }
            }
        }
        val stopped = try {
            previous.awaitTermination(MQTT_MAINTENANCE_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!stopped) maintenanceRuntimeRestoreAllowed.set(false)
        check(stopped) { "MQTT worker did not stop before database maintenance" }
        mqttCoordinator.disconnectForMaintenance()
        runOnRuntimeOwnerBlocking {
            requireRuntimeOwner()
            synchronized(mqttExecutorLock) {
                if (mqttExecutor !== previous) {
                    maintenanceRuntimeRestoreAllowed.set(false)
                    error("MQTT executor changed during database maintenance")
                }
                mqttExecutor = namedSingleThreadExecutor("byd-mqtt")
            }
        }
    }

    private fun shutdownMqttExecutor(interrupt: Boolean = false): ExecutorService {
        return synchronized(mqttExecutorLock) {
            mqttExecutor.also {
                if (interrupt) it.shutdownNow() else it.shutdown()
            }
        }
    }

    private fun awaitMqttWorkerTermination(executor: ExecutorService, timeoutMs: Long): Boolean {
        return try {
            executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private fun executeInflux(
        errorCategory: String,
        activateTailscaleOnFailure: Boolean = true,
        isStop: Boolean = false,
        afterComplete: (() -> Unit)? = null,
        afterSettled: (() -> Unit)? = null,
        expectedGeneration: Long? = null,
        action: ((HaTransferEvent) -> Unit) -> InfluxActionResult
    ): Boolean {
        val submitted = expectedGeneration ?: influxWorkGeneration.get()
        val transfer = influxTransfer.observer(submitted)
        val terminal = java.util.concurrent.atomic.AtomicReference<String?>(null)
        if (!isStop && settings.isInfluxEnabled() && !maintenanceBlocksRuntimeStart()) influxConnection.reserve()
        val localStorageFailure = AtomicBoolean(false)
        influxWorkInFlight.incrementAndGet()
        return executeChannel(
            channelName = "Influx",
            errorCategory = errorCategory,
            executorLock = influxExecutorLock,
            executor = { influxExecutor },
            generation = influxWorkGeneration,
            lowPriority = true,
            canExecute = {
                !settings.isUserShutdownRequested() &&
                    isInfluxSubmissionCurrent(expectedGeneration, influxWorkGeneration.get()) &&
                    !maintenanceBlocksRuntimeStart() &&
                    (if (isStop) !settings.isInfluxEnabled() else settings.isInfluxEnabled() && !influxConnection.stopping)
            },
            action = { HaTransportGate.operation {
                if (submitted != influxWorkGeneration.get() || settings.isUserShutdownRequested() ||
                    (!isStop && !settings.isInfluxEnabled())) {
                    return@operation InfluxActionResult.ok("Influx work superseded during transport handover")
                }
                action(transfer).also { result ->
                    localStorageFailure.set(result.category == "influx_sqlite_busy" || result.category == "influx_export_exception")
                }
            } },
            onSuccess = { result, submittedGeneration ->
                if (!isStop && !result.ok && !result.retryable) terminal.set(result.category)
                if (submittedGeneration == influxWorkGeneration.get()) {
                    if (result.ok && settings.isInfluxEnabled()) {
                        setInfluxRuntime(RuntimeActionStatus.RUNNING)
                    } else if (result.ok && !settings.isInfluxEnabled()) {
                        setInfluxRuntime(if (influxTerminalError) RuntimeActionStatus.ERROR else RuntimeActionStatus.STOPPED)
                    } else if (!result.ok) {
                        setInfluxRuntime(RuntimeActionStatus.ERROR)
                    }
                }
            },
            onComplete = {
                requestIntegrationQueueRefresh()
                HaTailscaleRuntime.current()?.releaseIfIdle()
                afterComplete?.invoke()
            },
            onSettled = {
                transfer(HaTransferEvent.SETTLED)
                try {
                    settleInfluxWork()
                } finally {
                    val reason = terminal.get()
                    if (reason != null) mainHandler.post { finishInfluxFailure(submitted, reason) }
                    else afterSettled?.invoke()
                }
            },
            onException = { if (!isStop) terminal.set("exception:${it::class.java.simpleName}") },
            onFailedAction = {
                if (submitted == influxWorkGeneration.get() &&
                    (isStop || (settings.isInfluxEnabled() && !influxConnection.stopping))
                ) {
                    transfer(HaTransferEvent.BACKOFF)
                    setInfluxRuntime(RuntimeActionStatus.ERROR)
                    if (activateTailscaleOnFailure && !localStorageFailure.get()) maybeActivateTailscaleAfterHaFailure("influx")
                }
            }
        ) { result ->
            ChannelActionStatus(result.ok, result.category, result.message)
        }
    }

    private fun settleInfluxWork() {
        val remaining = influxWorkInFlight.updateAndGet { count -> (count - 1).coerceAtLeast(0) }
        val queued = influxRequestQueued.get()
        if (remaining == 0 && !queued) influxWorkQueuedAtElapsedMs = null
        recordInfluxDiagnostic(
            com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                "influx_work_settled",
                influxDiagnosticStateDetails(
                    workGeneration = influxWorkGeneration.get().takeUnless { remaining == 0 && !queued },
                    queued = queued
                )
            )
        )
        if (remaining == 0 && !queued && !settings.isInfluxEnabled()) {
            influxRuntimeDiagnostics.flushSummary("stop")
        }
        mainHandler.post {
            releaseTerminalInfluxOwner()
            if (influxWorkInFlight.get() == 0 && influxConnection.stopping && !settings.isInfluxEnabled()) {
                // A queued Stop may have been superseded by maintenance; retain ownership but allow retry.
                influxConnection.stopSubmissionFailed()
                setInfluxRuntime(RuntimeActionStatus.ERROR)
            }
            if (running.get()) stopIfNoActiveRuntime()
        }
    }

    private fun advanceInfluxGeneration(): Long {
        val generation = synchronized(influxQueueLock) {
            influxRequestQueued.set(false)
            influxWorkQueuedAtElapsedMs = null
            influxCycleDemand.invalidate()
            influxRequestRevision += 1
            influxTransfer.advance()
        }
        if (::influxCoordinator.isInitialized) influxCoordinator.cancelInFlight()
        return generation
    }

    private fun <T> executeOrderedTelegram(
        errorCategory: String,
        coordinator: TelegramCoordinator,
        onSuccess: ((T, Long) -> Unit)? = null,
        onSettled: (() -> Unit)? = null,
        action: () -> T
    ) {
        if (!::tripRuntime.isInitialized) {
            onSettled?.invoke()
            return
        }
        tripRuntime.afterPendingTrips(onDropped = { onSettled?.invoke() }) { watermark ->
            executeTelegram(errorCategory, onSuccess = onSuccess, onSettled = onSettled) {
                check(telegramCoordinator === coordinator) { "Telegram coordinator changed before ordered input" }
                drainTripCompletions(coordinator, watermark)
                action()
            }
        }
    }

    private fun <T> executeTelegram(
        errorCategory: String,
        onSuccess: ((T, Long) -> Unit)? = null,
        onFailedAction: (() -> Unit)? = null,
        onSettled: (() -> Unit)? = null,
        action: () -> T
    ) = executeChannel(
        channelName = "Telegram",
        errorCategory = errorCategory,
        executorLock = telegramExecutorLock,
        executor = { telegramExecutor },
        generation = telegramWorkGeneration,
        canExecute = { !settings.isUserShutdownRequested() && !maintenanceBlocksRuntimeStart() },
        action = action,
        onFailedAction = onFailedAction,
        onException = ::handleTelegramExecutionFailure,
        onSuccess = onSuccess,
        onSettled = onSettled
    ) {
        ChannelActionStatus(true, "ok", "ok")
    }

    private fun <T> executeChannel(
        channelName: String,
        errorCategory: String,
        executorLock: Any,
        executor: () -> ExecutorService,
        generation: AtomicLong,
        lowPriority: Boolean = false,
        canExecute: () -> Boolean = { true },
        action: () -> T,
        onFailedAction: (() -> Unit)? = null,
        onException: ((Throwable) -> Unit)? = null,
        onSuccess: ((T, Long) -> Unit)? = null,
        onComplete: (() -> Unit)? = null,
        onSettled: (() -> Unit)? = null,
        status: (T) -> ChannelActionStatus
    ): Boolean {
        if (!canExecute()) {
            if (channelName == "Influx") {
                val reason = when {
                    maintenanceBlocksRuntimeStart() -> "maintenance"
                    !settings.isInfluxEnabled() -> "disabled"
                    influxConnection.stopping -> "stopped"
                    else -> "runtime_gate"
                }
                recordInfluxGate(reason)
            }
            onFailedAction?.invoke()
            onComplete?.invoke()
            onSettled?.invoke()
            return false
        }
        val submittedGeneration = generation.get()
        val selectedExecutor = synchronized(executorLock) { executor() }
        try {
            selectedExecutor.execute {
                try {
                    if (lowPriority) Thread.currentThread().priority = Thread.MIN_PRIORITY
                    //drops stale work submitted before a channel executor reset
                    if (submittedGeneration != generation.get() || !canExecute()) {
                        if (channelName == "Influx") {
                            recordInfluxGate(
                                "stale_generation",
                                influxDiagnosticStateDetails(
                                    submittedGeneration,
                                    queued = influxRequestQueued.get()
                                )
                            )
                        }
                        return@execute
                    }
                    if (channelName == "Influx") {
                        recordInfluxDiagnostic(
                            com.bydcollector.collector.influx.InfluxDiagnosticEvent(
                                "influx_work_started",
                                influxDiagnosticStateDetails(submittedGeneration, queued = false) +
                                    mapOf(
                                        "age_ms" to (influxWorkQueuedAtElapsedMs?.let {
                                            (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L)
                                        } ?: 0L).toString()
                                    )
                            )
                        )
                    }
                    try {
                        runCatching { action() }
                            .onSuccess { result ->
                                if (submittedGeneration != generation.get() || !canExecute()) return@onSuccess
                                val state = status(result)
                                if (!state.ok) {
                                    recordChannelFailure(
                                        errorCategory,
                                        "$channelName async action failed",
                                        "${state.category}: ${state.message}"
                                    )
                                    runCatching { onFailedAction?.invoke() }
                                }
                                if (submittedGeneration == generation.get()) {
                                    onSuccess?.invoke(result, submittedGeneration)
                                }
                            }
                            .onFailure { error ->
                                if (submittedGeneration != generation.get() || !canExecute()) return@onFailure
                                recordChannelFailure(
                                    errorCategory,
                                    "$channelName async action failed",
                                    error.diagnosticDetail("stage=${channelName.lowercase()}_async_action")
                                )
                                runCatching { onFailedAction?.invoke() }
                                onException?.invoke(error)
                            }
                    } finally {
                        if (submittedGeneration == generation.get() && canExecute()) {
                            onComplete?.invoke()
                        }
                    }
                } finally {
                    onSettled?.invoke()
                }
            }
            return true
        } catch (error: RejectedExecutionException) {
            if (channelName == "Influx") {
                recordInfluxGate(
                    "queue_rejected",
                    influxDiagnosticStateDetails(
                        submittedGeneration,
                        queued = influxRequestQueued.get()
                    ) + mapOf("error_class" to error::class.java.simpleName)
                )
            }
            if (submittedGeneration == generation.get() && canExecute()) {
                recordChannelFailure(
                    errorCategory,
                    "$channelName async action rejected",
                    error.diagnosticDetail("stage=${channelName.lowercase()}_executor_rejection")
                )
                runCatching { onFailedAction?.invoke() }
                onException?.invoke(error)
                onComplete?.invoke()
            }
            onSettled?.invoke()
            return false
        }
    }

    private data class ChannelActionStatus(
        val ok: Boolean,
        val category: String,
        val message: String
    )

    private fun recordChannelFailure(category: String, message: String, detail: String) {
        val safeDetail = runCatching { DiagnosticShareSanitizer().sanitizeText(detail) }
            .getOrElse { "[original channel diagnostic withheld; sanitization failed]" }
        runCatching { store.recordEvent(category, message, safeDetail) }.onFailure {
            val storageError = it
            val fallbackDetail = listOfNotNull(
                safeDetail,
                storageError.diagnosticDetail("stage=${category}_sqlite_record")
            ).joinToString("\n")
            val saved = runCatching {
                (applicationContext as BydCollectorApplication).operationalEventJournal.tryAppend(
                    Instant.now().toString(), SystemClock.elapsedRealtime(), category, message, fallbackDetail
                )
            }.getOrElse { journalError ->
                if (journalError !== storageError) storageError.addSuppressed(journalError)
                false
            }
            if (!saved) {
                val fullFallback = listOfNotNull(
                    safeDetail,
                    storageError.diagnosticDetail("stage=${category}_sqlite_or_journal_record")
                ).joinToString("\n")
                runCatching { Log.e(TAG, "Could not persist $category failure; original_detail=$fullFallback") }
            }
        }
    }

    private fun handleTelegramExecutionFailure(error: Throwable) {
        val reconciled = error is TelegramDeliveryConflictReconciled
        runCatching {
            store.recordEvent(
                if (reconciled) "telegram_delivery_conflict_reconciled" else "telegram_delivery_runtime_error",
                if (reconciled) "Conflicting Telegram attempt reconciled" else "Telegram delivery result remains pending",
                error.diagnosticDetail()
            )
        }.onFailure(error::addSuppressed)
        if (reconciled) return // the owner is applying the reconciled result
        if (error !is SQLiteException) {
            if (telegramDeliveryRuntime.hasPendingResult) mainHandler.post { scheduleTelegramTick() }
            else if (telegramDeliveryRuntime.hasInFlightDelivery) mainHandler.post { scheduleTelegramTick() }
            return
        }
        (applicationContext as BydCollectorApplication).markTelegramStorageUnavailable(store, error)
        telegramCoordinator = null
        telegramWorkGeneration.incrementAndGet()
        telegramRecoveryCoalescer.invalidate()
        mainHandler.post {
            cancelTelegramTick()
            scheduleTelegramTick()
            scheduleIntegrationDashboardRefresh()
            stopIfNoActiveRuntime()
        }
    }

    private fun shutdownInfluxExecutor() {
        advanceInfluxGeneration()
        synchronized(influxExecutorLock) {
            influxExecutor.shutdownNow()
        }
        influxWorkInFlight.set(0)
    }

    private fun resetInfluxExecutorForMaintenance() {
        val previous = runOnRuntimeOwnerBlocking {
            requireRuntimeOwner()
            advanceInfluxGeneration()
            if (influxRuntimeStatus != RuntimeActionStatus.STOPPED) {
                setInfluxRuntime(RuntimeActionStatus.STOPPING)
            }
            synchronized(influxExecutorLock) {
                influxExecutor.also { it.shutdownNow() }
            }
        }
        val stopped = try {
            previous.awaitTermination(INFLUX_MAINTENANCE_STOP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!stopped) {
            maintenanceRuntimeRestoreAllowed.set(false)
            runOnRuntimeOwnerBlocking {
                requireRuntimeOwner()
                setInfluxRuntime(RuntimeActionStatus.ERROR)
            }
        }
        check(stopped) { "Influx worker did not stop before database maintenance" }
        influxWorkInFlight.set(0)
        runOnRuntimeOwnerBlocking {
            requireRuntimeOwner()
            synchronized(influxExecutorLock) {
                if (influxExecutor !== previous) {
                    maintenanceRuntimeRestoreAllowed.set(false)
                    error("Influx executor changed during database maintenance")
                }
                influxExecutor = namedSingleThreadExecutor("byd-influx")
                setInfluxRuntime(RuntimeActionStatus.STOPPED)
            }
        }
    }

    private fun startDatabaseMaintenance(operation: DbMaintenanceOperation) {
        requireRuntimeOwner()
        if (DbMaintenanceCoordinator.currentOperation() != null) return
        if (!maintenanceActive.compareAndSet(false, true)) return
        maintenanceResumeAllowed.set(false)
        maintenanceDetachedRuntime = null
        activeMaintenanceOperation = operation
        maintenanceRuntimeRestoreAllowed.set(true)
        maintenanceRunningInProcess.set(true)
        if (operation == DbMaintenanceOperation.ARCHIVE) {
            telegramRecoveryCoalescer.invalidate()
            CollectorAutoStart.cancelRuntimeRecovery(applicationContext)
        }
        val snapshot = runtimeSnapshot()
        ensureForegroundForChannel("Database maintenance")
        var restorationRequested = false
        try {
            maintenanceExecutor.execute {
                try {
                    val result = maintenanceCoordinator.run(operation) {
                        if (!restorationRequested) {
                            restorationRequested = true
                            dispatchDatabaseMaintenanceCompletion(operation, snapshot,
                                restoreAfterMaintenance = maintenanceRuntimeRestoreAllowed.get())
                        }
                        check(maintenanceRuntimeRestoreAllowed.get()) { "Collection workers did not quiesce; runtime restore is unsafe" }
                        awaitMaintenanceRuntimeRestored(operation, snapshot)
                    }
                    if (result.ok && result.archivePath != null) {
                        enqueueArchiveStorageMaintenance(result.archivePath)
                    }
                } finally {
                    try {
                        if (!restorationRequested) dispatchDatabaseMaintenanceCompletion(operation, snapshot, false)
                    } finally {
                        maintenanceResumeAllowed.set(false)
                        maintenanceDetachedRuntime = null
                    }
                }
            }
        } catch (error: RejectedExecutionException) {
            finishDatabaseMaintenanceOnRuntimeOwner(
                operation = operation,
                snapshot = snapshot,
                restoreAfterMaintenance = false
            )
            store.recordEvent(
                "database_maintenance_rejected",
                "Database maintenance action rejected",
                "${error::class.java.simpleName}: ${error.message ?: "no message"}"
            )
        }
    }

    private fun dispatchDatabaseMaintenanceCompletion(
        operation: DbMaintenanceOperation,
        snapshot: RuntimeSnapshot,
        restoreAfterMaintenance: Boolean
    ) {
        val stream = archiveFenceRequested.getAndSet(0)
        val resumeFailure = runCatching {
            if (stream != 0) {
                val enabled = if (stream == CollectorHelperProtocol.STREAM_MAIN) {
                    settings.isPollingEnabled() && !settings.isMainManuallyStopped()
                } else settings.isDebugPollingEnabled() && !settings.isDebugManuallyStopped()
                try {
                    if (!settings.isUserShutdownRequested() && enabled) {
                        check(DirectStreamController.resume(stream)) { "Helper stream resume failed after archive: stream=$stream" }
                    }
                } finally { DirectStreamController.releaseLease(stream) }
            }
        }.exceptionOrNull()
        runOnRuntimeOwnerBlocking {
            finishDatabaseMaintenanceOnRuntimeOwner(operation, snapshot, restoreAfterMaintenance)
        }
        if (resumeFailure != null) throw resumeFailure
    }

    private fun awaitMaintenanceRuntimeRestored(operation: DbMaintenanceOperation, snapshot: RuntimeSnapshot) {
        val deadline = SystemClock.elapsedRealtime() + RUNTIME_OWNER_HANDOFF_TIMEOUT_MS
        while (true) {
            if (settings.isUserShutdownRequested()) return
            check(running.get()) { "Collector service stopped during restoration" }
            val ready = if (operation == DbMaintenanceOperation.DEBUG_ARCHIVE) {
                !snapshot.debugRunning || !settings.isDebugPollingEnabled() || settings.isDebugManuallyStopped() ||
                    (isDebugPollerRunning() && secondaryCallbackIntake.isRunning())
            } else {
                !snapshot.mainEnabled || settings.isMainManuallyStopped() ||
                    (poller.isRunning() && mainCallbackIntake.isRunning() && callbackNormalizer.isRunning())
            }
            if (ready) return
            check(SystemClock.elapsedRealtime() < deadline) { "Collection did not resume after database maintenance" }
            Thread.sleep(25L)
        }
    }

    private fun finishDatabaseMaintenanceOnRuntimeOwner(
        operation: DbMaintenanceOperation,
        snapshot: RuntimeSnapshot,
        restoreAfterMaintenance: Boolean
    ) {
        requireRuntimeOwner()
        maintenanceResumeAllowed.set(true)
        activeMaintenanceOperation = null
        maintenanceActive.set(false)
        maintenanceRunningInProcess.set(false)
        if (
            running.get() &&
            restoreAfterMaintenance &&
            maintenanceRuntimeRestoreAllowed.get()
        ) {
            restoreRuntimeAfterMaintenance(operation, snapshot)
        }
    }

    private fun resetTelegramExecutorForMaintenance() {
        runOnRuntimeOwnerBlocking {
            requireRuntimeOwner()
            telegramWorkGeneration.incrementAndGet()
        }
        val stopped = telegramDeliveryRuntime.quiesceAndAwait(TELEGRAM_MAINTENANCE_STOP_TIMEOUT_MS)
        if (!stopped) maintenanceRuntimeRestoreAllowed.set(false)
        check(stopped) { "Telegram HTTP/receipt did not settle before database maintenance" }
        telegramCoordinator = null
    }

    private fun quiesceTelegramForUserShutdown(): Boolean {
        (applicationContext as BydCollectorApplication).telegramCommandRuntime.detach(this)
        telegramWorkGeneration.incrementAndGet()
        return telegramDeliveryRuntime.quiesceAndAwait(TELEGRAM_MAINTENANCE_STOP_TIMEOUT_MS)
    }

    private fun shutdownTelegramExecutor() {
        (applicationContext as BydCollectorApplication).telegramCommandRuntime.detach(this)
        telegramWorkGeneration.incrementAndGet()
        // Process ownership keeps a returned HTTP result commit-able across Service recreation.
        telegramDeliveryRuntime.detach(this)
    }

    private fun cancelDatabaseMaintenance() {
        maintenanceCoordinator.requestCancel()
    }

    private fun enqueueArchiveStorageMaintenance(preferredArchivePath: String?, manualRetry: Boolean = false) {
        var retryBlocked = false
        enqueueArchiveStorageWork(
            "archive_storage_rejected", ArchiveStorageJobMode.RETENTION,
            deferIfBusy = !manualRetry,
            archiveRetryMinimumDelayMs = {
                if (retryBlocked) ARCHIVE_RETRY_BLOCKED_DELAY_MS else 0L
            }
        ) { operationId, publish ->
            if (archiveStorageRetryBlocked()) {
                retryBlocked = true
                return@enqueueArchiveStorageWork
            }
            val manager = archiveStorageManager()
            val itemStates = settings.archiveStorageItems()
            val limitBytes = settings.archiveStorageLimitGb() * 1024L * 1024L * 1024L
            val reconciliation = manager.reconcilePersistedItems(itemStates)
            check(settings.reconcileArchiveStorageItems(operationId, reconciliation)) {
                "Could not reconcile archive state"
            }
            val pending = checkNotNull(manager.pendingRawArchiveIds()) { "Cannot list pending archives" }
            val currentStates = settings.archiveStorageItems()
            val pendingIds = pending.toSet()
            val failedIds = currentStates.asSequence()
                .filter { it.phase == ArchiveStorageItemPhase.FAILED && it.archiveId in pendingIds }
                .mapTo(linkedSetOf()) { it.archiveId }
            val candidates = currentStates.filter { state ->
                state.archiveId in failedIds && if (manualRetry) {
                    state.operationMode == null || state.operationMode == ArchiveStorageJobMode.COMPRESS
                } else {
                    ArchiveStorageRetryPolicy.isAutomaticRetryDue(state, System.currentTimeMillis())
                }
            }
            val attempted = linkedSetOf<String>()
            candidates.forEach { state ->
                if (archiveFileOperationProtected(state.archiveId)) {
                    retryBlocked = true
                    return@forEach
                }
                val claimed = if (manualRetry) {
                    settings.claimManualArchiveStorageRetries(operationId, listOf(state.archiveId), System.currentTimeMillis())
                } else {
                    settings.claimAutomaticArchiveStorageRetries(operationId, listOf(state.archiveId), System.currentTimeMillis())
                }
                if (state.archiveId !in claimed) {
                    val latest = settings.archiveStorageItems().firstOrNull { it.archiveId == state.archiveId }
                    if (latest != null && ArchiveStorageRetryPolicy.isAutomaticRetryDue(latest, System.currentTimeMillis())) {
                        retryBlocked = true
                    }
                    return@forEach
                }
                attempted += state.archiveId
                manager.compressRawArchiveDirectory(File(File(applicationContext.filesDir, "db_archive"), state.archiveId), publish)
            }
            val knownIds = currentStates.mapTo(hashSetOf()) { it.archiveId }
            val newRawIds = pending.filterNot { it in knownIds }
            check(settings.queueArchiveStorageItems(operationId, newRawIds, ArchiveStorageJobMode.COMPRESS)) {
                "Could not persist archive queue"
            }
            dashboardStateProvider.invalidateArchiveStorageSnapshot()
            val preferred = preferredArchivePath?.let(::File)?.takeIf { it.name in newRawIds }
            preferred?.let { manager.compressRawArchiveDirectory(it, publish) }
            manager.compressPendingRawArchives(
                publish,
                failedIds + attempted + setOfNotNull(preferred?.name)
            )
            val rawArchives = checkNotNull(manager.pendingRawArchiveIds()) { "Cannot verify remaining archives" }
            // Unverified raw data stays visible, but cannot hold unrelated ready ZIPs above their quota.
            manager.enforceRetention(limitBytes, publish)
            if (rawArchives.isEmpty()) settings.setCutoverArchiveStoragePending(false)
        }
    }

    private fun reconcilePendingCutoverArchiveStorage(action: String) {
        if (!settings.isCutoverArchiveStoragePending() && settings.archiveStorageAuditOperationId() == null) return
        if (
            action in setOf(
                ACTION_ARCHIVE_DATABASE,
                ACTION_ARCHIVE_DEBUG_DATABASE,
                ACTION_RECONCILE_ARCHIVE_STORAGE,
                ACTION_DELETE_ARCHIVES
            )
        ) return
        ensureForegroundForChannel("Archive storage")
        enqueueArchiveStorageMaintenance(null)
    }

    private fun enqueueArchiveDelete(ids: List<String>) {
        val safeIds = ids.distinct()
        val successfulIds = linkedSetOf<String>()
        enqueueArchiveStorageWork(
            errorCategory = "archive_storage_delete_rejected",
            requestedMode = ArchiveStorageJobMode.DELETE,
            initialStatus = ArchiveStorageJobStatus(
                mode = ArchiveStorageJobMode.DELETE,
                running = true,
                stepIndex = 0,
                stepCount = safeIds.size,
                messageUk = "Готуємо видалення",
                messageEn = "Preparing archive deletion",
                updatedAtMs = System.currentTimeMillis()
            ),
            onRejected = {
                dashboardStateProvider.restoreRetiredArchiveStorageEntries(safeIds)
                dashboardStateProvider.completeArchiveStorageDeletion()
            },
            onFinished = {
                dashboardStateProvider.restoreRetiredArchiveStorageEntries(safeIds - successfulIds)
                dashboardStateProvider.completeArchiveStorageDeletion()
            }
        ) { _, publish ->
            val manager = archiveStorageManager()
            // A corrupt state blob can hide an in-progress archive; fail before releasing leases or deleting files.
            settings.archiveStorageItems()
            store.recordEvent(
                "archive_delete_started",
                "Archive deletion started",
                "count=${safeIds.size}"
            )
            archiveShareLeaseRegistry.forceRelease(ids)
            manager.deleteArchiveIds(ids) { status ->
                publish(status)
                if (status.error != null && status.itemId != null) {
                    store.recordEvent(
                        "archive_delete_item",
                        "Archive deletion failed",
                        "item=${diagnosticSafeText(status.itemId, 96)} step=${status.stepIndex}/${status.stepCount} " +
                            "reason=${diagnosticSafeText(status.error, 256)}"
                    )
                } else if (status.messageEn == "Archive deleted" && status.itemId != null) {
                    successfulIds += status.itemId
                    store.recordEvent(
                        "archive_delete_item",
                        "Archive deleted",
                        "item=${diagnosticSafeText(status.itemId, 96)} step=${status.stepIndex}/${status.stepCount}"
                    )
                }
            }
        }
    }

    private fun enqueueArchiveStorageWork(
        errorCategory: String,
        requestedMode: ArchiveStorageJobMode,
        initialStatus: ArchiveStorageJobStatus? = null,
        deferIfBusy: Boolean = false,
        queuedArchiveIds: List<String> = emptyList(),
        archiveRetryMinimumDelayMs: () -> Long = { 0L },
        onRejected: () -> Unit = {},
        onFinished: () -> Unit = {},
        work: (String, (ArchiveStorageJobStatus) -> Unit) -> Unit
    ) {
        val requestedId = if (deferIfBusy) settings.archiveStorageAuditOperationId() else null
        val admission = synchronized(archiveStorageOperations) {
            archiveStorageOperations.admit(requestedId ?: UUID.randomUUID().toString(), deferIfBusy).also { accepted ->
                if (accepted.kind == ArchiveStorageAdmissionKind.DEFERRED) {
                    runCatching { settings.deferArchiveStorageAudit(checkNotNull(accepted.operationId), queuedArchiveIds) }
                        .onFailure { store.recordEvent(errorCategory, "Could not persist deferred archive audit", it.diagnosticDetail()) }
                }
            }
        }
        if (admission.kind == ArchiveStorageAdmissionKind.DEFERRED) {
            store.recordEvent("archive_storage_deferred", "Archive audit deferred",
                "operation_id=${admission.operationId} items=${queuedArchiveIds.joinToString(",")}")
            dashboardStateProvider.invalidateArchiveStorageSnapshot()
            scheduleIntegrationDashboardRefresh()
            return
        }
        if (admission.kind == ArchiveStorageAdmissionKind.REJECTED) {
            onRejected()
            store.recordEvent(errorCategory, "Archive storage action rejected", "archive_storage_active")
            scheduleIntegrationDashboardRefresh()
            return
        }
        val operationId = checkNotNull(admission.operationId)
        val outcome = ArchiveStorageOperationOutcome()
        val startedOrCancelled = AtomicBoolean(false)
        val settled = AtomicBoolean(false)
        var lastStatus = initialStatus ?: ArchiveStorageJobStatus(
            mode = requestedMode,
            messageUk = "Готуємо архівну операцію",
            messageEn = "Preparing archive operation"
        )
        fun settle(error: Throwable?, rejected: Boolean = false) {
            if (!settled.compareAndSet(false, true)) return
            if (error != null) {
                recordChannelFailure(
                    "archive_storage_error",
                    "Archive storage operation failed",
                    error.diagnosticDetail("stage=archive_storage_operation")
                )
            }
            val detail = outcome.terminalError(error)
            val terminal = lastStatus.copy(
                mode = lastStatus.mode ?: requestedMode, operationId = operationId, running = false,
                error = detail,
                phase = if (detail != null) ArchiveStorageItemPhase.FAILED else lastStatus.phase,
                messageUk = if (detail == null) "Архівну операцію завершено" else "Архівну операцію завершено з помилками",
                messageEn = if (detail == null) "Archive operation completed" else "Archive operation completed with failures",
                updatedAtMs = System.currentTimeMillis()
            )
            var deferred: String? = null
            try {
                var saved = false
                synchronized(archiveStorageOperations) {
                    try {
                        saved = runCatching { settings.finishArchiveStorageOperation(operationId, terminal) }.getOrDefault(false)
                    } finally {
                        deferred = if (rejected) archiveStorageOperations.reject(operationId, deferIfBusy)
                            else archiveStorageOperations.finish(operationId)
                    }
                    if (rejected && deferred != null) {
                        runCatching { settings.deferArchiveStorageAudit(checkNotNull(deferred), queuedArchiveIds) }
                    }
                }
                runCatching {
                    val terminalError = detail ?: "archive_terminal_state_not_saved".takeUnless { saved }
                    store.recordEvent(
                        "archive_storage_terminal", "Archive storage action completed",
                        "operation_id=$operationId mode=${requestedMode.name.lowercase()} ok=${terminalError == null} error=${terminalError ?: "none"}"
                    )
                }
            } finally {
                runCatching { if (rejected) onRejected() else onFinished() }
                runCatching {
                    dashboardStateProvider.invalidateArchiveStorageSnapshot()
                    scheduleIntegrationDashboardRefresh()
                }
                if (!rejected) {
                    runCatching {
                        CollectorAutoStart.scheduleArchiveRetry(applicationContext, archiveRetryMinimumDelayMs())
                    }.onFailure {
                        store.recordEvent(
                            "archive_storage_retry_schedule_error",
                            "Could not rearm archive retry",
                            it.diagnosticDetail("stage=archive_retry_after_operation")
                        )
                    }
                }
                // Only an independently deferred request schedules another audit, never this failure.
                if (!rejected && deferred != null) {
                    mainHandler.post {
                        if (!settings.isUserShutdownRequested()) {
                            if (!archiveStorageExecutor.isShutdown) enqueueArchiveStorageMaintenance(null)
                            else runCatching {
                                applicationContext.startForegroundService(reconcileArchiveStorageIntent(applicationContext))
                            }.onFailure {
                                store.recordEvent(errorCategory, "Deferred archive audit remains pending", it.diagnosticDetail())
                            }
                        }
                    }
                }
                if (!archiveStorageExecutor.isShutdown) mainHandler.post { stopIfNoActiveRuntime() }
            }
        }
        val cancelQueued = {
            if (startedOrCancelled.compareAndSet(false, true)) {
                settle(RejectedExecutionException("Archive worker stopped before execution"), rejected = true)
            }
        }
        try {
            settings.prepareArchiveStorageRetryMetadata(System.currentTimeMillis())
            check(settings.beginArchiveStorageOperation(operationId, lastStatus)) { "Could not persist archive operation owner" }
            store.recordEvent("archive_storage_begin", "Archive storage action accepted",
                "operation_id=$operationId mode=${requestedMode.name.lowercase()}")
            archiveStorageOperations.acceptDeferredAudit(operationId)
            cancelQueuedArchiveWork = cancelQueued
            archiveStorageExecutor.execute {
                if (!startedOrCancelled.compareAndSet(false, true)) return@execute
                cancelQueuedArchiveWork = null
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                    val result = runCatching {
                        work(operationId) { status ->
                            outcome.record(status)
                            lastStatus = status
                            publishArchiveStorageStatus(operationId, status)
                        }
                    }
                    settle(result.exceptionOrNull())
                } catch (error: Throwable) {
                    // Includes failures before entering work; never strand process ownership.
                    settle(error)
                }
            }
        } catch (error: Throwable) {
            cancelQueuedArchiveWork = null
            if (startedOrCancelled.compareAndSet(false, true)) settle(error, rejected = true)
        }
    }

    private fun archiveStorageManager(): ArchiveStorageManager {
        return ArchiveStorageManager(
            archiveRoot = File(applicationContext.filesDir, "db_archive"),
            mainDatabaseFile = store.databaseFile(),
            debugDatabaseFile = applicationContext.getDatabasePath(DirectDebugDatabaseHelper.DATABASE_NAME),
            debugDatabaseFileProvider = { DirectDebugDatabaseResolver.databaseFile(applicationContext) },
            tripsDatabaseFile = applicationContext.getDatabasePath(com.bydcollector.collector.data.trips.TripDatabaseHelper.DATABASE_NAME),
            isRetentionProtected = archiveShareLeaseRegistry::isActive,
            isArchiveInUse = ::archiveFileOperationProtected
        )
    }

    private fun archiveFileOperationProtected(id: String): Boolean {
        // The short cutover/restore owns its raw files; a previous ZIP worker may still be running.
        if (DbMaintenanceCoordinator.currentOperation() != null) return true
        val pendingPath = settings.storageCutoverJournal()?.archivePath ?: return false
        return id.removeSuffix(".zip") == File(pendingPath).name
    }

    private fun publishArchiveStorageStatus(operationId: String, status: ArchiveStorageJobStatus) {
        val now = System.currentTimeMillis()
        val item = status.itemId?.removeSuffix(".zip.tmp")?.removeSuffix(".zip")?.let { archiveId ->
            status.phase?.let { phase ->
                ArchiveStorageItemState(archiveId, operationId, phase, status.stepIndex, status.stepCount,
                    now, now, error = status.error, errorDetail = status.errorDetail)
            }
        }
        check(settings.publishArchiveStorageProgress(operationId, status, item)) { "Could not persist archive progress" }
        store.recordEvent("archive_storage_phase", "Archive storage progress",
            "operation_id=$operationId item=${item?.archiveId ?: "none"} phase=${status.phase} " +
                "step=${status.stepIndex}/${status.stepCount} error=${status.error ?: "none"}\n${status.errorDetail.orEmpty()}")
        dashboardStateProvider.invalidateArchiveStorageSnapshot()
        scheduleIntegrationDashboardRefresh()
    }

    private fun maintenanceBlocksRuntimeStart(debugRuntime: Boolean = false): Boolean {
        settings.storageCutoverJournal()?.let { journal ->
            if ((journal.family == DirectDebugDatabaseHelper.SCHEMA_FAMILY) == debugRuntime) return true
        }
        if (restoringRuntime.get() && isRuntimeOwner()) return false
        if (maintenanceActive.get()) {
            return (activeMaintenanceOperation == DbMaintenanceOperation.DEBUG_ARCHIVE) == debugRuntime
        }
        DbMaintenanceCoordinator.currentOperation()?.let { operation ->
            return !maintenanceResumeAllowed.get() &&
                (operation == DbMaintenanceOperation.DEBUG_ARCHIVE) == debugRuntime
        }
        if (settings.dbMaintenanceStatus().running) {
            settings.recoverInterruptedDbMaintenanceIfNeeded("runtime_start_guard")
            return false
        }
        return false
    }

    private fun keepAliveStopRetryBlockedByMaintenance(): Boolean {
        return maintenanceActive.get() || CollectorSettings.isDbMaintenanceRunning(applicationContext)
    }

    private fun archiveStorageRetryBlocked(): Boolean =
        settings.isUserShutdownRequested() || settings.dbMaintenanceStatus().running ||
            isMaintenanceRunningInProcess() || DatabaseMaintenanceService.isRunning()

    private fun isRuntimeOwner(): Boolean = Looper.myLooper() == mainHandler.looper

    private fun requireRuntimeOwner() {
        check(isRuntimeOwner()) { "Collector runtime state must be changed on the main handler" }
    }

    private fun <T> runOnRuntimeOwnerBlocking(action: () -> T): T {
        if (isRuntimeOwner()) return action()
        val task = FutureTask<T> { action() }
        check(mainHandler.post(task)) { "Collector runtime owner is unavailable" }
        return try {
            task.get(RUNTIME_OWNER_HANDOFF_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (error: InterruptedException) {
            task.cancel(false)
            Thread.currentThread().interrupt()
            throw IllegalStateException("Interrupted while waiting for collector runtime owner", error)
        } catch (error: TimeoutException) {
            mainHandler.removeCallbacks(task)
            task.cancel(false)
            throw IllegalStateException("Timed out waiting for collector runtime owner", error)
        } catch (error: ExecutionException) {
            val cause = error.cause ?: error
            if (cause is RuntimeException) throw cause
            throw IllegalStateException("Collector runtime owner action failed", cause)
        }
    }

    private fun recoverInterruptedMaintenanceIfNeeded(action: String) {
        if (action == ACTION_ARCHIVE_DATABASE || action == ACTION_ARCHIVE_DEBUG_DATABASE) return
        if (maintenanceActive.get()) return
        settings.recoverInterruptedDbMaintenanceIfNeeded("service_start:$action")
    }

    private fun recoverInterruptedArchiveStorageIfNeeded(action: String) {
        val result = runCatching {
            synchronized(archiveStorageOperations) {
                if (archiveStorageOperations.isActive()) return
                settings.recoverArchiveStorageAfterProcessRestart(UUID.randomUUID().toString())
            }
        }
        result.exceptionOrNull()?.let { error ->
            recordChannelFailure(
                "archive_storage_recovery_error",
                "Archive state recovery could not read item metadata",
                error.diagnosticDetail("stage=archive_storage_recovery_read")
            )
            dashboardStateProvider.invalidateArchiveStorageSnapshot()
            scheduleIntegrationDashboardRefresh()
            return
        }
        val pending = result.getOrNull() ?: return
        runCatching {
            store.recordEvent(
                "archive_storage_recovery_pending",
                "Archive state requires reconciliation",
                "action=$action operation_id=$pending"
            )
        }
        dashboardStateProvider.invalidateArchiveStorageSnapshot()
        scheduleIntegrationDashboardRefresh()
    }

    private fun createMqttCoordinator(client: MqttClientFacade): MqttPublishCoordinator {
        return MqttPublishCoordinator(
            client = client,
            outbox = store,
            retryStateStore = store,
            messageFactory = HaMqttMessageFactory(
                normalizedProvider = store,
                configProvider = { settings.mqttConfig() }
            ),
            configProvider = { settings.mqttConfig() },
            permissionProvider = { settings.mqttPermissions() },
            publicationJournal = (applicationContext as BydCollectorApplication).mqttPublicationJournal,
            storageDiagnostic = { category, detail -> recordChannelFailure(category, "MQTT storage operation failed", detail) }
        )
    }

    private fun createInfluxCoordinator(): InfluxExportCoordinator {
        return InfluxExportCoordinator(
            store = store,
            client = HttpInfluxClient(::recordInfluxDiagnostic),
            configProvider = { settings.influxConfig() },
            liveConfigProvider = { settings.influxConfig(includeCredentials = false) },
            enabledProvider = settings::isInfluxEnabled,
            diagnostics = ::recordInfluxDiagnostic
        )
    }

    private fun notificationText(
        mainEnabled: Boolean,
        debugEnabled: Boolean,
        keepAliveEnabled: Boolean,
        telegramEnabled: Boolean
    ): String {
        val base = when {
            mainEnabled && debugEnabled && keepAliveEnabled -> "Collector running + debug + keep-alive"
            mainEnabled && keepAliveEnabled -> "Collector running + keep-alive"
            debugEnabled && keepAliveEnabled -> "Debug polling running + keep-alive"
            keepAliveEnabled -> "Keep-alive running"
            mainEnabled && debugEnabled -> "Collector running + debug"
            debugEnabled -> "Debug polling running"
            mainEnabled -> "Collector running"
            else -> "Collector service running"
        }
        return if (telegramEnabled) "$base + Telegram" else base
    }

    private fun createTelegramCoordinator(): TelegramCoordinator? {
        if (!::tripRuntime.isInitialized) return null
        val application = applicationContext as BydCollectorApplication
        val coordinator = telegramCoordinator ?: run {
            val telegramStore = application.telegramStoreOrNull() ?: run {
                settings.setTelegramConnectionStatus(
                    "storage_error",
                    BydCollectorApplication.TELEGRAM_STORAGE_ERROR
                )
                return null
            }
            TelegramCoordinator(
            eventStore = businessStore,
            telegramStore = telegramStore,
            settings = settings,
            normalizer = vehicleStateNormalizer,
            dispatchSend = telegramDeliveryRuntime::dispatchSend,
            protectedTelegramIds = { telegramDeliveryRuntime.protectedTelegramIds },
            deliveryLaneAvailable = { !telegramDeliveryRuntime.hasInFlightDelivery },
            onConnectionTestSettled = { result ->
                if (result is TelegramSendResult.Success && settings.isTelegramEnabled()) {
                    requestTelegramRecovery(RECOVERY_MANUAL_TEST_SUCCESS)
                }
                mainHandler.post { stopIfNoActiveRuntime() }
            },
            currentEnergySnapshot = {
                BydCollectorApplication.trips(application).readEnergyRuntimeRow()?.let { row ->
                    com.bydcollector.collector.data.energy.EnergyStateCodec.decodeState(row.stateJson).currentSnapshot
                }
            },
            ecMeanKwhPer100Km = { ecCurrentMeanProvider.snapshot().meanKwhPer100Km },
            retainedEnergyAtBoundary = { session, boot, elapsed, through ->
                BydCollectorApplication.trips(application).energyAtBoundary(session, boot, elapsed, through)
                },
                measuredEnergyEdge = { session, boot, from, to, first ->
                    BydCollectorApplication.trips(application).measuredEnergyEdge(session, boot, from, to, first)
                }
            )
        }
        telegramDeliveryRuntime.attach(
            token = this,
            onReady = { postTelegramTickSchedule(it, telegramWorkGeneration.get()) },
            onFailure = ::handleTelegramExecutionFailure,
            onPendingResult = { outcome, acknowledge -> coordinator.settlePendingResult(outcome, acknowledge) },
            restoreAttempt = coordinator::restoreDeliveryAttempt,
            preparedAttemptAction = coordinator::preparedAttemptAction,
            discardPreparedAttempt = coordinator::discardPreparedAttempt,
            reconcileConflictingAttempt = coordinator::reconcileConflictingAttempt,
            acknowledgeAttempt = coordinator::acknowledgePersistedAttempt
        )
        telegramDeliveryRuntime.resume()
        return coordinator
    }

    private fun updateNotification(text: String) {
        if (lastNotificationText == text) return
        lastNotificationText = text
        runCatching {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification(text))
        }.onFailure { error ->
            store.recordEvent(
                "notification_update_error",
                "Collector notification update failed",
                "${error::class.java.simpleName}: ${error.message ?: "no message"}"
            )
        }
    }

    private fun handleForegroundServiceTimeout(startId: Int, fgsType: Int?) {
        if (!runtimeInitialized) {
            recordStartupEvent("foreground_service_timeout", "start_id=$startId storage_initializing=true")
            stopSelf(startId)
            return
        }
        store.recordEvent(
            "foreground_service_timeout",
            "Foreground service timeout; stopping collection",
            "start_id=$startId fgs_type=${fgsType?.toString() ?: "unknown"}"
        )
        stopCollection("foreground_service_timeout")
        stopSelf(startId)
    }

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(BuildConfig.COLLECTOR_DISPLAY_NAME)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            BuildConfig.COLLECTOR_DISPLAY_NAME,
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    companion object {
        @Volatile private var monitoredBusinessWorker: CallbackNormalizationWorker? = null
        @Volatile private var businessWorkerFailure: String? = null
        internal fun businessWorkerDiagnostic() =
            "worker_phase=${monitoredBusinessWorker?.phase() ?: "absent"} ${businessWorkerFailure.orEmpty()}"
        val ACTION_START: String = "${BuildConfig.ACTION_PREFIX}.action.START"
        val ACTION_SHUTDOWN: String = "${BuildConfig.ACTION_PREFIX}.action.SHUTDOWN"
        val ACTION_STOP: String = "${BuildConfig.ACTION_PREFIX}.action.STOP"
        val ACTION_START_DEBUG: String = "${BuildConfig.ACTION_PREFIX}.action.START_DEBUG"
        val ACTION_RECONCILE_DEBUG: String = "${BuildConfig.ACTION_PREFIX}.action.RECONCILE_DEBUG"
        val ACTION_CHECK_RUNTIME: String = "${BuildConfig.ACTION_PREFIX}.action.CHECK_RUNTIME"
        val ACTION_STOP_DEBUG: String = "${BuildConfig.ACTION_PREFIX}.action.STOP_DEBUG"
        val ACTION_RECONCILE_KEEP_ALIVE: String = "${BuildConfig.ACTION_PREFIX}.action.RECONCILE_KEEP_ALIVE"
        val ACTION_START_MQTT_EXPORT: String = "${BuildConfig.ACTION_PREFIX}.action.START_MQTT_EXPORT"
        val ACTION_RECONCILE_MQTT_EXPORT: String = "${BuildConfig.ACTION_PREFIX}.action.RECONCILE_MQTT_EXPORT"
        val ACTION_STOP_MQTT_EXPORT: String = "${BuildConfig.ACTION_PREFIX}.action.STOP_MQTT_EXPORT"
        val ACTION_START_INFLUX_EXPORT: String = "${BuildConfig.ACTION_PREFIX}.action.START_INFLUX_EXPORT"
        val ACTION_RECONCILE_INFLUX_EXPORT: String = "${BuildConfig.ACTION_PREFIX}.action.RECONCILE_INFLUX_EXPORT"
        val ACTION_STOP_INFLUX_EXPORT: String = "${BuildConfig.ACTION_PREFIX}.action.STOP_INFLUX_EXPORT"
        val ACTION_RECONCILE_TELEGRAM: String = "${BuildConfig.ACTION_PREFIX}.action.RECONCILE_TELEGRAM"
        val ACTION_TEST_TELEGRAM: String = "${BuildConfig.ACTION_PREFIX}.action.TEST_TELEGRAM"
        val ACTION_ARCHIVE_DATABASE: String = "${BuildConfig.ACTION_PREFIX}.action.ARCHIVE_DATABASE"
        val ACTION_ARCHIVE_DEBUG_DATABASE: String = "${BuildConfig.ACTION_PREFIX}.action.ARCHIVE_DEBUG_DATABASE"
        val ACTION_CANCEL_DATABASE_MAINTENANCE: String = "${BuildConfig.ACTION_PREFIX}.action.CANCEL_DATABASE_MAINTENANCE"
        val ACTION_RECONCILE_ARCHIVE_STORAGE: String = "${BuildConfig.ACTION_PREFIX}.action.RECONCILE_ARCHIVE_STORAGE"
        val ACTION_DELETE_ARCHIVES: String = "${BuildConfig.ACTION_PREFIX}.action.DELETE_ARCHIVES"
        const val EXTRA_ARCHIVE_IDS = "archiveIds"
        private const val EXTRA_ARCHIVE_MANUAL_RETRY = "archiveManualRetry"
        private const val EXTRA_FORCE_KEEP_ALIVE_STATUS_CHECK = "forceKeepAliveStatusCheck"
        private const val CHANNEL_ID = "collector"
        private const val NOTIFICATION_ID = 1001
        private const val STATUS_HEARTBEAT_INTERVAL_MS = 30_000L
        private const val DASHBOARD_RUNTIME_HEARTBEAT_MS = 2_000L
        private const val DATABASE_FOOTPRINT_INTERVAL_MS = 10_000L
        private const val KPI_PUBLISH_INTERVAL_MS = 1_000L
        private const val ACCESS_SELF_CHECK_INTERVAL_MS = 5 * 60_000L
        private const val ARCHIVE_RETRY_BLOCKED_DELAY_MS = 60_000L
        private const val TELEGRAM_TICK_INTERVAL_MS = 15_000L
        private const val RECOVERY_STARTUP = "startup"
        private const val RECOVERY_STARTUP_CREDENTIALS = "startup_credentials"
        private const val RECOVERY_VEHICLE_ON = "vehicle_on"
        private const val RECOVERY_NETWORK = "network"
        private const val RECOVERY_MANUAL_TEST_SUCCESS = "manual_test_success"
        private const val MQTT_MAINTENANCE_STOP_TIMEOUT_MS = 16_000L
        private const val INFLUX_MAINTENANCE_STOP_TIMEOUT_MS = 16_000L
        private const val TELEGRAM_MAINTENANCE_STOP_TIMEOUT_MS = 16_000L
        private const val RUNTIME_OWNER_HANDOFF_TIMEOUT_MS = 30_000L
        private const val USER_SHUTDOWN_STOP_TIMEOUT_MS = 16_000L
        private const val SHUTDOWN_SIGNAL_ADB_TIMEOUT_MS = 5_000
        private const val SHUTDOWN_ADB_AUTH_LOCK_TIMEOUT_MS = 3_000L
        private const val SHUTDOWN_FINALIZER_HANDOFF_OVERHEAD_MS = 10_000
        private const val USER_REOPEN_ADB_TIMEOUT_MS = UserShutdownShellPlanner.FINALIZER_WAIT_MS
        private const val USER_REOPEN_AUTH_LOCK_TIMEOUT_MS = 1_000L
        private const val TAG = "BYDCollectorService"
        private const val DEBUG_REASON_AUTOSTART = "autostart"
        private const val DEBUG_REASON_MANUAL = "manual"
        private val running = AtomicBoolean(false)
        private val userShutdownCoordinatorActive = AtomicBoolean(false)
        private val mainPollingRunning = AtomicBoolean(false)
        private val debugRunning = AtomicBoolean(false)
        private val mainRuntimeStatusRef = AtomicReference(RuntimeActionStatus.STOPPED)
        private val debugRuntimeStatusRef = AtomicReference(DebugRuntimeStatus.STOPPED)
        private val mqttRuntimeStatusRef = AtomicReference(RuntimeActionStatus.STOPPED)
        internal val mqttConnection = HaConnectionOwnership()
        private val influxRuntimeStatusRef = AtomicReference(RuntimeActionStatus.STOPPED)
        internal val influxConnection = HaConnectionOwnership()
        internal val influxRuntimeDiagnostics = InfluxRuntimeDiagnosticsProcess.instance
        private val maintenanceRunningInProcess = AtomicBoolean(false)
        private val archiveStorageOperations = ArchiveStorageOperationCoordinator()
        private val processMqttClientFacade = PahoMqttClientFacade()
        val archiveShareLeaseRegistry = ArchiveShareLeaseRegistry(
            elapsedRealtimeMs = { SystemClock.elapsedRealtime() }
        )

        private fun clientFlag(name: String) = com.bydcollector.collector.runtime.RuntimeClient.state.getBoolean(name)
        fun isRunning(): Boolean = if (BuildConfig.RUNTIME_CLIENT) clientFlag("running") else running.get()
        fun isUserShutdownInProgress(): Boolean = if (BuildConfig.RUNTIME_CLIENT) clientFlag("shutdown") else userShutdownCoordinatorActive.get()

        /** Clears stale shutdown suppression only after an explicit launcher open cancels shell finalization. */
        fun clearShutdownForExplicitReopen(context: Context, onPreviousFailure: (String) -> Unit = {}): Boolean {
            val appContext = context.applicationContext
            val settings = CollectorSettings(appContext)
            val hadShutdownState = settings.isUserShutdownRequested() ||
                settings.userShutdownPhase() != CollectorSettings.SHUTDOWN_PHASE_IDLE ||
                settings.shutdownListenerPreviousState() != null
            if (!hadShutdownState) return true
            if (!userShutdownCoordinatorActive.compareAndSet(false, true)) return false
            try {
                val adbResult = AdbLocalClient(File(appContext.filesDir, "adb_keys")).execShell(
                    command = UserShutdownShellPlanner.awaitFinalizerCommand(settings.userShutdownToken(), cancel = true),
                    timeoutMs = USER_REOPEN_ADB_TIMEOUT_MS,
                    authLockTimeoutMs = USER_REOPEN_AUTH_LOCK_TIMEOUT_MS
                )
                if (!adbResult.ok || !adbResult.output.contains(UserShutdownShellPlanner.RETIRED_MARKER)) {
                    settings.setUserShutdownPhase(
                        CollectorSettings.SHUTDOWN_PHASE_ERROR,
                        settings.userShutdownToken(),
                        "Explicit reopen could not cancel the pending shell finalizer: ${adbResult.error ?: adbResult.output.take(192)}"
                    )
                    return false
                }
                // Retirement permits reopening; it does not turn a failed cleanup into verified Shutdown.
                adbResult.output.lineSequence().filter { it.startsWith("result=error ") }.lastOrNull()?.let { failure ->
                    val detail = "token=${settings.userShutdownToken()} $failure"
                    runCatching {
                        (appContext as BydCollectorApplication).operationalEventJournal.append(
                            Instant.now().toString(), SystemClock.elapsedRealtime(),
                            "user_shutdown_previous_finalizer_error", "Previous shutdown cleanup failed", detail
                        )
                    }.onFailure { Log.e(TAG, "Could not persist previous shutdown error: $detail", it) }
                    onPreviousFailure(failure)
                }

                val component = ComponentName(
                    appContext,
                    com.bydcollector.collector.system.CollectorNotificationListenerService::class.java
                )
                val previousListenerState = settings.shutdownListenerPreviousState()
                if (previousListenerState != null) {
                    try {
                        val packageManager = appContext.packageManager
                        packageManager.setComponentEnabledSetting(
                            component,
                            previousListenerState,
                            PackageManager.DONT_KILL_APP
                        )
                        if (packageManager.getComponentEnabledSetting(component) != previousListenerState) {
                            settings.setUserShutdownPhase(
                                CollectorSettings.SHUTDOWN_PHASE_ERROR,
                                settings.userShutdownToken(),
                                "Could not restore the notification-listener component state"
                            )
                            return false
                        }
                    } catch (error: RuntimeException) {
                        settings.setUserShutdownPhase(
                            CollectorSettings.SHUTDOWN_PHASE_ERROR,
                            settings.userShutdownToken(),
                            "Could not restore the notification-listener component: ${error.message ?: error.javaClass.simpleName}"
                        )
                        return false
                    }
                    if (!settings.clearShutdownListenerPreviousState()) {
                        settings.setUserShutdownPhase(
                            CollectorSettings.SHUTDOWN_PHASE_ERROR,
                            settings.userShutdownToken(),
                            "Could not clear the saved notification-listener state"
                        )
                        return false
                    }
                }
                if (!settings.clearUserShutdownRequestIfSet()) return false
                settings.clearRuntimeManualStops()
                if (previousListenerState != null && previousListenerState != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                    val rebind = runCatching { NotificationListenerService.requestRebind(component) }
                    if (rebind.isFailure) {
                        val error = rebind.exceptionOrNull()
                        settings.setUserShutdownPhase(
                            CollectorSettings.SHUTDOWN_PHASE_ERROR,
                            null,
                            "Shutdown suppression cleared but notification-listener rebind failed: ${error?.message ?: error?.javaClass?.simpleName}"
                        )
                        return false
                    }
                }
                return !settings.isUserShutdownRequested()
            } finally {
                userShutdownCoordinatorActive.set(false)
            }
        }
        fun isMainPollingRunning(): Boolean = if (BuildConfig.RUNTIME_CLIENT) clientFlag("main") else mainPollingRunning.get()
        fun isDebugRunning(): Boolean = if (BuildConfig.RUNTIME_CLIENT) clientFlag("debug") else debugRunning.get()
        private fun clientStatus(name: String) = com.bydcollector.collector.runtime.RuntimeClient.state.getString(name) ?: "STOPPED"
        fun mainRuntimeStatus(): RuntimeActionStatus = if (BuildConfig.RUNTIME_CLIENT) RuntimeActionStatus.valueOf(clientStatus("mainStatus")) else mainRuntimeStatusRef.get()
        fun debugRuntimeStatus(): DebugRuntimeStatus = if (BuildConfig.RUNTIME_CLIENT) DebugRuntimeStatus.valueOf(clientStatus("debugStatus")) else debugRuntimeStatusRef.get()
        fun mqttRuntimeStatus(): RuntimeActionStatus = if (BuildConfig.RUNTIME_CLIENT) RuntimeActionStatus.valueOf(clientStatus("mqttStatus")) else mqttRuntimeStatusRef.get()
        fun influxRuntimeStatus(): RuntimeActionStatus = if (BuildConfig.RUNTIME_CLIENT) RuntimeActionStatus.valueOf(clientStatus("influxStatus")) else influxRuntimeStatusRef.get()
        fun isMaintenanceRunningInProcess(): Boolean = if (BuildConfig.RUNTIME_CLIENT) clientFlag("maintenance") else
            maintenanceRunningInProcess.get() || DbMaintenanceCoordinator.currentOperation() != null
        fun isArchiveStorageActive(): Boolean = if (BuildConfig.RUNTIME_CLIENT) clientFlag("archive") else archiveStorageOperations.isActive()

        fun startIntent(context: Context, forceKeepAliveStatusCheck: Boolean = false): Intent =
            Intent(context, CollectorService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_FORCE_KEEP_ALIVE_STATUS_CHECK, forceKeepAliveStatusCheck)
            }

        fun shutdownIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_SHUTDOWN
        }

        fun stopIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_STOP
        }

        fun startDebugIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_START_DEBUG
        }

        fun checkRuntimeIntent(context: Context, force: Boolean): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_CHECK_RUNTIME
            putExtra(EXTRA_FORCE_KEEP_ALIVE_STATUS_CHECK, force)
        }

        fun reconcileDebugIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_RECONCILE_DEBUG
        }

        fun stopDebugIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_STOP_DEBUG
        }

        fun keepAliveIntent(context: Context, forceKeepAliveStatusCheck: Boolean = false): Intent =
            Intent(context, CollectorService::class.java).apply {
                action = ACTION_RECONCILE_KEEP_ALIVE
                putExtra(EXTRA_FORCE_KEEP_ALIVE_STATUS_CHECK, forceKeepAliveStatusCheck)
            }

        fun keepAliveStopRetryIntent(context: Context, retryAttempt: Int): Intent =
            Intent(context, CollectorService::class.java).apply {
                action = CollectorAutoStart.ACTION_KEEP_ALIVE_STOP_RETRY
                putExtra(CollectorAutoStart.EXTRA_KEEP_ALIVE_STOP_RETRY_ATTEMPT, retryAttempt)
            }

        fun startMqttExportIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_START_MQTT_EXPORT
        }

        fun reconcileMqttExportIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_RECONCILE_MQTT_EXPORT
        }

        fun stopMqttExportIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_STOP_MQTT_EXPORT
        }

        fun startInfluxExportIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_START_INFLUX_EXPORT
        }

        fun reconcileInfluxExportIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_RECONCILE_INFLUX_EXPORT
        }

        fun stopInfluxExportIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_STOP_INFLUX_EXPORT
        }

        fun reconcileTelegramIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_RECONCILE_TELEGRAM
        }

        fun testTelegramIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_TEST_TELEGRAM
        }

        fun archiveDatabaseIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_ARCHIVE_DATABASE
        }

        fun archiveDebugDatabaseIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_ARCHIVE_DEBUG_DATABASE
        }

        fun cancelDatabaseMaintenanceIntent(context: Context): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_CANCEL_DATABASE_MAINTENANCE
        }

        fun reconcileArchiveStorageIntent(context: Context, manualRetry: Boolean = false): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_RECONCILE_ARCHIVE_STORAGE
            putExtra(EXTRA_ARCHIVE_MANUAL_RETRY, manualRetry)
        }

        fun deleteArchivesIntent(context: Context, ids: ArrayList<String>): Intent = Intent(context, CollectorService::class.java).apply {
            action = ACTION_DELETE_ARCHIVES
            putStringArrayListExtra(EXTRA_ARCHIVE_IDS, ids)
        }
    }
}

internal fun <T> awaitShutdownFuture(
    future: java.util.concurrent.Future<T>?,
    deadlineElapsedMs: Long,
    fallback: T,
    elapsedMs: () -> Long = SystemClock::elapsedRealtime
): T {
    if (future == null) return fallback
    val remaining = (deadlineElapsedMs - elapsedMs()).coerceAtLeast(0L)
    if (remaining == 0L && !future.isDone) return fallback
    return try {
        future.get(remaining, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        fallback
    } catch (_: Exception) {
        fallback
    }
}

internal fun awaitShutdownWorkers(
    futures: List<java.util.concurrent.Future<Boolean>?>,
    deadlineElapsedMs: Long,
    elapsedMs: () -> Long = SystemClock::elapsedRealtime
): Boolean {
    var drained = true
    // Do not short-circuit: even after one failure, allow siblings their remaining grace.
    futures.forEach { if (!awaitShutdownFuture(it, deadlineElapsedMs, false, elapsedMs)) drained = false }
    return drained
}

internal fun awaitSerializedExecutorAction(
    executor: ExecutorService,
    executorThreadName: String,
    timeoutMs: Long,
    action: () -> Unit
): Boolean {
    if (Thread.currentThread().name == executorThreadName) return runCatching(action).isSuccess
    val future = try {
        executor.submit(action)
    } catch (_: RejectedExecutionException) {
        return false
    }
    return try {
        future.get(timeoutMs, TimeUnit.MILLISECONDS)
        true
    } catch (_: TimeoutException) {
        false
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (_: Exception) {
        false
    }
}

internal fun awaitExecutorTermination(
    executor: ExecutorService,
    executorThreadName: String,
    timeoutMs: Long
): Boolean {
    if (Thread.currentThread().name == executorThreadName) return false
    return try {
        executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
}
