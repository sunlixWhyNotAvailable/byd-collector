package com.bydcollector.collector.data.local

import android.app.Application
import com.bydcollector.collector.data.callback.CallbackDelivery
import com.bydcollector.collector.data.callback.CallbackImportResult
import com.bydcollector.collector.data.input.BusinessInputTimerSource
import com.bydcollector.collector.data.polling.PollSampleSource
import com.bydcollector.collector.data.polling.PollOrigin
import com.bydcollector.collector.data.normalized.VehicleStateNormalizer
import com.bydcollector.collector.diagnostics.OperationalEventJournal
import com.bydcollector.collector.direct.TelemetryCallbackBatch
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.service.TelegramTelemetryHealth
import com.bydcollector.collector.service.TelegramEventEngine
import com.bydcollector.collector.service.TelegramEventConfig
import com.bydcollector.collector.telegram.TelegramEventType
import com.bydcollector.collector.telegram.TelegramCoordinator
import com.bydcollector.collector.telegram.TelegramCommand
import com.bydcollector.collector.telegram.TelegramCommandReports
import com.bydcollector.collector.telegram.TelegramCommands
import com.bydcollector.collector.telegram.TelegramTemplateLanguage
import com.bydcollector.collector.data.direct.DirectFidRegistry
import com.bydcollector.collector.data.input.BusinessInputProjection
import com.bydcollector.collector.data.input.BusinessPage
import com.bydcollector.collector.data.input.BusinessPageEntry
import com.bydcollector.collector.data.input.BusinessInputReducer
import com.bydcollector.collector.data.normalized.NormalizedSourceInput
import com.bydcollector.collector.data.input.BusinessInputContinuity
import com.bydcollector.collector.data.trips.TripDatabaseHelper
import com.bydcollector.collector.data.trips.TripStore
import com.bydcollector.collector.service.TripRuntimeCoordinator
import java.util.concurrent.TimeUnit
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class BusinessRuntimeMigrationTest {
    @Test fun durableBusinessCallbacksProduceTripAndTelegramOutboxWithBothCollectionsOff() {
        val context = RuntimeEnvironment.getApplication()
        val names = listOf("business-trip-input.db", "business-trip-trips.db", "business-trip-telegram.db")
        val settings = CollectorSettings(context)
        settings.setAutoStartEnabled(false); settings.setMainManuallyStopped(true)
        settings.setDebugAutoStartEnabled(false); settings.setDebugManuallyStopped(true)
        settings.setTelegramEnabled(true); settings.setTripHistoryEnabled(true)
        settings.setTelegramEventEnabled(TelegramEventType.TRIP_SUMMARY.key, true)
        fun open() = TelemetryStore(context, TelemetryDatabaseHelper(context, names[0]),
            operationalEventJournal = OperationalEventJournal(context), businessSourceStream = 4)
        val power = "bodywork_power_level"
        val gear = "gearbox_1011_555745336_5"
        val speed = "speed_1013_-1807745016_7"
        val odo = "statistic_1014_1246765072_5"
        val soc = "statistic_1014_1145045040_5"
        val telemetry = listOf(power to 0, odo to 100000, soc to 75, gear to 1,
            power to 2, gear to 4, speed to 20f.toRawBits(), odo to 100010,
            speed to 0f.toRawBits(), gear to 1, power to 0)
        val wall = System.currentTimeMillis() - 60_000
        try {
            open().use { store ->
                val events = telemetry.mapIndexed { index, (key, raw) ->
                    val address = DirectFidRegistry.entries.single { it.key == key }
                    TelemetryCallbackBatch.Event(index.toLong(), address.dev, address.fid,
                        if (address.tx == DirectFidRegistry.TX_GET_FLOAT) TelemetryCallbackBatch.TYPE_FLOAT else TelemetryCallbackBatch.TYPE_INT,
                        raw, null, wall + index * 1000, 1000L + index * 1000, null, "callback")
                }
                val raw = TelemetryCallbackBatch("boot", "helper", 4, 1, 1, 1, events, emptyList())
                assertIs<CallbackImportResult.Committed>(store.importCallbackBatch(raw,
                    TelemetryCallbackBatch.digest(raw.encode()), CallbackDelivery.REPLAY))
            }
            open().use { store -> TripStore(TripDatabaseHelper(context, names[1])).use { trips ->
                TelegramStore(context, TelegramDatabaseHelper(context, names[2])).use { telegram ->
                    val runtime = TripRuntimeCoordinator(context, trips, settings::isTripHistoryEnabled, { false }, {},
                        settings::isTelegramEnabled, {}, store::recordEvent, bootIdProvider = { "boot" })
                    // A send observer is never invoked: this checks durable generation, not HTTP delivery.
                    val dispatched = mutableListOf<Any>()
                    val coordinator = TelegramCoordinator(store, telegram, settings, VehicleStateNormalizer(),
                        dispatchSend = { dispatched += it })
                    var inputs = emptyMap<String, NormalizedSourceInput>()
                    var continuity = emptyMap<String, BusinessInputContinuity>()
                    try {
                        val generation = store.businessInputGeneration()
                        for (ref in store.pendingBusinessInputs()) {
                            val delta = store.loadBusinessInputDelta(ref)
                            val merged = BusinessInputReducer.merge(inputs, BusinessInputProjection.incoming(delta), "boot")
                            val mergedContinuity = BusinessInputReducer.mergeContinuity(continuity, delta.continuityUpdates, "boot", merged.inputs)
                            inputs = merged.inputs; continuity = mergedContinuity.continuity
                            val fresh = BusinessInputProjection.freshInputs(inputs, "boot", checkNotNull(ref.acquiredElapsedMs), continuity)
                            val result = runtime.onBusinessInput(generation, ref.id, ref.sourceIdentity,
                                BusinessInputProjection.timestamp(ref), fresh.values.map { it.reading },
                                BusinessInputProjection.observations(VehicleStateNormalizer(), fresh), false,
                                eventSourceStamp = delta.sourceInputs.values.single().stamp).get(2, TimeUnit.SECONDS)
                            coordinator.onSourcePoll(0, BusinessInputProjection.timestamp(ref), BusinessInputProjection.source(ref),
                                delta.readings, PollOrigin.REPLAY, "boot", continuityUpdates = delta.continuityUpdates,
                                requireCommit = true, startedPowerSessionId = result.takeIf { it.confirmedPowerOn }?.powerSessionId)
                            store.completeBusinessPage(generation, listOf(ref), merged.updates, mergedContinuity.updates, emptyList())
                        }
                        val completion = trips.allPendingCompletions().single()
                        assertTrue(assertNotNull(completion.session).movementObserved)
                        assertTrue(checkNotNull(completion.session?.distanceKm) > 0)
                        assertNotNull(coordinator.acceptTripCompletion(completion, null))
                        val queued = telegram.diagnosticSnapshot().outboxTotal
                        assertTrue(queued > 0)
                        assertNull(coordinator.acceptTripCompletion(completion, null))
                        assertEquals(queued, telegram.diagnosticSnapshot().outboxTotal)
                        assertTrue(store.pendingBusinessInputs().isEmpty())
                        assertTrue(dispatched.isEmpty())
                    } finally { runtime.close() }
                }
            } }
            open().use { assertTrue(it.pendingBusinessInputs().isEmpty()) }
            TripStore(TripDatabaseHelper(context, names[1])).use { assertEquals(1, it.allPendingCompletions().size) }
            TelegramStore(context, TelegramDatabaseHelper(context, names[2])).use { assertTrue(it.diagnosticSnapshot().outboxTotal > 0) }
            assertFalse(settings.runtimeDemand().main); assertFalse(settings.runtimeDemand().debug)
        } finally { names.forEach(context::deleteDatabase) }
    }

    @Test fun businessOnlyHealthTracksActualReaderFailureAndDurableRecovery() {
        val context = RuntimeEnvironment.getApplication()
        val name = "business-health.db"
        val settings = CollectorSettings(context)
        settings.setAutoStartEnabled(false); settings.setMainManuallyStopped(true)
        settings.setDebugAutoStartEnabled(false); settings.setDebugManuallyStopped(true)
        settings.setTelegramEnabled(true)
        var now = 1000L
        val health = TelegramTelemetryHealth { now }
        fun open(stream: Int) = TelemetryStore(context, TelemetryDatabaseHelper(context, name),
            operationalEventJournal = OperationalEventJournal(context), businessSourceStream = stream)
        try {
            // Controlled raw input starts below Binder; no OEM/transport result is substituted.
            open(4).use { store ->
                val raw = batch(4, 1, 559)
                assertIs<CallbackImportResult.Committed>(store.importCallbackBatch(raw,
                    TelemetryCallbackBatch.digest(raw.encode()), CallbackDelivery.LIVE))
                health.observe(TelegramTelemetryHealth.Channel.CALLBACK, health.beginObservation(), null, now)
            }
            open(1).use { wrongOwner ->
                // The real reader rejects ownership, rather than an injected exception or failure flag.
                val failure = assertFailsWith<IllegalStateException> {
                    health.processBusinessInput { wrongOwner.loadBusinessInputDelta(wrongOwner.pendingBusinessInputs().single()) }
                }
                assertContains(failure.message.orEmpty(), "callback raw stream mismatch")
                assertContains(health.snapshot().error.orEmpty(), failure.message.orEmpty())
                assertEquals(1, wrongOwner.pendingBusinessInputs().size)
            }
            val demand = settings.runtimeDemand()
            assertFalse(demand.main); assertFalse(demand.debug); assertTrue(demand.business)
            assertFalse(health.snapshot().confirmedHealthy)
            val engine = TelegramEventEngine()
            val config = TelegramEventConfig(setOf(TelegramEventType.TELEMETRY_UNAVAILABLE), 5, 12.0, 1000, 1000)
            now += 1000
            assertEquals(listOf(TelegramEventType.TELEMETRY_UNAVAILABLE),
                engine.onTick(config, demand.business, now, health.snapshot()).events.map { it.type })
            now += 1000
            assertTrue(engine.onTick(config, demand.business, now, health.snapshot()).events.isEmpty())
            open(4).use { store ->
                health.processBusinessInput {
                    val refs = store.pendingBusinessInputs()
                    val delta = store.loadBusinessInputDelta(refs.single())
                    store.completeBusinessPage(store.businessInputGeneration(), refs,
                        com.bydcollector.collector.data.input.BusinessInputProjection.incoming(delta),
                        delta.continuityUpdates, emptyList())
                }
                assertTrue(store.pendingBusinessInputs().isEmpty())
            }
            assertTrue(health.snapshot().confirmedHealthy)
            assertEquals(now, health.snapshot().recoveredAtMs)
            assertNull(health.snapshot().error)
            assertTrue(engine.onTick(config, demand.business, now, health.snapshot()).events.isEmpty())
            assertNull(engine.state.telemetryFailureSinceMs)
        } finally { context.deleteDatabase(name) }
    }

    @Test fun migratedHistoricalTextAndDictionaryDescriptionsBothRemainReadable() {
        val context = RuntimeEnvironment.getApplication()
        val sourceName = "business-text-source.db"
        val targetName = "business-text-target.db"
        val key = "charging_charge_battery_volt"
        fun open(name: String, stream: Int = 1) = TelemetryStore(context,
            TelemetryDatabaseHelper(context, name), operationalEventJournal = OperationalEventJournal(context),
            businessSourceStream = stream)
        try {
            open(sourceName).use { source ->
                source.ensureCatalogImported()
                val poll = source.insertPoll(source.openSession(), PersistedPollInput(
                    timestamp = "2026-12-10T10:00:00Z", ok = true, elapsedMs = 100,
                    requestCount = 1, errors = null, rawResponseBody = null,
                    readings = listOf(PollReading(key, "558", "558")),
                    source = PollSampleSource("historical-get", "boot", 100, "helper", 1),
                    origin = PollOrigin.REPLAY), source.getActiveCatalogParameters())
                val db = source.businessDatabase()
                db.execSQL("ALTER TABLE poll_values ADD COLUMN \"${PollValueColumns.desc(key)}\" TEXT")
                db.execSQL("UPDATE poll_values SET \"${PollValueColumns.desc(key)}\"='558', \"${PollValueColumns.descId(key)}\"=NULL WHERE poll_id=?", arrayOf(poll))
                open(targetName, 4).use { target ->
                    BusinessRuntimeStorage.migrate(target.businessDatabase(), source.databaseFile().absolutePath)
                    target.ensureCatalogImported()
                    val ref = target.pendingBusinessInputs().single()
                    assertEquals("558", target.loadBusinessInputDelta(ref).readings.single { it.rawKey == key }.descValue)
                    val newer = target.insertPoll(target.openSession(), PersistedPollInput(
                        timestamp = "2026-12-10T10:00:01Z", ok = true, elapsedMs = 101,
                        requestCount = 1, errors = null, rawResponseBody = null,
                        readings = listOf(PollReading(key, "559", "559")),
                        source = PollSampleSource("current-get", "boot", 101, "helper", 2),
                        origin = PollOrigin.REPLAY), target.getActiveCatalogParameters())
                    assertEquals("559", target.loadBusinessInputDelta(target.pendingBusinessInputs().single { it.pollId == newer })
                        .readings.single { it.rawKey == key }.descValue)
                }
            }
        } finally { context.deleteDatabase(sourceName); context.deleteDatabase(targetName) }
    }

    @Test fun getSeedInDurableBusinessBatchRetainsItsContinuityProof() {
        val context = RuntimeEnvironment.getApplication()
        val name = "business-get-event.db"
        try {
            TelemetryStore(context, TelemetryDatabaseHelper(context, name),
                operationalEventJournal = OperationalEventJournal(context), businessSourceStream = 4).use { store ->
                val seed = TelemetryCallbackBatch.Event(10, 1009, 1145045000, 1, 558, null,
                    1000, 100, null, "usable")
                val header = TelemetryCallbackBatch("boot", "helper", 4, 1, 1, 2, listOf(seed), emptyList())
                val boundary = TelemetryCallbackBatch.SourceBoundary(11,
                    TelemetryCallbackBatch.SourceBoundary.SCOPE_ADDRESS,
                    TelemetryCallbackBatch.SourceBoundary.STATE_AVAILABLE, 1009, 1145045000, 5,
                    1000, 100, "get_seed", "initial GET", "get_event", header.eventIdentity(seed), 10)
                val batch = TelemetryCallbackBatch("boot", "helper", 4, 1, 1, 2, listOf(seed), listOf(boundary))
                assertIs<CallbackImportResult.Committed>(store.importCallbackBatch(batch,
                    TelemetryCallbackBatch.digest(batch.encode()), CallbackDelivery.LIVE))
                val deltas = store.pendingBusinessInputs().map(store::loadBusinessInputDelta)
                assertEquals(558, deltas.first().callbackEvent?.rawBits)
                assertEquals(4, deltas.first().callbackEvent?.stream)
                val delta = deltas.last()
                val state = delta.continuityUpdates.getValue("charging_charge_battery_volt")
                assertTrue(state.seedValid)
                assertEquals("get_event", state.seedKind)
                assertEquals(header.eventIdentity(seed), state.seedIdentity)
                assertEquals(4, state.stream)
            }
        } finally { context.deleteDatabase(name) }
    }

    private fun ingest(store: TelemetryStore, batch: TelemetryCallbackBatch) {
        assertIs<CallbackImportResult.Committed>(store.importCallbackBatch(batch,
            TelemetryCallbackBatch.digest(batch.encode()), CallbackDelivery.LIVE))
        store.normalizePendingCallbackPage(VehicleStateNormalizer(), 64)
        for (ref in store.pendingBusinessInputs()) {
            val delta = store.loadBusinessInputDelta(ref)
            val merged = BusinessInputReducer.mergeContinuity(store.loadBusinessInputContinuityCheckpoint(),
                delta.continuityUpdates, "boot")
            assertTrue(store.completeBusinessInputs(listOf(ref), emptyMap(), merged.updates))
        }
    }

    @Test fun cellDeltaRequiresBothAsynchronousReadingsFromTheSameBusinessOwner() {
        val context = RuntimeEnvironment.getApplication()
        val name = "cell-pair.db"
        try {
            TelemetryStore(context, TelemetryDatabaseHelper(context, name),
                operationalEventJournal = OperationalEventJournal(context), businessSourceStream = 4).use { store ->
                fun receive(helper: String, sequence: Long, fid: Int, raw: Int, epoch: Long = 1) {
                    val event = TelemetryCallbackBatch.Event(sequence, 1014, fid, TelemetryCallbackBatch.TYPE_INT,
                        raw, null, 1000 + sequence, sequence, null, "callback")
                    ingest(store, TelemetryCallbackBatch("boot", helper, 4, 1, sequence, epoch, listOf(event), emptyList()))
                }
                fun checkPair(volts: String, millivolts: String) {
                    val state = store.batteryCommandState("boot")
                    fun render(command: TelegramCommand, template: String) = TelegramCommandReports.render(
                        command, template, TelegramTemplateLanguage.UK, TelegramCommands.defaults(), state.rows,
                        null, emptyMap(), emptyMap(), null, 0, cellSourcesCompatible = state.cellSourcesCompatible)
                    assertEquals(volts, render(TelegramCommand.BATTERY, "{cell_voltage_delta_v}"))
                    assertEquals(millivolts, render(TelegramCommand.STATUS_DETAILED, "{cell_voltage_delta_mv}"))
                }
                val low = 1147142160
                val high = 1147142192
                receive("first", 1, low, 3418)
                checkPair("n/a", "n/a")
                receive("first", 2, high, 3701)
                checkPair("0.283", "283")
                receive("replacement", 3, high, 3701)
                checkPair("n/a", "n/a")
                receive("replacement", 4, low, 3418)
                checkPair("0.283", "283")
                receive("replacement", 5, high, 3701, 2)
                checkPair("n/a", "n/a")
                receive("replacement", 6, low, 3701, 2)
                checkPair("0", "0")
                receive("replacement", 7, low, 3702, 2)
                checkPair("n/a", "n/a")
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun batteryTemperaturesRequireBusinessEvidenceAfterMainMigration() {
        val context = RuntimeEnvironment.getApplication()
        val mainName = "temperature-source.db"
        val businessName = "temperature-target.db"
        fun open(name: String, stream: Int) = TelemetryStore(context, TelemetryDatabaseHelper(context, name),
            operationalEventJournal = OperationalEventJournal(context), businessSourceStream = stream)
        val minKey = "battery_lowest_temp_raw"
        val maxKey = "battery_highest_temp_raw"
        fun event(sequence: Long, fid: Int, raw: Int, quality: String) = TelemetryCallbackBatch.Event(
            sequence, 1014, fid, TelemetryCallbackBatch.TYPE_INT, raw, null, 1000 + sequence, sequence, null, quality)
        try {
            open(mainName, 1).use { main ->
                main.ensureCatalogImported()
                ingest(main, TelemetryCallbackBatch("boot", "helper", 1, 1, 1,
                    listOf(event(1, 1148190736, 46, "callback"))))
                open(businessName, 4).use { store ->
                    BusinessRuntimeStorage.migrate(store.businessDatabase(), main.databaseFile().absolutePath)
                    assertEquals(6.0, store.normalizedCurrentState().single { it.fieldKey == minKey }.valueNumber)
                    assertFalse(store.batteryCommandState("boot").rows.any { it.fieldKey == minKey })
                    // Reconfirm an unchanged minimum by GET, the maximum by a separate callback.
                    val seed = event(2, 1148190736, 46, "usable")
                    val header = TelemetryCallbackBatch("boot", "helper", 4, 1, 1, listOf(seed))
                    val boundary = TelemetryCallbackBatch.SourceBoundary(3,
                        TelemetryCallbackBatch.SourceBoundary.SCOPE_ADDRESS,
                        TelemetryCallbackBatch.SourceBoundary.STATE_AVAILABLE, 1014, 1148190736, 5,
                        1002, 2, "get_seed", "initial GET", "get_event", header.eventIdentity(seed), 2)
                    ingest(store, TelemetryCallbackBatch("boot", "helper", 4, 1, 1, 1,
                        listOf(seed, event(4, 1148190752, 48, "callback")), listOf(boundary)))
                    val readings = store.batteryCommandState("boot").rows.associateBy { it.fieldKey }
                    assertEquals(6.0, readings.getValue(minKey).valueNumber)
                    assertEquals(8.0, readings.getValue(maxKey).valueNumber)
                    assertFalse(store.batteryCommandState("next-boot").rows.any { it.fieldKey == minKey || it.fieldKey == maxKey })
                }
            }
        } finally {
            context.deleteDatabase(mainName)
            context.deleteDatabase(businessName)
        }
    }

    @Test fun disabledTelegramReplaysOriginalSeedAndPageAfterIndependentRowsExpire() {
        val context = RuntimeEnvironment.getApplication()
        val name = "retention-main.db"
        val journal = OperationalEventJournal(context)
        fun open() = BusinessRuntimeStorage.open(context, journal) {
            BusinessRuntimeStorage.migrate(it, context.getDatabasePath(name).absolutePath)
        }
        fun TelemetryStore.receive(sequence: Long, queue: Boolean = false): Long {
            val batch = batch(4, sequence, 558 + sequence.toInt())
            assertIs<CallbackImportResult.Committed>(importCallbackBatch(batch,
                TelemetryCallbackBatch.digest(batch.encode()), CallbackDelivery.REPLAY))
            normalizePendingCallbackPage(VehicleStateNormalizer(), 64)
            val refs = pendingBusinessInputs()
            val delta = loadBusinessInputDelta(refs.single())
            val page = BusinessPage(businessInputGeneration(), "boot", refs.map {
                BusinessPageEntry(it.id, it.sourceIdentity, null, false, null)
            })
            completeBusinessPage(page.generation, refs, BusinessInputProjection.incoming(delta),
                delta.continuityUpdates, emptyList(), telegramWork = BusinessTelegramQueue.Work(
                    page, emptyList(), if (queue) "enabled-before-stop" else BusinessTelegramQueue.OFF))
            return refs.single().id
        }
        fun expire(store: TelemetryStore, disabled: Boolean) = BusinessRetention.advance(store.businessDatabase(),
            System.currentTimeMillis() + BusinessRetention.TTL + 1, telegramDisabled = disabled)
        try {
            TelemetryDatabaseHelper(context, name).use { it.writableDatabase }
            val original = open().use { store ->
                BusinessRuntimeStorage.completeLegacyReplay(store)
                store.receive(1)
                expire(store, false)
                val prefix = store.receive(2)
                val first = store.receive(3, queue = true)
                store.receive(4)
                assertEquals(first, store.businessTelegram.lastPendingInput())
                val seed = store.telegramReplaySeedBefore(null, first)
                assertTrue(seed.inputs.isNotEmpty())
                expire(store, false)
                assertEquals(3, store.businessInputEventHistory().size)
                expire(store, true)
                assertEquals(listOf(prefix, first), store.businessInputEventHistory().map { it.id })
                seed
            }
            open().use { store ->
                val page = assertNotNull(store.businessTelegram.next()).page
                val first = page.entries.first().inputId
                val seed = store.telegramReplaySeedBefore(null, first)
                assertEquals(original, seed)
                val prefix = store.telegramHistory("boot", 1000, seed.afterId, first - 1)
                assertEquals(560, store.loadBusinessInputDelta(prefix.single()).callbackEvent?.rawBits)
                val refs = store.businessInputEventHistory(first - 1, 1)
                page.requireReferences(refs)
                assertEquals(561, store.loadBusinessInputDelta(refs.single()).callbackEvent?.rawBits)
                store.businessTelegram.acknowledge(page.key)
                assertNull(store.businessTelegram.lastPendingInput())
                expire(store, false)
                assertTrue(store.businessInputEventHistory().isEmpty())
            }
        } finally {
            context.deleteDatabase(name)
            context.deleteDatabase(BusinessRuntimeStorage.DATABASE_NAME)
        }
    }

    @Test fun cutoverPreservesPendingIdentitiesAndNewEventsWithoutRecordingSession() {
        val context = RuntimeEnvironment.getApplication()
        val sourceName = "business-source.db"
        val targetName = "business-target.db"
        fun open(name: String, stream: Int = 1) = TelemetryStore(context,
            TelemetryDatabaseHelper(context, name), operationalEventJournal = OperationalEventJournal(context),
            businessSourceStream = stream)
        try {
            open(sourceName).use { source ->
                source.ensureCatalogImported(); source.ensureNormalizedCatalogImported()
                val batch = batch(1, 0, 558)
                assertIs<CallbackImportResult.Committed>(source.importCallbackBatch(batch,
                    TelemetryCallbackBatch.digest(batch.encode()), CallbackDelivery.LIVE))
                source.enqueueEvaluation(BusinessInputTimerSource("timer", "boot", "app", 0, 1001, 101))
                val refs = source.pendingBusinessInputs()
                source.completeBusinessInput(refs.first(), emptyMap())
                val expected = source.pendingBusinessInputs()
                val generation = source.businessInputGeneration()
                open(targetName, 4).use { target ->
                    BusinessRuntimeStorage.migrate(target.businessDatabase(), source.databaseFile().absolutePath)
                    assertEquals(expected, target.pendingBusinessInputs())
                    assertEquals(generation, target.businessInputGeneration())
                    assertEquals(558, target.loadBusinessInputDelta(refs.first()).callbackEvent?.rawBits)
                    val live = batch(4, 1, 559)
                    val digest = TelemetryCallbackBatch.digest(live.encode())
                    assertFalse(assertIs<CallbackImportResult.Committed>(target.importCallbackBatch(live, digest, CallbackDelivery.LIVE)).duplicate)
                    assertTrue(assertIs<CallbackImportResult.Committed>(target.importCallbackBatch(live, digest, CallbackDelivery.REPLAY)).duplicate)
                    target.normalizePendingCallbackPage(VehicleStateNormalizer(), 64)
                    val voltage = target.normalizedCurrentState().single { it.fieldKey == "hv_battery_voltage_v" }
                    assertEquals(559.0, voltage.valueNumber)
                    assertEquals(0L, target.businessDatabase().rawQuery("SELECT COUNT(*) FROM collection_sessions", null).use { it.moveToFirst(); it.getLong(0) })
                    assertEquals(expected, source.pendingBusinessInputs())
                }
                open(targetName, 4).use { reopened ->
                    BusinessRuntimeStorage.migrate(reopened.businessDatabase(), source.databaseFile().absolutePath)
                    assertEquals(generation, reopened.businessInputGeneration())
                    val pending = reopened.pendingBusinessInputs()
                    assertEquals(expected.size + 1, pending.size)
                    val deltas = pending.map(reopened::loadBusinessInputDelta)
                    val callback = assertNotNull(deltas.last().callbackEvent)
                    assertEquals(4, callback.stream)
                    assertEquals(559, callback.rawBits)
                    assertEquals(pending.last().sourceIdentity, liveIdentity(callback))
                    reopened.completeBusinessPage(generation, pending,
                        com.bydcollector.collector.data.input.BusinessInputProjection.incoming(deltas.last()),
                        deltas.last().continuityUpdates, emptyList())
                    assertTrue(reopened.pendingBusinessInputs().isEmpty())
                    assertEquals(pending.last().id, reopened.completedBusinessInputId())
                    assertEquals(2L, reopened.businessDatabase().rawQuery("SELECT COUNT(*) FROM raw_callback_events", null)
                        .use { it.moveToFirst(); it.getLong(0) })
                    val db = reopened.businessDatabase()
                    BusinessRetention.prepare(db)
                    reopened.businessTelegram.prepare()
                    reopened.mainBusinessProjections.prepare()
                    assertFalse(BusinessRuntimeStorage.confirmMainHandoff(source, reopened))
                    assertFalse(BusinessRuntimeStorage.confirmMainHandoff(source, null))
                    BusinessRuntimeStorage.completeLegacyReplay(reopened)
                    assertTrue(BusinessRuntimeStorage.confirmMainHandoff(source, reopened))
                    val expiry = db.rawQuery("SELECT MAX(completed_at_ms) FROM business_input_receipts", null)
                        .use { it.moveToFirst(); it.getLong(0) } + BusinessRetention.TTL
                    BusinessRetention.advance(db, expiry - 1)
                    assertEquals(callback, reopened.loadBusinessInputDelta(pending.last()).callbackEvent)
                    // Roll back the actual SQLite transaction and reopen before committing the same cut.
                    db.beginTransaction()
                    try { BusinessRetention.advance(db, expiry) } finally { db.endTransaction() }
                    assertEquals(callback, reopened.loadBusinessInputDelta(pending.last()).callbackEvent)
                }
                open(targetName, 4).use { reopened ->
                    open(sourceName).use { main ->
                        assertTrue(BusinessRuntimeStorage.confirmMainHandoff(main, null))
                        BusinessRuntimeStorage.invalidateMainHandoff(main)
                        assertFalse(BusinessRuntimeStorage.confirmMainHandoff(main, null))
                    }
                    val db = reopened.businessDatabase()
                    BusinessRetention.advance(db, System.currentTimeMillis() + BusinessRetention.TTL)
                    assertTrue(reopened.businessInputEventHistory().isEmpty())
                    assertEquals(reopened.loadBusinessInputCheckpoint(), reopened.loadBusinessInputInitialCheckpoint())
                    assertEquals(reopened.loadBusinessInputContinuityCheckpoint(), reopened.initialBusinessContinuity())
                }
                open(targetName, 4).use { reopened ->
                    val live = batch(4, 1, 559)
                    assertTrue(assertIs<CallbackImportResult.Committed>(reopened.importCallbackBatch(live,
                        TelemetryCallbackBatch.digest(live.encode()), CallbackDelivery.REPLAY)).duplicate)
                    assertTrue(reopened.pendingBusinessInputs().isEmpty())
                    assertEquals(558, source.loadBusinessInputDelta(refs.first()).callbackEvent?.rawBits)
                }
            }
        } finally { context.deleteDatabase(sourceName); context.deleteDatabase(targetName) }
    }

    private fun batch(stream: Int, sequence: Long, raw: Int) = TelemetryCallbackBatch("boot", "helper", stream,
        1, sequence, 1, listOf(TelemetryCallbackBatch.Event(sequence, 1009, 1145045000, 1,
            raw, null, 1000 + sequence, 100 + sequence, null, "callback")), emptyList())

    private fun liveIdentity(event: com.bydcollector.collector.data.callback.StoredCallbackEvent) =
        TelemetryCallbackBatch.eventIdentity(event.bootId, event.helperGeneration, event.stream,
            checkNotNull(event.sourceEpoch), event.eventSequence)
}
