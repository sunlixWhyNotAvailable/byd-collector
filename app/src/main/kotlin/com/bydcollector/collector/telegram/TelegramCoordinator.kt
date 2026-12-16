package com.bydcollector.collector.telegram

import com.bydcollector.collector.data.local.TelemetryStore
import com.bydcollector.collector.data.local.TelegramDeliveryReceipt
import com.bydcollector.collector.data.local.TelegramStore
import com.bydcollector.collector.data.local.TelegramOutboxEntry
import com.bydcollector.collector.data.local.TelegramOutboxMessage
import com.bydcollector.collector.data.local.TelegramEnqueueResult
import com.bydcollector.collector.diagnostics.diagnosticSha256
import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.input.BusinessInputContinuity
import com.bydcollector.collector.data.input.BusinessInputDelta
import com.bydcollector.collector.data.input.BusinessInputStore
import com.bydcollector.collector.data.input.BusinessPage
import com.bydcollector.collector.service.TelegramHistoryRepair
import com.bydcollector.collector.data.normalized.VehicleStateNormalizer
import com.bydcollector.collector.data.polling.PollOrigin
import com.bydcollector.collector.data.polling.PollSampleSource
import com.bydcollector.collector.data.energy.EnergySnapshot
import com.bydcollector.collector.data.trips.TripCompletionIntent
import com.bydcollector.collector.data.trips.TripCompletionIntentCodec
import com.bydcollector.collector.data.trips.TripTime
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.service.TelegramDetectedEvent
import com.bydcollector.collector.service.TelegramEventConfig
import com.bydcollector.collector.service.TelegramEventEngine
import com.bydcollector.collector.service.TelegramEventResult
import com.bydcollector.collector.service.TelegramEventState
import com.bydcollector.collector.service.TelegramTelemetryHealthSnapshot
import com.bydcollector.collector.service.TelegramLocationSnapshot
import com.bydcollector.collector.service.TelegramPowerOffSnapshot
import com.bydcollector.collector.util.diagnosticDetail
import java.util.LinkedHashMap
import java.util.UUID
import java.util.concurrent.CompletableFuture
import org.json.JSONArray

internal data class TelegramPowerOffPreparation(
    val priorityKeys: List<String>,
    val eventDeadlineAtMs: Long?
)

class TelegramCoordinator internal constructor(
    private val eventStore: TelemetryStore,
    private val telegramStore: TelegramStore,
    private val settings: CollectorSettings,
    private val normalizer: VehicleStateNormalizer,
    private val dispatchSend: (TelegramDeliveryAttempt) -> Unit,
    private val retryPolicy: TelegramRetryPolicy = TelegramRetryPolicy(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val currentEnergySnapshot: () -> EnergySnapshot? = { null },
    private val protectedTelegramIds: () -> Set<Long> = { emptySet() },
    private val deliveryLaneAvailable: () -> Boolean = { true },
    private val onConnectionTestSettled: (TelegramSendResult) -> Unit = {},
    private val ecMeanKwhPer100Km: () -> Double? = { null },
    private val retainedEnergyAtBoundary: (String, String, Long, Long) -> EnergySnapshot? = { _, _, _, _ -> null },
    private val measuredEnergyEdge: (String, String, Long, Long, Boolean) -> EnergySnapshot? = { _, _, _, _, _ -> null }
) {
    private var engine = createEngine(loadDetectorState())
    @Volatile var detectorDeadlineAtMs: Long? = engine.nextDetectorDeadlineAtMs()
        private set
    private var enabledRuntimeStartedAtMs: Long? = null
    private var startupRecoveryPending = true
    private var historyRepairAttempted = false

    /** Runs on the existing ordered owner, without invoking a detector or making a vehicle GET. */
    internal fun processCommands(runtime: Map<String, String>, powerObservedAtMs: Long?, location: () -> TelegramLocationSnapshot?,
        latestTrip: () -> com.bydcollector.collector.data.trips.TripSession?) {
        if (!settings.isTelegramEnabled() || !settings.isTelegramCommandsEnabled()) return
        val credentials = TelegramCredentials.snapshot(settings)
        val scope = TelegramCommands.scope(credentials.token, credentials.chatId)
        val language = telegramLanguage()
        repeat(20) {
            val request = telegramStore.commands.pending(scope) ?: return
            try {
                if (request.payload == null) {
                    val liveBoot = com.bydcollector.collector.data.polling.LivePollSource.liveBootId
                    val battery = when (request.command) {
                        TelegramCommand.BATTERY, TelegramCommand.STATUS_DETAILED -> eventStore.batteryCommandState(liveBoot)
                        else -> null
                    }
                    val observations = battery?.rows ?: when (request.command) {
                        TelegramCommand.HELP, TelegramCommand.COLLECTOR -> emptyList()
                        else -> eventStore.normalizedCurrentState()
                    }
                    fun value(key: String) = observations.firstOrNull { it.fieldKey == key }
                        ?.takeIf(TelegramCommandReports::usable)?.valueNumber
                    val detector = engine.state
                    val active = detector.chargingActive.takeIf { detector.chargingEvidenceKnown &&
                        detector.detectorTiming.bootId == liveBoot }
                    val charging = engine.commandChargingReport(value("soc"), value("battery_remaining_energy_kwh"),
                        value("battery_charge_power_kw"), language, active) + mapOf("charging_status" to when (active) {
                            true -> if (language == TelegramTemplateLanguage.UK) "триває" else "active"
                            false -> if (language == TelegramTemplateLanguage.UK) "не триває" else "inactive"
                            null -> "n/a"
                        })
                    val trip = if (request.command == TelegramCommand.TRIP)
                        engine.commandTripReport(currentEnergySnapshot(), language, liveBootId = liveBoot, latestTrip = latestTrip) else null
                    val latitude = observations.firstOrNull { it.fieldKey == "location_latitude" }?.takeIf(TelegramCommandReports::usable)
                    val longitude = observations.firstOrNull { it.fieldKey == "location_longitude" }?.takeIf(TelegramCommandReports::usable)
                    val reportLocation = if (request.command != TelegramCommand.LOCATION) null
                    else if (latitude?.valueNumber != null && longitude?.valueNumber != null && latitude.observedAt == longitude.observedAt &&
                        latitude.valueNumber in -90.0..90.0 && longitude.valueNumber in -180.0..180.0) {
                        com.bydcollector.collector.service.telegramLocationSnapshot(com.bydcollector.collector.data.trips.TripCompletionLocation(
                            latitude.valueNumber, longitude.valueNumber, latitude.observedAt))
                    } else location()
                    val payload = TelegramCommandReports.render(request.command, request.template, language,
                        settings.telegramCommandConfig(), observations, trip, charging, runtime,
                        reportLocation, settings.telegramNavigatorMask(), chargingActive = active,
                        ecMeanKwhPer100Km = ecMeanKwhPer100Km(), auxVoltageSource = settings.auxVoltageSource(),
                        powerObservedAtMs = powerObservedAtMs,
                        chargingObservedAtMs = if (active != null) detector.confirmedChargingObservedAtMs else null,
                        forecast = if (active == true) engine.commandForecast() else null,
                        cellSourcesCompatible = battery?.cellSourcesCompatible == true)
                    telegramStore.commands.freeze(request, payload)
                    val quality = observations.joinToString(";") { "${it.fieldKey}:${it.quality}:${it.observedAt}" }
                    try {
                        eventStore.recordEvent("telegram_command_rendered", "Telegram command reply prepared",
                            "command=${request.command.name} energy_reason=${trip?.optString("energy_reason")} sources=$quality")
                    } catch (logging: Exception) {
                        android.util.Log.e("TelegramCommands", "Reply is durable; source diagnostic failed", logging)
                    }
                }
                val frozen = checkNotNull(telegramStore.commands.pending(scope))
                if (!telegramStore.enqueueCommand(frozen)) return
            } catch (error: Exception) {
                if (error is InterruptedException) throw error
                val diagnostic = com.bydcollector.collector.diagnostics.DiagnosticShareSanitizer()
                    .sanitizeText(error.diagnosticDetail("stage=telegram_command_reply command=${request.command.name}"))
                try { telegramStore.commands.postpone(request, diagnostic) }
                catch (retention: Exception) { error.addSuppressed(retention); throw error }
                try { eventStore.recordEvent("telegram_command_reply_error", "Telegram command reply retained for retry", diagnostic) }
                catch (logging: Exception) {
                    error.addSuppressed(logging)
                    android.util.Log.e("TelegramCommands", diagnostic, logging)
                }
            }
        }
    }

    private data class HistoryJob(val owner: Long, val key: String, val before: TelegramEventState,
        val result: CompletableFuture<TelegramHistoryRepair.Result>)
    private var historyJob: HistoryJob? = null
    internal val historyRepairRunning: Boolean get() = historyJob?.result?.isDone == false

    /** False keeps the head page unacknowledged while detached replay is in progress. */
    internal fun recoverInitialHistory(page: BusinessPage, owner: Long, executor: java.util.concurrent.Executor,
        wake: () -> Unit, checkpoint: (Long?) -> BusinessInputStore.ReplaySeed,
        history: (String, Long, Long) -> Sequence<BusinessInputDelta>): Boolean {
        if (historyRepairAttempted) return true
        check(businessBatch == null)
        try {
            val before = engine.state
            val job = historyJob
            if (job != null) {
                if (!job.result.isDone) return false
                historyJob = null
                if (job.owner == owner && job.key == page.key && job.before === before) {
                    val result = job.result.get()
                    telegramStore.saveTelegramRuntimeState(result.state.toJson(), nowMs())
                    engine = createEngine(result.state)
                    detectorDeadlineAtMs = engine.nextDetectorDeadlineAtMs()
                    historyRepairAttempted = true
                    eventStore.recordEvent("telegram_initial_history_recovered", "Telegram initial history examined",
                        "reason=${result.reason} inputs=${result.inputs} restored_keys=${result.restoredKeys} " +
                            "distance_complete=${result.state.bootTotalDistanceComplete} start_soc_known=${result.state.bootStartSoc != null}")
                    return true
                }
            }
            // Trips can already be far ahead of this page. A fresh ON belongs to
            // the ordered detector and must not start recovery of the preceding boot.
            val head = page.entries.first()
            val energy = head.energy
            val id = energy?.powerSessionId
            val prefix = "energy:business:${page.generation}:"
            val onId = id?.takeIf { it.startsWith(prefix) }?.removePrefix(prefix)?.toLongOrNull()
            val migrated = before.initialSeedRecoveryVersion >= 2
            val anonymousLoss = before.initialSeedRecoveryVersion < 3 && before.rawSourceInputs.values.any {
                !it.valid && it.lostGeneration == null && it.continuityBarrier?.generatorId?.startsWith("app-source-loss:") == true
            }
            var sourcesOnly = false
            if (migrated) {
                val missingStart = before.powerSession?.let {
                    before.initialSeedRecoveryVersion < 3 && (it.startSoc == null || !it.distance.startComplete)
                } == true
                val priorId = before.powerSession?.id ?: before.powerEnergyPoint?.powerSessionId ?: before.tripPowerSessionId
                sourcesOnly = energy?.active != true || id == null || priorId != id ||
                    (before.powerSession?.boundary != null && !missingStart) ||
                    head.trip?.confirmedPowerOn == true || onId != null && onId >= head.inputId
                if (sourcesOnly && !anonymousLoss) return true
            }
            val activeGroup = energy?.active == true && energy.powerSessionId == before.powerEnergyPoint?.powerSessionId
            val timing = before.detectorTiming
            val boot = timing.bootId ?: energy?.takeIf { it.active }?.sourceBootId
            val through = if (timing.bootId == boot) timing.evaluatedElapsedMs else energy?.sourceElapsedMs ?: 0L
            val config = eventConfig()
            val future = CompletableFuture.supplyAsync({
                val saved = checkpoint(onId.takeIf { migrated && !anonymousLoss })
                val cursors = saved.inputs.filterKeys { it in com.bydcollector.collector.service.TelegramOrderedInput.rawSourceKeys }
                    .mapValues { (_, input) ->
                        com.bydcollector.collector.service.TelegramRawSourceCursor(input.reading.rawValue,
                            input.reading.descValue, input.stamp, valid = input.reading.rawValue != null)
                    }
                val seed = saved.continuity.values.firstOrNull()?.let {
                    com.bydcollector.collector.service.TelegramOrderedInput.merge(cursors, emptyList(), it.stamp, 0L,
                        boot, saved.continuity).cursors
                } ?: cursors
                TelegramHistoryRepair.recover(before, config, normalizer, activeGroup && !sourcesOnly,
                    boot?.let { history(it, through, saved.afterId) } ?: emptySequence(), energy.takeUnless { sourcesOnly },
                    seed, powerInputId = onId)
            }, executor)
            historyJob = HistoryJob(owner, page.key, before, future)
            future.whenComplete { _, _ -> wake() }
            return false
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            historyRepairAttempted = true
            try {
                eventStore.recordEvent("telegram_initial_history_recovery_failed", "Telegram history recovery failed",
                    error.diagnosticDetail())
            } catch (logging: Exception) {
                error.addSuppressed(logging)
                android.util.Log.e("TelegramCoordinator", "Cannot record history recovery failure", error)
            }
            return true
        }
    }
    private class BusinessBatch {
        val messages = mutableListOf<TelegramOutboxMessage>()
        val events = mutableListOf<TelegramDetectedEvent>()
        val completions = linkedMapOf<Long, String>()
        val deliveries = mutableListOf<TelegramPowerOffPreparation>()
    }
    private var businessBatch: BusinessBatch? = null

    internal fun hasBusinessPageReceipt(key: String): Boolean = telegramStore.hasBusinessPageReceipt(key)

    /** Runs on the Telegram owner; no network work or cross-owner waits occur in the commit. */
    internal fun processBusinessPage(key: String, process: () -> Unit): Long? =
        processBusinessPage(key, null, process)

    internal fun processBusinessPage(key: String, activation: String?, process: () -> Unit): Long? {
        check(businessBatch == null) { "Nested Telegram business page" }
        if (telegramStore.hasBusinessPageReceipt(key)) return nextWakeAt(futureDetectorDeadline(), pendingQueueDeadline())
        val batch = BusinessBatch()
        val previousStartup = startupRecoveryPending
        businessBatch = batch
        try {
            if (activation != null && telegramStore.automaticEpoch()?.let { it != activation } == true) engine.reset()
            process()
            if (activation != null) check(settings.isTelegramEnabled()) { "Telegram disabled during detector batch" }
            val at = nowMs()
            val outcomes = telegramStore.commitTelegramEvents(
                batch.messages, engine.state.toJson(), at,
                protectedTelegramIds = protectedTelegramIds(), businessPageKey = key,
                pageCompletions = batch.completions.map { it.key to it.value },
                tripReportEvidence = batch.events.tripReportEvidence(), activation = activation
            )
            telegramStore.ensureDeliveryDurable()
            businessBatch = null
            detectorDeadlineAtMs = engine.nextDetectorDeadlineAtMs()
            recordQueued(batch.messages, batch.events, outcomes, at)
        } catch (error: Throwable) {
            businessBatch = null
            startupRecoveryPending = previousStartup
            try {
                engine = createEngine(loadDetectorState())
                detectorDeadlineAtMs = engine.nextDetectorDeadlineAtMs()
            } catch (recovery: Throwable) { error.addSuppressed(recovery) }
            throw error
        }
        var deadline = nextWakeAt(futureDetectorDeadline(), pendingQueueDeadline())
        batch.deliveries.forEach { deadline = nextWakeAt(deadline, deliverPreparedPowerOff(it)) }
        return deadline
    }

    internal fun releaseBusinessPageReceipt(key: String) = telegramStore.releaseBusinessPageReceipt(key)
    private var lastTelemetryHealthDiagnostic: String? = null
    private val locationKindsByDedupeKey = LinkedHashMap<String, String>(16, 0.75f, true)
    private val locationKindCacheLock = Any()
    private val sourceCounts = linkedMapOf<String, Long>()
    private val rejectedSourceRefs = linkedSetOf<String>()
    private val rejectedKeyRefs = linkedSetOf<String>()
    private val sourceOrigins = linkedSetOf<String>()
    private val delivery = TelegramDeliveryQueue(
        store = telegramStore,
        credentials = { synchronized(TelegramCredentials.lock) {
            val current = TelegramCredentials.snapshot(settings)
            TelegramDeliveryCredentials(settings.isTelegramEnabled(), current.token, current.chatId, settings.isTelegramCommandsEnabled())
        } },
        commitDelivery = ::commitDelivery,
        record = ::recordDelivery,
        nowMs = nowMs,
        retryPolicy = retryPolicy,
        deliveryLaneAvailable = deliveryLaneAvailable
    )

    fun onSourcePoll(
        pollId: Long,
        timestamp: String,
        source: PollSampleSource,
        readings: List<PollReading>,
        origin: PollOrigin,
        currentBootId: String,
        energySnapshot: EnergySnapshot? = null,
        continuityUpdates: Map<String, BusinessInputContinuity> = emptyMap(),
        requireCommit: Boolean = false,
        startedPowerSessionId: String? = null,
        onDiagnosticLegStarted: ((String) -> Unit)? = null
    ): Long? {
        activateEnabledRuntime() ?: return null
        val startupDeadline = ensureStartupRecovery(energySnapshot)
        val previousChargingActive = engine.state.chargingActive
        val previousBmsConflict = engine.state.bmsFinishHighPowerConflictActive
        val previousTripId = engine.state.tripId
        val eventNowMs = nowMs()
        val result = engine.onSourcePoll(
            pollId, timestamp, source, readings, origin, currentBootId,
            eventConfig(), eventNowMs, normalizer, energySnapshot,
            continuityUpdates = continuityUpdates,
            startedPowerSessionId = startedPowerSessionId,
            nowElapsedMs = android.os.SystemClock.elapsedRealtime()
        )
        val committed = handle(result)
        check(committed || !requireCommit) { "Telegram source batch rendering failed; input remains pending" }
        if (committed) {
            recordSourceDecisions(result, origin)
            result.chargingEtaStateDiagnosticDetail?.let { detail ->
                runCatching {
                    eventStore.recordEvent(
                        "telegram_charging_eta_state",
                        "Telegram charging ETA source state changed",
                        "origin=${origin.name.lowercase()} $detail"
                    )
                }
            }
        }
        // Only a leg created by this poll has a proven relation to this poll's Trips session.
        // Restored active/pending legs without metadata remain explicitly unlinked.
        if (committed) {
            result.state.tripId?.takeIf {
                it != previousTripId && result.state.tripPowerSessionId == null
            }?.let { legId ->
                runCatching { onDiagnosticLegStarted?.invoke(legId) }
            }
        }
        if (committed && result.state.chargingActive != previousChargingActive) {
            eventStore.recordEvent(
                "telegram_charging_transition",
                "Telegram charging evidence changed",
                "active=${result.state.chargingActive ?: "unknown"} source=${result.state.chargingEvidenceSource ?: "unknown"}"
            )
        }
        if (committed && !previousBmsConflict && result.state.bmsFinishHighPowerConflictActive) {
            eventStore.recordEvent(
                "telegram_bms_finish_power_conflict",
                "Telegram BMS finish conflicts with charging power",
                "bms_state=finished power_relation=gte_0_5_kw action=power_fallback"
            )
        }
        return nextWakeAt(futureDetectorDeadline(), nextWakeAt(startupDeadline, pendingQueueDeadline()))
    }

    /** The caller consumes this timer in the same durable order as telemetry. */
    fun evaluateDetectors(timestampMs: Long, bootId: String, elapsedMs: Long, energySnapshot: EnergySnapshot? = null): Long? {
        activateEnabledRuntime() ?: return null
        val result = engine.onDetectorTimer(eventConfig(), timestampMs, bootId, elapsedMs, normalizer, energySnapshot)
        check(handle(result)) { "Telegram detector timer rendering failed; input remains pending" }
        if (result.events.isNotEmpty()) eventStore.recordEvent(
            "telegram_detector_deadline", "Telegram stable-state deadline completed",
            "boot=$bootId elapsed_ms=$elapsedMs events=${result.events.joinToString(",") { it.type.key }}"
        )
        return nextWakeAt(futureDetectorDeadline(), pendingQueueDeadline())
    }

    private fun futureDetectorDeadline(): Long? = detectorDeadlineAtMs?.takeIf { it > nowMs() }

    /** Diagnostic writes never reset or disable the sender on failure. */
    internal fun bindTripDiagnosticParent(legId: String, powerSessionId: String) {
        runCatching {
            engine.bindTripPowerSession(legId, powerSessionId) { state ->
                if (businessBatch == null) telegramStore.saveTelegramRuntimeState(state.toJson(), nowMs())
            }
        }.onFailure { error ->
            runCatching {
                eventStore.recordEvent(
                    "telegram_diagnostic_correlation_error",
                    "Telegram trip diagnostic correlation could not be persisted",
                    "error=${error::class.java.simpleName}"
                )
            }
        }
    }

    fun tick(
        businessExpected: Boolean,
        health: TelegramTelemetryHealthSnapshot
    ): Long? {
        activateEnabledRuntime() ?: return null
        recoverOneBusinessPage()
        val startupDeadline = ensureStartupRecovery()
        val tickAtMs = nowMs()
        flushSourceDiagnostics(tickAtMs)
        telegramStore.pruneTelegramDeliveryReceipts(tickAtMs)
        val result = engine.onTick(
            eventConfig(),
            businessExpected,
            tickAtMs,
            health
        )
        handle(result)
        val detail = "expected=$businessExpected healthy=${health.confirmedHealthy} " +
            "failure_since_ms=${result.state.telemetryFailureSinceMs} sent=${result.state.telemetryOutageSent} " +
            "error=${health.error ?: "none"}"
        if (detail != lastTelemetryHealthDiagnostic) {
            eventStore.recordEvent("telegram_telemetry_health", "Telemetry availability evidence", detail)
            lastTelemetryHealthDiagnostic = detail
        }
        return nextWakeAt(futureDetectorDeadline(), nextWakeAt(startupDeadline,
            nextWakeAt(flushPending(), telegramStore.businessRecoveryDeadline())))
    }

    /** Accepts a durable Trips completion. The receipt and batch commit together. */
    internal fun acceptTripCompletion(
        intent: TripCompletionIntent,
        location: TelegramLocationSnapshot?
    ): TelegramPowerOffPreparation? {
        businessBatch?.completions?.get(intent.sequence)?.let { identity ->
            check(identity == intent.identity) { "Trip completion identity changed in business page" }
            return null
        }
        if (telegramStore.hasTripCompletionReceipt(intent.sequence, intent.identity)) return null
        check(settings.isTelegramEnabled()) { "Telegram completion is waiting for the enabled runtime" }
        return preparePowerOffConfirmed(
            snapshot = TelegramPowerOffSnapshot(intent.odometerKm, intent.soc, intent.tripEnergyKwh, intent.energySnapshot, intent.session, intent.identity),
            location = location,
            occurredAtMs = checkNotNull(TripTime.instant(intent.observedAt)).toEpochMilli(),
            completion = intent
        )
    }

    /** Local processing only; no network dependency in the Trips commit path. */
    internal fun preparePowerOffConfirmed(
        snapshot: TelegramPowerOffSnapshot = TelegramPowerOffSnapshot(),
        location: TelegramLocationSnapshot? = null,
        occurredAtMs: Long = nowMs(),
        completion: TripCompletionIntent? = null
    ): TelegramPowerOffPreparation? {
        activateEnabledRuntime() ?: return null
        val recovered = recoverStartupLocally(snapshot.energySnapshot, occurredAtMs)
        val pendingSummaryKey = engine.state.pendingPowerOffLocationTripId
            ?.takeIf { !engine.state.pendingPowerOffLocationSummaryDelivered }
            ?.let { "$it:summary" }
        val pendingLocationTripId = engine.state.pendingPowerOffLocationTripId
        val result = engine.onPowerOffConfirmed(eventConfig(), snapshot, location, occurredAtMs)
        check(handle(result, completion)) { "Telegram power-off batch could not be rendered atomically" }
        result.locationEligibilityReason?.let { reason ->
            eventStore.recordEvent(
                "telegram_location_eligibility",
                "Telegram power-off location eligibility evaluated",
                buildTelegramDiagnosticDetail(
                    dedupeKey = pendingLocationTripId?.let { "$it:location" },
                    eventType = TelegramEventType.TRIP_SUMMARY.key,
                    extra = "trigger=power_off reason=$reason"
                )
            )
        }
        val priorityKeys = buildList {
            recovered?.events
                ?.filter { it.type == TelegramEventType.TRIP_SUMMARY && !it.locationOnly }
                ?.forEach { add(it.dedupeKey) }
            pendingSummaryKey?.let(::add)
            result.events
                .filter { it.type == TelegramEventType.TRIP_SUMMARY && !it.locationOnly }
                .forEach { add(it.dedupeKey) }
            result.events.filter { it.locationOnly }.forEach { add(it.dedupeKey) }
        }.distinct()
        return TelegramPowerOffPreparation(
            priorityKeys = priorityKeys,
            eventDeadlineAtMs = nextWakeAt(recovered?.nextWakeAtMs, result.nextWakeAtMs)
        )
    }

    /** Performs network work only after the Trips close succeeds. */
    internal fun deliverPreparedPowerOff(preparation: TelegramPowerOffPreparation): Long? {
        businessBatch?.let {
            it.deliveries += preparation
            return preparation.eventDeadlineAtMs
        }
        var deadline = preparation.eventDeadlineAtMs
        preparation.priorityKeys.forEach { key ->
            deadline = nextWakeAt(deadline, flushPending(key, force = true))
        }
        deadline = nextWakeAt(deadline, flushPending())
        return nextWakeAt(deadline, pendingQueueDeadline())
    }

    /** Compatibility hook for direct callers; service uses the ordered two-phase API. */
    fun onPowerOffConfirmed(
        snapshot: TelegramPowerOffSnapshot = TelegramPowerOffSnapshot(),
        location: TelegramLocationSnapshot? = null
    ): Long? {
        val preparation = preparePowerOffConfirmed(snapshot, location) ?: return null
        return deliverPreparedPowerOff(preparation)
    }

    fun testConnection() {
        settings.setTelegramConnectionStatus("testing", null)
        val credentials = try { TelegramCredentials.snapshot(settings) }
        catch (error: com.bydcollector.collector.security.SecretAccessException) {
            settings.setTelegramConnectionStatus("storage_error", error.originalType)
            return
        }
        val request = TelegramSendMessage(
            botToken = credentials.token,
            chatId = credentials.chatId,
            text = "BYD Collector: Telegram connection test"
        )
        val selection = delivery.beginConnectionTest(
            request = request,
            requestKey = "manual:${UUID.randomUUID()}"
        )
        when (selection) {
            is TelegramConnectionSelection.Immediate -> finishConnectionTest(selection.result, request, null)
            is TelegramConnectionSelection.Ready -> dispatchSend(selection.attempt)
            TelegramConnectionSelection.Busy -> {
                settings.setTelegramConnectionStatus("failed", "sender_busy")
                runCatching { onConnectionTestSettled(TelegramSendResult.Failure(TelegramSendFailureKind.CONFIGURATION)) }
            }
        }
    }

    /** Current coordinator/store settles a process-owned HTTP result; no old store closure is retained. */
    internal fun settlePendingResult(
        outcome: TelegramPendingResult,
        onDurablySettled: () -> Unit
    ): Long? {
        val attempt = outcome.attempt
        if (attempt.persisted != null) {
            return nextWakeAt(delivery.settleReceivedAttempt(
                attempt = attempt,
                result = outcome.result,
                confirmedAtMs = outcome.confirmedAtMs,
                onDurablySettled = onDurablySettled
            ), telegramStore.businessRecoveryDeadline())
        }
        val result = delivery.settleReceivedConnectionTest(
            attempt = attempt,
            result = outcome.result,
            confirmedAtMs = outcome.confirmedAtMs,
            persistSuccess = { success ->
                val receipt = TelegramDeliveryReceipt(
                    dedupeKey = checkNotNull(attempt.dedupeKey),
                    eventType = attempt.eventType,
                    confirmedAtMs = outcome.confirmedAtMs,
                    telegramMessageId = success.messageId
                )
                try {
                    telegramStore.recordTelegramDelivery(receipt)
                } catch (error: Exception) {
                    if (error is InterruptedException) throw error
                    recordLocalReceiptFailure(
                        receipt, error, "requested_at_ms=${attempt.startedAtMs}"
                    )
                    throw error
                }
            },
            onDurablySettled = onDurablySettled
        )
        finishConnectionTest(result, attempt.request, attempt, outcome.confirmedAtMs)
        return runCatching { delivery.pendingDeadline() }.getOrNull()
    }

    private fun finishConnectionTest(
        result: TelegramSendResult,
        request: TelegramSendMessage,
        attempt: TelegramDeliveryAttempt?,
        confirmedAtMs: Long? = null
    ) = synchronized(TelegramCredentials.lock) {
        val credentialsStillMatch = try {
            val credentials = TelegramCredentials.snapshot(settings)
            credentials.token == request.botToken && credentials.chatId == request.chatId
        } catch (error: com.bydcollector.collector.security.SecretAccessException) {
            settings.setTelegramConnectionStatus("storage_error", error.originalType)
            false // The HTTP result is already settled; do not lose it to a later key failure.
        }
        when (result) {
            is TelegramSendResult.Success -> {
                if (credentialsStillMatch) {
                    runCatching { settings.setTelegramConnectionStatus("success", null) }
                    runCatching { telegramStore.unblockTelegramMessages(nowMs()) }
                }
                runCatching {
                    eventStore.recordEvent(
                        "telegram_connection_test_success",
                        "Telegram connection test succeeded",
                        "request_ref=${attempt?.dedupeKey?.let(::diagnosticSha256) ?: "none"} " +
                            "requested_at_ms=${attempt?.startedAtMs ?: "none"} " +
                            "http_confirmed_at_ms=${confirmedAtMs ?: "none"} " +
                            "message_id=${result.messageId ?: "none"}"
                    )
                }
            }
            is TelegramSendResult.Failure -> {
                if (credentialsStillMatch) {
                    runCatching { settings.setTelegramConnectionStatus("failed", result.kind.name.lowercase()) }
                }
                runCatching {
                    eventStore.recordEvent(
                        "telegram_connection_test_failed",
                        "Telegram connection test failed",
                        "request_ref=${attempt?.dedupeKey?.let(::diagnosticSha256) ?: "none"} " +
                            "requested_at_ms=${attempt?.startedAtMs ?: "none"} " +
                            "http_result_at_ms=${confirmedAtMs ?: "none"} ${failureDetail(result)}"
                    )
                }
            }
        }
        runCatching { onConnectionTestSettled(result) }
        Unit
    }

    fun credentialsChanged() {
        delivery.resetSession()
        telegramStore.unblockTelegramMessages(nowMs())
    }

    fun integrationDisabled() {
        flushSourceDiagnostics(nowMs())
        delivery.resetSession()
        // Delayed pages still own the detector baseline. The first page of a new epoch resets it.
        if (!eventStore.businessTelegram.hasPending() && eventStore.pendingBusinessInputs(1).isEmpty())
            telegramStore.saveTelegramRuntimeState(engine.reset().toJson(), nowMs())
        detectorDeadlineAtMs = engine.nextDetectorDeadlineAtMs()
        enabledRuntimeStartedAtMs = null
        startupRecoveryPending = true
    }

    fun flushPending(): Long? {
        return dispatchAttempt(delivery.beginAttempt("tick"))
    }

    private fun flushPending(dedupeKey: String, force: Boolean): Long? {
        return dispatchAttempt(delivery.beginAttempt("power_off", dedupeKey, expediteLocal = force))
    }

    /** Called only on the existing serialized Telegram worker after lifecycle guards. */
    fun recoverPending(trigger: String): Long? {
        activateEnabledRuntime() ?: return null
        val recovered = recoverStartupLocally()
        return nextWakeAt(recovered?.nextWakeAtMs, dispatchAttempt(delivery.beginRecovery(trigger)))
    }

    private fun dispatchAttempt(attempt: TelegramDeliveryAttempt?): Long? {
        if (attempt != null) dispatchSend(attempt)
        return pendingQueueDeadline()
    }

    internal fun restoreDeliveryAttempt(): TelegramDeliveryAttempt? =
        delivery.restorePersistedAttempt("app_recovery")

    internal fun preparedAttemptAction(attempt: TelegramDeliveryAttempt): TelegramPreparedAttemptAction =
        if (settings.isUserShutdownRequested()) TelegramPreparedAttemptAction.WAIT
        else delivery.preparedAttemptAction(attempt)

    internal fun reconcileConflictingAttempt(attempt: TelegramDeliveryAttempt, outcome: TelegramHelperOutcome,
        diagnostic: String): com.bydcollector.collector.data.local.TelegramPersistedDeliveryAttempt =
        delivery.reconcileConflictingAttempt(attempt, outcome, diagnostic)

    internal fun discardPreparedAttempt(attempt: TelegramDeliveryAttempt): Long? =
        nextWakeAt(delivery.discardPreparedAttempt(attempt), telegramStore.businessRecoveryDeadline())

    internal fun acknowledgePersistedAttempt(attempt: TelegramDeliveryAttempt): Long? =
        nextWakeAt(delivery.acknowledgePersistedAttempt(attempt), telegramStore.businessRecoveryDeadline())

    private fun pendingQueueDeadline(): Long? {
        if (businessBatch != null) return null
        return nextWakeAt(delivery.pendingDeadline(), telegramStore.businessRecoveryDeadline())
    }

    internal fun recoverOneBusinessPage() {
        if (!settings.isTelegramEnabled()) return
        val at = nowMs()
        val job = telegramStore.nextBusinessRecovery(at) ?: return
        try {
            val original = JSONArray(job.completionsJson)
            val completed = mutableListOf<TripCompletionIntent>()
            val events = mutableListOf<TelegramDetectedEvent>()
            val problems = mutableListOf<String>()
            for (index in 0 until original.length()) {
                try {
                    val intent = TripCompletionIntentCodec.decode(original.getJSONObject(index).toString())
                    if (job.messagesJson == null && !telegramStore.hasTripCompletionReceipt(intent.sequence, intent.identity)) {
                        events += recoverClosedTripEvents(intent, eventConfig())
                    }
                    completed += intent
                } catch (error: Exception) {
                    if (error is android.database.sqlite.SQLiteException || error is InterruptedException) throw error
                    problems += error.diagnosticDetail("Archived completion $index")
                }
            }
            if (job.messagesJson == null) {
                problems += "Full business-page event recovery is unproven: no saved detector inputs/results; " +
                    "closed completions were examined separately"
            }
            val messages = job.messagesJson?.let(::decodeTelegramMessages)
                ?: checkNotNull(renderTelegramBatch(events, ::render)) { "Recovered Telegram reports could not be rendered" }
            val outcomes = telegramStore.completeBusinessRecovery(job.pageKey, messages,
                completed.sortedBy { it.sequence }, events.tripReportEvidence(), at, protectedTelegramIds(),
                problems.takeIf { it.isNotEmpty() }?.joinToString("\n"))
            telegramStore.ensureDeliveryDurable()
            recordQueued(messages, events, outcomes, at)
            eventStore.recordEvent("telegram_business_recovery", "Archived Telegram work examined",
                "page_ref=${diagnosticSha256(job.pageKey)} restored=${messages.size} unresolved=${problems.size}")
        } catch (error: com.bydcollector.collector.data.local.TelegramRecoveryCapacityException) {
            telegramStore.waitForBusinessRecoveryCapacity(job.pageKey, error.queued, nowMs())
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            val changed = try { telegramStore.failBusinessRecovery(job.pageKey, error, false, nowMs()) }
            catch (persist: Exception) { error.addSuppressed(persist); throw error }
            if (changed) try {
                eventStore.recordEvent("telegram_business_recovery_error", "Archived Telegram work remains pending",
                    error.diagnosticDetail())
            } catch (logging: Exception) {
                error.addSuppressed(logging)
                throw error
            }
        }
    }

    private fun commitDelivery(
        attempt: TelegramDeliveryAttempt,
        entry: TelegramOutboxEntry,
        messageId: Long?,
        deliveredAtMs: Long
    ) {
        val deliveredState = stateAfterTripSummaryDelivery(engine.state, entry.dedupeKey, deliveredAtMs)
        try {
            val inserted = telegramStore.settleTelegramDeliverySuccess(
                attemptId = checkNotNull(attempt.persisted).attemptId,
                receipt = TelegramDeliveryReceipt(entry.dedupeKey, entry.eventType, deliveredAtMs, messageId),
                stateJson = deliveredState?.toJson()
            )
            if (inserted && deliveredState != null) {
                engine.markTripSummaryDelivered(entry.dedupeKey, deliveredAtMs)
            }
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            recordLocalReceiptFailure(
                TelegramDeliveryReceipt(entry.dedupeKey, entry.eventType, deliveredAtMs, messageId),
                error, "created_at_ms=${entry.createdAtMs} occurred_at_ms=${entry.occurredAtMs ?: "unknown"}"
            )
            try {
                engine = createEngine(loadDetectorState())
            } catch (recoveryError: Exception) {
                if (recoveryError is InterruptedException) Thread.currentThread().interrupt()
                error.addSuppressed(recoveryError)
            }
            throw error
        }
    }

    private fun recordLocalReceiptFailure(receipt: TelegramDeliveryReceipt, error: Exception, context: String) {
        try {
            eventStore.recordEvent(
                "telegram_message_local_commit_pending",
                "Telegram HTTP success is waiting for its local receipt",
                buildTelegramDiagnosticDetail(
                    dedupeKey = receipt.dedupeKey,
                    eventType = receipt.eventType,
                    location = knownLocationKind(receipt.dedupeKey),
                    extra = "delivery_state=known_success_local_commit_pending $context " +
                        "http_confirmed_at_ms=${receipt.confirmedAtMs} " +
                        "message_id=${receipt.telegramMessageId ?: "none"} storage_error=${error.diagnosticDetail()}"
                )
            )
        } catch (recordError: Exception) {
            if (recordError is InterruptedException) Thread.currentThread().interrupt()
            error.addSuppressed(recordError)
        }
    }

    private fun stateAfterTripSummaryDelivery(
        state: TelegramEventState,
        dedupeKey: String,
        deliveredAtMs: Long
    ): TelegramEventState? {
        val tripId = state.pendingPowerOffLocationTripId ?: return null
        if (dedupeKey != "$tripId:summary" || state.pendingPowerOffLocationSummaryDelivered) return null
        return state.copy(
            pendingPowerOffLocationSummaryDelivered = true,
            lastPersistedAtMs = deliveredAtMs
        )
    }

    private fun recordDelivery(kind: String, entry: TelegramOutboxEntry?, detail: String) {
        eventStore.recordEvent(
            "telegram_message_$kind",
            "Telegram delivery $kind",
            buildTelegramDiagnosticDetail(
                dedupeKey = entry?.dedupeKey,
                eventType = entry?.eventType ?: "queue",
                waitsForSummaryKey = entry?.waitsForSummaryKey,
                location = entry?.let { knownLocationKind(it.dedupeKey) },
                extra = detail
            )
        )
    }

    private fun ensureStartupRecovery(energySnapshot: EnergySnapshot? = null): Long? {
        val recovered = recoverStartupLocally(energySnapshot) ?: return null
        return nextWakeAt(recovered.nextWakeAtMs, dispatchAttempt(delivery.beginRecovery("startup")))
    }

    private fun recoverStartupLocally(energySnapshot: EnergySnapshot? = null, occurredAtMs: Long = nowMs()): TelegramEventResult? {
        if (!startupRecoveryPending) return null
        val (released, removed) = telegramStore.repairTelegramDependencies(protectedTelegramIds())
        if (released > 0 || removed > 0) eventStore.recordEvent(
            "telegram_dependency_repaired", "Telegram summary dependencies repaired",
            "released_by_receipt=$released removed_missing_parent=$removed")
        // Detector state is already durable. Source replay must precede any parked deadline.
        startupRecoveryPending = false
        return null
    }

    private fun activateEnabledRuntime(): Long? {
        if (!settings.isTelegramEnabled()) return null
        return enabledRuntimeStartedAtMs ?: nowMs().also { enabledRuntimeStartedAtMs = it }
    }

    private fun createEngine(state: TelegramEventState) = TelegramEventEngine(state, ecMeanKwhPer100Km, retainedEnergyAtBoundary, measuredEnergyEdge)

    private fun loadDetectorState(): TelegramEventState = telegramStore.loadTelegramRuntimeState { error, evidence ->
        val detail = "evidence=$evidence ${error.diagnosticDetail()}"
        try {
            eventStore.recordEvent("telegram_state_recovered", "Damaged Telegram detector state recovered", detail)
        } catch (loggingError: Exception) {
            error.addSuppressed(loggingError)
            android.util.Log.e("TelegramCoordinator", "Cannot record detector-state recovery; evidence=$evidence", error)
        }
    }

    private fun nextWakeAt(eventDeadlineAtMs: Long?, queueDeadlineAtMs: Long?): Long? {
        return listOfNotNull(eventDeadlineAtMs, queueDeadlineAtMs).minOrNull()
    }

    private fun handle(result: TelegramEventResult, completion: TripCompletionIntent? = null): Boolean {
        val messages = renderTelegramBatch(result.events, ::render)
        if (messages == null) {
            engine = createEngine(loadDetectorState())
            detectorDeadlineAtMs = engine.nextDetectorDeadlineAtMs()
            return false
        }
        val committedAt = nowMs()
        businessBatch?.let { batch ->
            batch.messages += messages
            batch.events += result.events
            completion?.let { batch.completions[it.sequence] = it.identity }
            detectorDeadlineAtMs = engine.nextDetectorDeadlineAtMs()
            return true
        }
        val outcomes = try {
            telegramStore.commitTelegramEvents(
                messages = messages,
                stateJson = if (result.shouldPersist) result.state.toJson() else null,
                nowMs = committedAt,
                completionSequence = completion?.sequence,
                completionIdentity = completion?.identity,
                protectedTelegramIds = protectedTelegramIds(),
                tripReportEvidence = result.events.tripReportEvidence()
            ).also { telegramStore.ensureDeliveryDurable() }
        } catch (error: Exception) {
            if (error is InterruptedException) throw error
            try {
                engine = createEngine(loadDetectorState())
                detectorDeadlineAtMs = engine.nextDetectorDeadlineAtMs()
            } catch (recoveryError: Exception) {
                if (recoveryError is InterruptedException) Thread.currentThread().interrupt()
                error.addSuppressed(recoveryError)
            }
            throw error
        }
        detectorDeadlineAtMs = engine.nextDetectorDeadlineAtMs()
        recordQueued(messages, result.events, outcomes, committedAt)
        return true
    }

    private fun List<TelegramDetectedEvent>.tripReportEvidence() =
        mapNotNull { event -> event.tripEnergyEvidence?.let { event.dedupeKey to it } }.toMap()

    private fun recordQueued(messages: List<TelegramOutboxMessage>, events: List<TelegramDetectedEvent>,
        outcomes: List<TelegramEnqueueResult>, committedAt: Long) {
        val eventsByDedupeKey = events.associateBy { it.dedupeKey }
        messages.zip(outcomes).forEach { (message, queued) ->
            if (queued.inserted) {
                val locationKind = telegramLocationKind(eventsByDedupeKey[message.dedupeKey], message.dedupeKey)
                rememberLocationKind(message.dedupeKey, locationKind)
                eventStore.recordEvent(
                    "telegram_event_queued",
                    "Telegram event queued",
                    buildTelegramDiagnosticDetail(
                        dedupeKey = message.dedupeKey,
                        eventType = message.eventType,
                        waitsForSummaryKey = message.waitsForSummaryKey,
                        location = locationKind,
                        extra = "occurred_at_ms=${message.occurredAtMs ?: "unknown"} " +
                            "created_at_ms=$committedAt " +
                            "source_ref=${eventsByDedupeKey[message.dedupeKey]?.sourceIdentityHash ?: "none"}" +
                            eventsByDedupeKey[message.dedupeKey]?.chargingEtaDiagnosticDetail
                                ?.takeIf(String::isNotBlank)?.let { " $it" }.orEmpty()
                    )
                )
            }
            if (queued.expiredCount > 0 || queued.overflowCount > 0 || queued.orphanCount > 0) {
                eventStore.recordEvent(
                    "telegram_outbox_pruned",
                    "Telegram outbox retention removed messages",
                    "expired=${queued.expiredCount} overflow=${queued.overflowCount} orphan_missing_parent=${queued.orphanCount}"
                )
            }
        }
    }

    private fun recordSourceDecisions(result: TelegramEventResult, origin: PollOrigin) {
        result.sourceOrderStats?.let { stats ->
            sourceOrigins += origin.name.lowercase()
            for ((reason, count) in listOf(
                "accepted" to stats.accepted, "seeded" to stats.seeded,
                "repeated" to stats.repeated, "older" to stats.older,
                "incomparable" to stats.incomparable, "conflicting_equal" to stats.conflictingEqual,
                "invalid" to stats.invalid
            )) sourceCounts[reason] = (sourceCounts[reason] ?: 0L) + count
            stats.rejectionReasons.forEach { (reason, count) ->
                val key = "rejected_$reason"
                sourceCounts[key] = (sourceCounts[key] ?: 0L) + count
            }
            // Bounded examples only; counts retain all rejects until the existing tick flushes them.
            stats.sourceRefs.take((8 - rejectedSourceRefs.size).coerceAtLeast(0)).forEach(rejectedSourceRefs::add)
            stats.keyRefs.take((16 - rejectedKeyRefs.size).coerceAtLeast(0)).forEach(rejectedKeyRefs::add)
        }
        result.detectorDecisions.forEach { decision ->
            runCatching {
                eventStore.recordEvent(
                    "telegram_detector_decision", "Telegram fresh-source decision",
                    "detector=${decision.detector} source_ref=${decision.sourceIdentityHash} " +
                        "source_at_ms=${decision.sourceAtMs} decided_at_ms=${decision.decisionAtMs} " +
                        "origin=${origin.name.lowercase()} candidate=${decision.candidate} " +
                        "confirmed=${decision.confirmed} reason=${decision.reason}"
                )
            }
        }
    }

    /** Uses the existing owner tick, never another polling loop or per-cache-sample log. */
    private fun flushSourceDiagnostics(atMs: Long) {
        if (sourceCounts.values.none { it > 0L }) return
        runCatching {
            eventStore.recordEvent(
                "telegram_source_order", "Telegram input ordering summary",
                sourceCounts.entries.joinToString(" ") { "${it.key}=${it.value}" } +
                    " processed_at_ms=$atMs origins=${sourceOrigins.joinToString(",")} " +
                    "source_refs=${rejectedSourceRefs.joinToString(",")} key_refs=${rejectedKeyRefs.joinToString(",")}")
        }.onSuccess {
            sourceCounts.clear()
            rejectedSourceRefs.clear()
            rejectedKeyRefs.clear()
            sourceOrigins.clear()
        }
    }

    private fun buildTelegramDiagnosticDetail(
        dedupeKey: String?,
        eventType: String,
        waitsForSummaryKey: String? = null,
        location: String? = null,
        extra: String? = null
    ): String = buildString {
        append("event=").append(eventType)
        dedupeKey?.let { key ->
            append(" dedupe_ref=").append(diagnosticSha256(key))
            telegramTripId(key)?.let { append(" trip_ref=").append(diagnosticSha256(it)) }
        }
        waitsForSummaryKey?.let { append(" dependency_ref=").append(diagnosticSha256(it)) }
        location?.let { append(" location=").append(it) }
        extra?.takeIf(String::isNotBlank)?.let { append(' ').append(it) }
    }

    private fun rememberLocationKind(dedupeKey: String, location: String) {
        synchronized(locationKindCacheLock) {
            locationKindsByDedupeKey[dedupeKey] = location
            while (locationKindsByDedupeKey.size > 128) {
                locationKindsByDedupeKey.entries.iterator().apply {
                    if (hasNext()) {
                        next()
                        remove()
                    }
                }
            }
        }
    }

    private fun knownLocationKind(dedupeKey: String): String? = synchronized(locationKindCacheLock) {
        locationKindsByDedupeKey[dedupeKey]
    }

    private fun telegramTripId(dedupeKey: String): String? = when {
        dedupeKey.endsWith(":summary") -> dedupeKey.removeSuffix(":summary")
        dedupeKey.endsWith(":location") -> dedupeKey.removeSuffix(":location")
        else -> null
    }

    private fun telegramLocationKind(event: TelegramDetectedEvent?, dedupeKey: String): String = when {
        event?.locationOnly == true || dedupeKey.endsWith(":location") -> "only"
        event?.textSuffix?.isNotBlank() == true -> "attached"
        else -> "none"
    }

    private fun render(event: TelegramDetectedEvent): TelegramOutboxMessage? {
        val tripTemplateLimitRevision = if (event.type == TelegramEventType.TRIP_SUMMARY && !event.locationOnly) {
            settings.telegramTripTemplateLimitRevision()
        } else {
            null
        }
        val language = telegramLanguage()
        val savedTemplate = settings.telegramTemplate(event.type.key)
        val rendered = renderTelegramPayload(event, savedTemplate, language)
        if (tripTemplateLimitRevision != null) {
            settings.setTelegramTripTemplateLimitState(rendered.limitState, tripTemplateLimitRevision)
        }
        if (rendered.usedFallback) {
            eventStore.recordEvent(
                "telegram_template_fallback",
                "Telegram custom template was invalid; built-in fallback rendered",
                "event=${event.type.key} reason=invalid_custom_template"
            )
        }
        val payload = rendered.text
        if (payload == null) {
            eventStore.recordEvent(
                "telegram_template_invalid",
                "Telegram event skipped because its template is invalid",
                "event=${event.type.key} errors=${rendered.errors.joinToString(",") { it.kind.name.lowercase() }}"
            )
            return null
        }
        return TelegramOutboxMessage(
            dedupeKey = event.dedupeKey,
            eventType = event.type.key,
            payload = payload,
            waitsForSummaryKey = event.waitsForSummaryKey,
            occurredAtMs = event.occurredAtMs
        )
    }

    private fun telegramLanguage(): TelegramTemplateLanguage = when (settings.uiLanguageCode().trim().lowercase()) {
        "uk", "ua", "uk-ua" -> TelegramTemplateLanguage.UK
        else -> TelegramTemplateLanguage.EN
    }

    private fun eventConfig(): TelegramEventConfig {
        val enabled = if (settings.isTelegramEnabled()) {
            TelegramEventType.entries.filterTo(mutableSetOf()) { settings.isTelegramEventEnabled(it.key) }
        } else {
            emptySet()
        }
        return TelegramEventConfig(
            enabledEvents = enabled,
            chargeStepPercent = settings.telegramChargeStepPercent(),
            commandReportsEnabled = settings.isTelegramCommandsEnabled(),
            acEtaSelection = settings.telegramAcEtaSelection(),
            dcEtaSelection = settings.telegramDcEtaSelection(),
            lowVoltageThreshold = settings.telegramLowVoltageThreshold().toDouble(),
            auxVoltageSource = settings.auxVoltageSource(),
            unavailableDelayMs = settings.telegramUnavailableDelayMinutes() * 60_000L,
            tripEndDelayMs = settings.telegramTripEndDelaySeconds() * 1_000L,
            sendLocation = settings.isTelegramSendLocationEnabled(),
            language = telegramLanguage(),
            navigatorMask = TelegramNavigatorMask.sanitize(settings.telegramNavigatorMask())
        )
    }

    private fun failureDetail(result: TelegramSendResult.Failure): String {
        return telegramFailureDetail(result)
    }
}

/** Joins one poll's results without waiting or changing either owner's execution order. */
internal fun correlateTripDiagnostic(
    legId: String,
    powerSession: CompletableFuture<String?>,
    isCurrent: () -> Boolean,
    enqueue: (() -> Unit) -> Unit,
    bind: (String, String) -> Unit
) {
    if (legId.isBlank()) return
    powerSession.thenAccept { resolved ->
        val parentId = resolved?.trim()?.takeIf(String::isNotEmpty) ?: return@thenAccept
        if (!isCurrent()) return@thenAccept
        enqueue {
            if (isCurrent()) bind(legId, parentId)
        }
    }
}

internal fun renderTelegramBatch(
    events: List<TelegramDetectedEvent>,
    render: (TelegramDetectedEvent) -> TelegramOutboxMessage?
): List<TelegramOutboxMessage>? {
    val rendered = events.map(render)
    return rendered.filterNotNull().takeIf { it.size == rendered.size }
}

internal fun renderTelegramPayload(
    event: TelegramDetectedEvent,
    savedTemplate: String?,
    language: TelegramTemplateLanguage
): TelegramTemplateRenderResult {
    if (event.locationOnly) {
        val payload = event.textSuffix.orEmpty()
        val length = payload.codePointCount(0, payload.length)
        val errors = when {
            payload.isBlank() -> listOf(TelegramTemplateError(TelegramTemplateErrorKind.EMPTY))
            length > TELEGRAM_MESSAGE_MAX_CHARS -> listOf(
                TelegramTemplateError(TelegramTemplateErrorKind.TOO_LONG, actualLength = length)
            )
            else -> emptyList()
        }
        return TelegramTemplateRenderResult(
            payload.takeIf { errors.isEmpty() },
            errors,
            if (errors.any { it.kind == TelegramTemplateErrorKind.TOO_LONG }) {
                TelegramPayloadLimitState.WITH_LOCATION
            } else {
                TelegramPayloadLimitState.NONE
            }
        )
    }

    fun render(template: String): TelegramTemplateRenderResult = TelegramTemplateRenderer.render(
        event.type,
        TelegramTemplateCatalog.templateForRendering(event.type, template, language, event.omitCurrent, event.variables),
        event.variables
    )

    val defaultTemplate = TelegramTemplateCatalog.defaultTemplate(event.type, language)
    val selected = render(savedTemplate ?: defaultTemplate)
    val templateTooLong = selected.errors.any { it.kind == TelegramTemplateErrorKind.TOO_LONG }
    val fallback = savedTemplate?.takeIf { selected.text == null }?.let { render(defaultTemplate) }
    val base = selected.text ?: fallback?.text ?: return selected
    val suffix = event.textSuffix.orEmpty()
    val combined = if (suffix.isEmpty()) base else {
        base.trimEnd('\r', '\n') + "\n\n" + suffix.trimStart('\r', '\n')
    }
    val locationTooLong = combined.codePointCount(0, combined.length) > TELEGRAM_MESSAGE_MAX_CHARS
    val payload = if (locationTooLong) base else combined
    val limitState = when {
        templateTooLong -> TelegramPayloadLimitState.TEMPLATE
        locationTooLong && suffix.isNotEmpty() -> TelegramPayloadLimitState.WITH_LOCATION
        else -> TelegramPayloadLimitState.NONE
    }
    return TelegramTemplateRenderResult(
        payload,
        emptyList(),
        limitState,
        usedFallback = fallback?.text != null && selected.errors.any { it.kind != TelegramTemplateErrorKind.TOO_LONG }
    )
}
