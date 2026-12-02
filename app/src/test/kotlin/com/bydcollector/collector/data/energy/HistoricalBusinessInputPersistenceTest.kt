package com.bydcollector.collector.data.energy

import android.app.Application
import com.bydcollector.collector.data.input.BusinessInputKind
import com.bydcollector.collector.data.input.BusinessInputStore
import com.bydcollector.collector.data.input.BusinessInputTimerSource
import com.bydcollector.collector.data.input.BusinessInputProjection
import com.bydcollector.collector.data.input.BusinessInputReducer
import com.bydcollector.collector.data.input.BusinessInputContinuity
import com.bydcollector.collector.data.local.PersistedPollInput
import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.local.TelemetryDatabaseHelper
import com.bydcollector.collector.data.local.TelemetryStore
import com.bydcollector.collector.data.normalized.NormalizedSourceInput
import com.bydcollector.collector.data.polling.PollOrigin
import com.bydcollector.collector.data.polling.PollSampleSource
import com.bydcollector.collector.data.trips.HistoricalEnergyBackfillRecord
import com.bydcollector.collector.data.trips.TripDatabaseHelper
import com.bydcollector.collector.data.trips.TripSession
import com.bydcollector.collector.data.trips.TripStore
import com.bydcollector.collector.data.trips.withEnergySnapshot
import com.bydcollector.collector.diagnostics.OperationalEventJournal
import com.bydcollector.collector.data.callback.CallbackDelivery
import com.bydcollector.collector.data.callback.CallbackImportResult
import com.bydcollector.collector.data.direct.DirectFidRegistry
import com.bydcollector.collector.direct.TelemetryCallbackBatch
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class HistoricalBusinessInputPersistenceTest {
    @Test fun currentSessionsSkipLegacyAuditAndRevisionSurvivesCopyAndQueuedCompletion() {
        val context = RuntimeEnvironment.getApplication()
        val names = listOf("revision-current.db", "revision-copy.db")
        try {
            TripStore(TripDatabaseHelper(context, names[0])).use { trips ->
                val engine = EnergySessionCoordinator(trips)
                fun feed(ms: Long, on: Boolean): EnergySnapshot {
                    val result = engine.process(EnergyReceipt("revision:$ms", atElapsed(ms),
                        EnergyInput("revision-boot", ms, 400.0, 50.0, on, true, false, EnergyIntervalContinuity(0))))
                    result.pendingProjection?.let { assertTrue(engine.confirmProjected(it.snapshot.snapshotId)) }
                    return requireNotNull(result.snapshot)
                }
                feed(0, false)
                val completed = (0..2).map { i ->
                    val start = 1000L + i * 10000L
                    feed(start, true)
                    feed(start + 1000, true)
                    val final = feed(start + 2000, false)
                    assertEquals(1, final.calculationRevision)
                    closedTrip(requireNotNull(final.powerSessionId), "revision-boot", start, start + 2000)
                        .withEnergySnapshot(final)
                }
                completed.forEach(trips::upsertSession)
                assertTrue(trips.historicalBusinessEnergyCandidatePage(null, 100, "generation").isEmpty())
                val legacy = completed.first().copy(tripId = "legacy", energyCalculationRevision = 0)
                val missing = closedTrip("missing", "revision-boot", 100000, 101000)
                trips.upsertSession(legacy); trips.upsertSession(missing)
                assertEquals(setOf("legacy", "missing"), trips.historicalBusinessEnergyCandidatePage(null, 100,
                    "generation").map { it.tripId }.toSet())
                val first = completed.first()
                assertEquals(1, trips.energyAtBoundary(first.tripId, "revision-boot", 2000, 3000)?.calculationRevision)
                // A trip-only update from a cached model cannot erase unchanged energy provenance.
                trips.upsertSession(first.copy(quality = "updated", energyCalculationRevision = 0))
                assertEquals(1, trips.session(first.tripId)?.energyCalculationRevision)
                val intent = com.bydcollector.collector.data.trips.TripCompletionIntent(1, "revision-completion",
                    first.endedAt!!, first)
                trips.replaceCompletionState(1, listOf(intent))
                TripStore(TripDatabaseHelper(context, names[1])).use { copy ->
                    copy.copySessionFrom(trips, first.tripId)
                    assertEquals(1, copy.session(first.tripId)?.energyCalculationRevision)
                }
            }
            TripStore(TripDatabaseHelper(context, names[0])).use { trips ->
                assertEquals(1, trips.allPendingCompletions().single().session?.energyCalculationRevision)
                assertEquals(setOf("legacy", "missing"), trips.historicalBusinessEnergyCandidatePage(null, 100,
                    "generation").map { it.tripId }.toSet())
            }
        } finally { names.forEach(context::deleteDatabase) }
    }

    @Test fun v11MigrationAndOldActiveCheckpointKeepLegacyRevisionUntilNextSession() {
        val context = RuntimeEnvironment.getApplication()
        val name = "revision-v11.db"
        try {
            // An actual older SQLite input, including a session and its existing values.
            context.openOrCreateDatabase(name, 0, null).use { db ->
                db.execSQL("CREATE TABLE trip_sessions (trip_id TEXT PRIMARY KEY NOT NULL, state TEXT NOT NULL, " +
                    "started_at TEXT NOT NULL, ended_at TEXT, start_elapsed_ms INTEGER, end_elapsed_ms INTEGER, " +
                    "start_boot_id TEXT, end_boot_id TEXT, start_segment_id TEXT, end_segment_id TEXT, " +
                    "movement_observed INTEGER NOT NULL DEFAULT 0, start_soc REAL, end_soc REAL, " +
                    "start_odometer_km REAL, last_odometer_km REAL, start_trip_energy_kwh REAL, last_trip_energy_kwh REAL, " +
                    "duration_ms INTEGER, distance_km REAL, energy_kwh REAL, average_consumption_kwh_per_100km REAL, " +
                    "discharged_kwh REAL, regenerated_kwh REAL, net_kwh REAL, energy_covered_ms INTEGER, " +
                    "energy_uncovered_ms INTEGER, energy_partial INTEGER, energy_observed_at TEXT, termination TEXT, " +
                    "quality TEXT NOT NULL DEFAULT 'ok', telegram_eligible INTEGER NOT NULL DEFAULT 0, " +
                    "telegram_enqueued INTEGER NOT NULL DEFAULT 0, counter_coverage TEXT)")
                db.execSQL("INSERT INTO trip_sessions(trip_id,state,started_at,start_soc) VALUES('old','open',?,75)",
                    arrayOf(atElapsed(1000)))
                db.version = 11
            }
            TripStore(TripDatabaseHelper(context, name)).use { trips ->
                assertEquals(75.0, trips.session("old")?.startSoc)
                assertEquals(0, trips.session("old")?.energyCalculationRevision)
                val engine = EnergySessionCoordinator(trips)
                fun feed(target: EnergySessionCoordinator, ms: Long, on: Boolean): EnergySnapshot {
                    val result = target.process(EnergyReceipt("old-active:$ms", atElapsed(ms),
                        EnergyInput("legacy-boot", ms, 400.0, 50.0, on, true, false)))
                    result.pendingProjection?.let { assertTrue(target.confirmProjected(it.snapshot.snapshotId)) }
                    return requireNotNull(result.snapshot)
                }
                feed(engine, 0, false); feed(engine, 1000, true)
                val before = feed(engine, 2000, true)
                val row = requireNotNull(trips.readEnergyRuntimeRow())
                val old = org.json.JSONObject(row.stateJson).apply {
                    remove("calculation_revision")
                    getJSONObject("current_snapshot").remove("calculation_revision")
                }
                trips.commitEnergyRuntimeRow(old.toString(), null, row.updatedAt)
                val restored = EnergySessionCoordinator(trips)
                assertEquals(before.dischargedKwh, restored.currentSnapshot()?.dischargedKwh)
                assertEquals(0, restored.currentSnapshot()?.calculationRevision)
                assertEquals(0, feed(restored, 3000, false).calculationRevision)
                assertEquals(1, feed(restored, 4000, true).calculationRevision)
                assertEquals(1, feed(restored, 5000, false).calculationRevision)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun reviewRepairsObservedHelperBreakButPreservesUnprovableLegacyEnergy() {
        val context = RuntimeEnvironment.getApplication()
        for (scenario in listOf("unproven", "same", "replacement", "epoch")) {
            val mainName = "review-main-$scenario.db"
            val tripName = "review-trips-$scenario.db"
            val copyName = "review-copy-$scenario.db"
            val helper = TelemetryDatabaseHelper(context, mainName)
            val main = newTelemetryStore(context, helper)
            var helperGeneration = "original"
            var sourceEpoch = 1L
            var sequence = 0L
            fun value(key: String, raw: Int, ms: Long) {
                val entry = DirectFidRegistry.entries.single { it.key == key }
                val batch = TelemetryCallbackBatch("review-boot", helperGeneration, 1, 1, ++sequence, sourceEpoch,
                    listOf(TelemetryCallbackBatch.Event(sequence, entry.dev, entry.fid,
                        if (entry.tx == DirectFidRegistry.TX_GET_FLOAT) TelemetryCallbackBatch.TYPE_FLOAT else TelemetryCallbackBatch.TYPE_INT,
                        raw, null, wallAtElapsed(ms), ms, null, "callback")), emptyList())
                assertIs<CallbackImportResult.Committed>(main.importCallbackBatch(batch,
                    TelemetryCallbackBatch.digest(batch.encode()), CallbackDelivery.REPLAY))
            }
            try {
                main.openSession()
                value(GUN_KEY, 1, 0); value(VOLTAGE_KEY, 400, 0)
                value(CURRENT_KEY, 50f.toRawBits(), 0); value(POWER_KEY, 0, 0)
                value(POWER_KEY, 1, 1000)
                // Callback import/replay produces the availability state. Only acquisition metadata
                // is controlled here; no helper response or internal AVAILABLE flag is substituted.
                val proof = if (scenario == "unproven") null else
                    com.bydcollector.collector.data.input.BusinessInputSourceProof("review-boot",
                        if (scenario == "replacement") "replacement" else "original", 1,
                        if (scenario == "epoch") 2 else 1, 61000)
                main.enqueueEvaluation(BusinessInputTimerSource("legacy-timer", "review-boot", "app", 1,
                    wallAtElapsed(61000), 61000, proof))
                if (scenario == "replacement") helperGeneration = "replacement"
                if (scenario == "epoch") sourceEpoch = 2
                value(GUN_KEY, 1, 121000); value(VOLTAGE_KEY, 400, 121000)
                value(CURRENT_KEY, 50f.toRawBits(), 121000); value(POWER_KEY, 1, 121000)
                value(POWER_KEY, 0, 181000)
                val history = BusinessInputStore({ helper.writableDatabase })
                val old = closedTrip("private-review-trip", "review-boot", 1000, 181000).copy(
                    dischargedKwh = 3.0, regeneratedKwh = 0.0, netKwh = 3.0,
                    energyCoveredMs = 180000, energyUncoveredMs = 0, energyPartial = false, energyObservedAt = atElapsed(181000))
                val accumulator = HistoricalBusinessEnergyAccumulator(old, main.businessInputGeneration(), emptyMap())
                historyPages(history, "review-boot", 0, 181000, 7).forEach {
                    accumulator.accept(it, history.loadBusinessInputDelta(it))
                }
                val result = accumulator.finish()
                val repair = (result as? HistoricalEnergyResult.Complete)?.snapshot ?: accumulator.evidencedPartialRepair()
                if (scenario in setOf("replacement", "epoch")) {
                    assertIs<HistoricalEnergyResult.Rejected>(result)
                    requireNotNull(repair)
                    assertEquals(60000L, repair.energyCoveredMs)
                    assertEquals(120000L, repair.energyUncoveredMs)
                    assertEquals(1.0 / 3, requireNotNull(repair.dischargedKwh), 1e-10)
                    assertTrue(repair.energyPartial)
                } else if (scenario == "same") {
                    assertIs<HistoricalEnergyResult.Complete>(result)
                    assertEquals(180000L, result.snapshot.energyCoveredMs)
                    assertEquals(0L, result.snapshot.energyUncoveredMs)
                    assertEquals(1.0, requireNotNull(result.snapshot.dischargedKwh), 1e-10)
                } else {
                    assertIs<HistoricalEnergyResult.Rejected>(result)
                    assertEquals(null, repair)
                }
                TripStore(TripDatabaseHelper(context, tripName)).use { trips ->
                    trips.upsertSession(old)
                }
                context.openOrCreateDatabase(tripName, 0, null).use { db ->
                    // Real v10 layout: the v11 migration must add review columns without losing its old record.
                    db.execSQL("DROP TABLE historical_energy_backfill")
                    db.execSQL("CREATE TABLE historical_energy_backfill (trip_id TEXT PRIMARY KEY NOT NULL, " +
                        "started_at TEXT NOT NULL, ended_at TEXT NOT NULL, source_identity TEXT NOT NULL, " +
                        "outcome TEXT NOT NULL CHECK(outcome IN ('complete','rejected')), reason TEXT NOT NULL, " +
                        "updated_at TEXT NOT NULL, algorithm_version INTEGER NOT NULL DEFAULT 2, " +
                        "FOREIGN KEY(trip_id) REFERENCES trip_sessions(trip_id) ON DELETE CASCADE)")
                    db.execSQL("INSERT INTO historical_energy_backfill VALUES(?,?,?,?,?,?,?,4)",
                        arrayOf(old.tripId, old.startedAt, old.endedAt, main.businessInputGeneration(), "complete", "complete", old.endedAt))
                    db.version = 10
                }
                TripStore(TripDatabaseHelper(context, tripName)).use { trips ->
                    assertEquals(old.tripId, trips.historicalEnergyBackfillRecords().single().tripId)
                    assertEquals(listOf(old.tripId), trips.historicalBusinessEnergyCandidatePage(null, 10,
                        main.businessInputGeneration()).map { it.tripId })
                    val record = HistoricalEnergyBackfillRecord(old.tripId, old.startedAt, old.endedAt!!,
                        main.businessInputGeneration(), if (result is HistoricalEnergyResult.Complete) "complete" else "rejected",
                        repair?.reason ?: "unproven_legacy_timer", atElapsed(181000),
                        HistoricalEnergyBackfillRecord.EVENT_ALGORITHM_VERSION, if (repair != null) "repaired" else "unverified")
                    assertTrue(trips.commitHistoricalEnergyReview(record, old, repair))
                    assertFalse(trips.commitHistoricalEnergyReview(record, old, repair))
                }
                TripStore(TripDatabaseHelper(context, tripName)).use { trips ->
                    val saved = requireNotNull(trips.session(old.tripId))
                    assertEquals(repair?.energyPartial ?: false, saved.energyPartial)
                    assertEquals(repair?.dischargedKwh ?: 3.0, saved.dischargedKwh)
                    val record = trips.historicalEnergyBackfillRecords().single()
                    assertEquals(3.0, org.json.JSONObject(record.previousEnergyJson!!).getDouble("discharged_kwh"))
                    assertFalse(trips.durabilityDiagnosticLines().joinToString().contains(old.tripId))
                    TripStore(TripDatabaseHelper(context, copyName)).use { copy ->
                        copy.upsertSession(saved)
                        copy.replaceHistoricalEnergyBackfillRecords(trips.historicalEnergyBackfillRecords())
                        assertEquals(trips.historicalEnergyBackfillRecords(), copy.historicalEnergyBackfillRecords())
                    }
                }
            } finally { main.close(); listOf(mainName, tripName, copyName).forEach(context::deleteDatabase) }
        }
    }

    @Test fun historicalReviewDefersCurrentEnergyOwnerUntilNextSession() {
        val context = RuntimeEnvironment.getApplication()
        val name = "review-owner.db"
        try {
            TripStore(TripDatabaseHelper(context, name)).use { trips ->
                val engine = EnergySessionCoordinator(trips)
                fun feed(id: String, ms: Long, on: Boolean): EnergySnapshot {
                    val result = engine.process(EnergyReceipt(id, atElapsed(ms),
                        EnergyInput("owner-boot", ms, 400.0, 50.0, on, true, false, EnergyIntervalContinuity(1000))))
                    result.pendingProjection?.let { assertTrue(engine.confirmProjected(it.snapshot.snapshotId)) }
                    return requireNotNull(result.snapshot)
                }
                feed("on", 1000, true)
                val actual = feed("off", 61000, false)
                val old = closedTrip(actual.powerSessionId!!, "owner-boot", 1000, 61000).copy(
                    dischargedKwh = 3.0, regeneratedKwh = 0.0, netKwh = 3.0,
                    energyCoveredMs = 60000, energyUncoveredMs = 0, energyPartial = false)
                // The existing authoritative archive-copy path preserves its input row instead
                // of overlaying the destination's checkpoint. The owner itself is a real coordinator.
                val sourceName = "review-owner-source.db"
                try {
                    TripStore(TripDatabaseHelper(context, sourceName)).use { source ->
                        source.upsertSession(old)
                        trips.copySessionFrom(source, old.tripId)
                    }
                } finally { context.deleteDatabase(sourceName) }
                val record = HistoricalEnergyBackfillRecord(old.tripId, old.startedAt, old.endedAt!!,
                    "generation", "complete", "complete", atElapsed(61000),
                    HistoricalEnergyBackfillRecord.EVENT_ALGORITHM_VERSION, "verified")
                assertTrue(trips.commitHistoricalEnergyReview(record, old, actual))
                assertEquals("deferred_live_owner", trips.historicalEnergyBackfillRecords().single().reviewStatus)
                assertEquals(3.0, trips.session(old.tripId)?.dischargedKwh)
                feed("next-on", 121000, true)
                assertTrue(trips.commitHistoricalEnergyReview(record, old, actual))
                assertEquals("repaired", trips.historicalEnergyBackfillRecords().single().reviewStatus)
                assertEquals(actual.dischargedKwh, trips.session(old.tripId)?.dischargedKwh)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun retainedCallbackPrefixSurvivesReopenButLossMustRecoverBeforeTrip() {
        val context = RuntimeEnvironment.getApplication()
        for (scenario in listOf("steady", "lost", "recovered", "charging", "gun", "invalid_current")) {
            val name = "historical_prefix_$scenario.db"
            var helper = TelemetryDatabaseHelper(context, name)
            var store = newTelemetryStore(context, helper)
            var sequence = 0L
            fun imported(batch: TelemetryCallbackBatch) {
                assertIs<CallbackImportResult.Committed>(store.importCallbackBatch(
                    batch, TelemetryCallbackBatch.digest(batch.encode()), CallbackDelivery.REPLAY))
            }
            fun value(key: String, raw: Int, ms: Long) {
                val entry = DirectFidRegistry.entries.single { it.key == key }
                sequence++
                imported(TelemetryCallbackBatch("prefix-boot", "helper", 1, 1, sequence, 1,
                    listOf(TelemetryCallbackBatch.Event(sequence, entry.dev, entry.fid,
                        if (entry.tx == DirectFidRegistry.TX_GET_FLOAT) TelemetryCallbackBatch.TYPE_FLOAT else TelemetryCallbackBatch.TYPE_INT,
                        raw, null, wallAtElapsed(ms), ms, null, "callback")), emptyList()))
            }
            try {
                store.openSession()
                value(POWER_KEY, 0, 1_000)
                value(GUN_KEY, 1, 1_000)
                value(VOLTAGE_KEY, 400, 1_000)
                value(CURRENT_KEY, 50f.toRawBits(), 1_000)
                // These optional OEM sources have no usable value; they must not erase valid battery measurements.
                value("charging_1009_89128973_5", 65535, 1_000)
                value("charging_charging_vtov_discharge_status", 65535, 1_000)
                value("charging_1009_876609560_5", 65535, 1_000)
                if (scenario in setOf("lost", "recovered")) {
                    val entry = DirectFidRegistry.entries.single { it.key == VOLTAGE_KEY }
                    sequence++
                    imported(TelemetryCallbackBatch("prefix-boot", "helper", 1, 1, sequence, 1,
                        emptyList(), listOf(TelemetryCallbackBatch.SourceBoundary(sequence,
                            TelemetryCallbackBatch.SourceBoundary.SCOPE_ADDRESS, TelemetryCallbackBatch.SourceBoundary.STATE_LOST,
                            entry.dev, entry.fid, entry.tx, wallAtElapsed(541_000), 541_000,
                            "source_disconnected", "controlled source boundary", null, null, null))))
                }
                if (scenario == "recovered") value(VOLTAGE_KEY, 400, 550_000)
                if (scenario == "charging") value("charging_1009_89128973_5", 1, 550_000)
                if (scenario == "gun") value(GUN_KEY, 2, 550_000)
                if (scenario == "invalid_current") value(CURRENT_KEY, 65535f.toRawBits(), 550_000)
                value(POWER_KEY, 1, 601_000)
                value(POWER_KEY, 0, 661_000)
                value(VOLTAGE_KEY, 999, 662_000)
                store.close()
                helper = TelemetryDatabaseHelper(context, name)
                store = newTelemetryStore(context, helper)
                val history = BusinessInputStore(database = { helper.writableDatabase })
                val trip = closedTrip("prefix-$scenario", "prefix-boot", 601_000, 661_000)
                val result = reconstruct(history, trip, store.businessInputGeneration(), store.loadBusinessInputInitialCheckpoint())
                val live = replayLiveEnergy(history, "prefix-boot", 661_000)
                if (scenario !in setOf("steady", "recovered")) {
                    assertIs<HistoricalEnergyResult.Rejected>(result)
                    assertEquals(null, live.dischargedKwh, scenario)
                } else {
                    val snapshot = assertIs<HistoricalEnergyResult.Complete>(result).snapshot
                    assertEquals(1.0 / 3.0, snapshot.dischargedKwh!!, 1e-10)
                    assertEquals(60_000L, snapshot.energyCoveredMs)
                    assertEquals(0L, snapshot.energyUncoveredMs)
                    assertFalse(snapshot.energyPartial)
                    assertEquals(snapshot.dischargedKwh, live.dischargedKwh)
                    assertEquals(snapshot.energyCoveredMs, live.energyCoveredMs)
                }
            } finally { store.close(); context.deleteDatabase(name) }
        }
    }

    private fun replayLiveEnergy(history: BusinessInputStore, bootId: String, endMs: Long): EnergySnapshot {
        val engine = EnergySessionCoordinator(BufferedEnergyStorage(null))
        val normalizer = com.bydcollector.collector.data.normalized.VehicleStateNormalizer()
        var inputs = emptyMap<String, NormalizedSourceInput>()
        var continuity = emptyMap<String, BusinessInputContinuity>()
        historyPages(history, bootId, 0, endMs, 64).forEach { ref ->
            val delta = history.loadBusinessInputDelta(ref)
            val proof = EnergyTelemetryProjection.intervalContinuity(inputs, continuity, delta)
            inputs = BusinessInputReducer.merge(inputs, BusinessInputProjection.incoming(delta, inputs), bootId).inputs
            continuity = BusinessInputReducer.mergeContinuity(continuity, delta.continuityUpdates, bootId, inputs).continuity
            val fresh = BusinessInputProjection.freshInputs(inputs, bootId, requireNotNull(ref.acquiredElapsedMs), continuity)
            val receipt = EnergyTelemetryProjection.receipt(BusinessInputProjection.source(ref),
                BusinessInputProjection.timestamp(ref), fresh.values.map { it.reading },
                BusinessInputProjection.observations(normalizer, fresh), proof)
                .copy(sourceIdentity = EnergyReceipt.businessIdentity("persisted-probe", ref.id),
                    businessGeneration = "persisted-probe", businessInputId = ref.id)
            val result = engine.process(receipt)
            result.pendingProjection?.let { assertTrue(engine.confirmProjected(it.snapshot.snapshotId)) }
        }
        return requireNotNull(engine.currentSnapshot())
    }

    @Test
    fun persistedEventHistory() {
        val context = RuntimeEnvironment.getApplication()
        val mainName = "history.db"
        val tripName = "trips.db"
        var mainHelper = TelemetryDatabaseHelper(context, mainName)
        var mainStore = newTelemetryStore(context, mainHelper)
        var tripStore = TripStore(TripDatabaseHelper(context, tripName))
        try {
            val sessionId = mainStore.openSession()
            val parameters = mainStore.getActiveCatalogParameters()
            val bootId = "history-boot"
            val pollGeneration = "history-poll-generation"
            val inputStore = BusinessInputStore(database = { mainHelper.writableDatabase })
            val businessGeneration = mainStore.businessInputGeneration()
            val initialSeed = mainStore.loadBusinessInputInitialCheckpoint()
            assertTrue(initialSeed.isEmpty())

            persistPoll(
                mainStore, sessionId, parameters, bootId, pollGeneration, sequence = 1L,
                elapsedMs = START_ELAPSED_MS, readings = powerReadings(on = false)
            )
            persistPoll(
                mainStore, sessionId, parameters, bootId, pollGeneration, sequence = 2L,
                elapsedMs = START_ELAPSED_MS, readings = powerOnMeasurements()
            )
            persistTimer(
                mainStore, sessionId, bootId, pollGeneration, sequence = 3L,
                elapsedMs = END_ELAPSED_MS
            )
            persistPoll(
                mainStore, sessionId, parameters, bootId, pollGeneration, sequence = 4L,
                elapsedMs = END_ELAPSED_MS, readings = powerReadings(on = false)
            )

            completePendingInputs(mainStore)
            persistPoll(
                mainStore, sessionId, parameters, bootId, pollGeneration, sequence = 5L,
                elapsedMs = END_ELAPSED_MS + 1_000L,
                readings = listOf(PollReading(VOLTAGE_KEY, "9990", "999.0"))
            )
            completePendingInputs(mainStore)
            assertEquals("9990", mainStore.loadBusinessInputCheckpoint().getValue(VOLTAGE_KEY).reading.rawValue)

            mainStore.close()
            mainHelper = TelemetryDatabaseHelper(context, mainName)
            mainStore = newTelemetryStore(context, mainHelper)
            val reopenedInputs = BusinessInputStore(database = { mainHelper.writableDatabase })
            assertEquals(businessGeneration, mainStore.businessInputGeneration())
            assertEquals(initialSeed, mainStore.loadBusinessInputInitialCheckpoint())

            val refs = historyPages(
                reopenedInputs, bootId, START_ELAPSED_MS, END_ELAPSED_MS, pageSize = 2
            )
            assertEquals(4, refs.size)
            assertEquals(
                listOf(BusinessInputKind.GET, BusinessInputKind.GET, BusinessInputKind.TIMER, BusinessInputKind.GET),
                refs.map { it.kind }
            )
            assertEquals(listOf(1L, 2L, 3L, 4L), refs.mapNotNull { it.sequence })
            assertTrue(reopenedInputs.hasBusinessInputAt(bootId, START_ELAPSED_MS))
            assertTrue(reopenedInputs.hasBusinessInputAt(bootId, END_ELAPSED_MS))
            assertFalse(refs.any { it.acquiredElapsedMs == END_ELAPSED_MS + 1_000L })

            val candidate = closedTrip(
                tripId = "history-trip",
                bootId = bootId,
                startElapsedMs = START_ELAPSED_MS,
                endElapsedMs = END_ELAPSED_MS
            )
            tripStore.upsertSession(candidate)
            assertTrue(
                tripStore.commitHistoricalEnergyBackfill(
                    HistoricalEnergyBackfillRecord(
                        tripId = candidate.tripId,
                        startedAt = candidate.startedAt,
                        endedAt = requireNotNull(candidate.endedAt),
                        sourceIdentity = "legacy-poll-progress",
                        outcome = "rejected",
                        reason = HistoricalEnergyBackfillRecord.RETRY_REASON,
                        updatedAt = nowIso(),
                        algorithmVersion = HistoricalEnergyBackfillRecord.ALGORITHM_VERSION
                    ),
                    snapshot = null
                )
            )
            assertEquals(
                listOf(candidate.tripId),
                tripStore.historicalBusinessEnergyCandidatePage(null, 8, businessGeneration).map { it.tripId }
            )

            val accumulator = HistoricalBusinessEnergyAccumulator(
                trip = candidate,
                businessGeneration = businessGeneration,
                initialSeed = mainStore.loadBusinessInputInitialCheckpoint()
            )
            refs.forEach { ref -> accumulator.accept(ref, reopenedInputs.loadBusinessInputDelta(ref)) }
            val snapshot = assertIs<HistoricalEnergyResult.Complete>(accumulator.finish()).snapshot
            assertEquals(2_000L, snapshot.energyCoveredMs)
            assertEquals(0L, snapshot.energyUncoveredMs)
            assertFalse(snapshot.energyPartial)
            assertEquals(0.022222222222222223, snapshot.dischargedKwh!!, 1e-12)
            assertEquals(END_ELAPSED_MS, snapshot.sourceElapsedMs)

            val eventRecord = HistoricalEnergyBackfillRecord(
                tripId = candidate.tripId,
                startedAt = candidate.startedAt,
                endedAt = requireNotNull(candidate.endedAt),
                sourceIdentity = businessGeneration,
                outcome = "complete",
                reason = "complete",
                updatedAt = nowIso(),
                algorithmVersion = HistoricalEnergyBackfillRecord.EVENT_ALGORITHM_VERSION
            )
            assertTrue(tripStore.commitHistoricalEnergyBackfill(eventRecord, snapshot))
            assertEquals(snapshot.dischargedKwh, tripStore.session(candidate.tripId)?.dischargedKwh)
            assertFalse(tripStore.commitHistoricalEnergyBackfill(eventRecord, snapshot))

            val rejectedTrip = closedTrip(
                tripId = "generation-scoped-rejection",
                bootId = bootId,
                startElapsedMs = END_ELAPSED_MS + 2_000L,
                endElapsedMs = END_ELAPSED_MS + 3_000L
            )
            tripStore.upsertSession(rejectedTrip)
            assertTrue(
                tripStore.commitHistoricalEnergyBackfill(
                    HistoricalEnergyBackfillRecord(
                        tripId = rejectedTrip.tripId,
                        startedAt = rejectedTrip.startedAt,
                        endedAt = requireNotNull(rejectedTrip.endedAt),
                        sourceIdentity = businessGeneration,
                        outcome = "rejected",
                        reason = "missing_start_bookend",
                        updatedAt = nowIso(),
                        algorithmVersion = HistoricalEnergyBackfillRecord.EVENT_ALGORITHM_VERSION
                    ),
                    snapshot = null
                )
            )
            assertFalse(
                tripStore.historicalBusinessEnergyCandidatePage(null, 8, businessGeneration)
                    .any { it.tripId == rejectedTrip.tripId }
            )
            assertTrue(
                tripStore.historicalBusinessEnergyCandidatePage(null, 8, "new-business-generation")
                    .any { it.tripId == rejectedTrip.tripId }
            )

            val liveEnergyTrip = closedTrip(
                tripId = "live-energy-preserved",
                bootId = bootId,
                startElapsedMs = END_ELAPSED_MS + 4_000L,
                endElapsedMs = END_ELAPSED_MS + 5_000L
            ).copy(
                dischargedKwh = 0.5,
                regeneratedKwh = 0.1,
                netKwh = 0.4,
                energyCoveredMs = 1_000L,
                energyUncoveredMs = 0L,
                energyPartial = false,
                energyObservedAt = nowIso()
            )
            tripStore.upsertSession(liveEnergyTrip)
            val liveRecord = eventRecord.copy(
                tripId = liveEnergyTrip.tripId,
                startedAt = liveEnergyTrip.startedAt,
                endedAt = requireNotNull(liveEnergyTrip.endedAt),
                outcome = "rejected",
                reason = "already_has_live_energy"
            )
            assertFalse(tripStore.commitHistoricalEnergyBackfill(liveRecord, snapshot = null))
            assertEquals(0.5, tripStore.session(liveEnergyTrip.tripId)?.dischargedKwh)

            tripStore.close()
            tripStore = TripStore(TripDatabaseHelper(context, tripName))
            assertEquals(0.5, tripStore.session(liveEnergyTrip.tripId)?.dischargedKwh)
            assertEquals(
                HistoricalEnergyBackfillRecord.EVENT_ALGORITHM_VERSION,
                tripStore.historicalEnergyBackfillRecords().single { it.tripId == candidate.tripId }.algorithmVersion
            )
            assertEquals(initialSeed, mainStore.loadBusinessInputInitialCheckpoint())
            assertEquals("9990", mainStore.loadBusinessInputCheckpoint().getValue(VOLTAGE_KEY).reading.rawValue)
        } finally {
            mainStore.close()
            tripStore.close()
            context.deleteDatabase(mainName)
            context.deleteDatabase(tripName)
        }
    }

    @Test
    fun historyGapsAndTtl() {
        val context = RuntimeEnvironment.getApplication()
        val databaseName = "history.db"
        val helper = TelemetryDatabaseHelper(context, databaseName)
        val store = newTelemetryStore(context, helper)
        try {
            val sessionId = store.openSession()
            val parameters = store.getActiveCatalogParameters()
            val history = BusinessInputStore(database = { helper.writableDatabase })
            val businessGeneration = store.businessInputGeneration()
            val seed = store.loadBusinessInputInitialCheckpoint()

            val gapBoot = "history-gap-boot"
            val gapGeneration = "history-gap-poll-generation"
            val gapStart = 1_000L
            val gapEnd = gapStart + 2_001L
            persistPoll(
                store, sessionId, parameters, gapBoot, gapGeneration, sequence = 1L,
                elapsedMs = gapStart, readings = powerOnMeasurements()
            )
            persistTimer(store, sessionId, gapBoot, gapGeneration, sequence = 2L, elapsedMs = gapEnd)
            persistPoll(
                store, sessionId, parameters, gapBoot, gapGeneration, sequence = 3L,
                elapsedMs = gapEnd, readings = powerReadings(on = false)
            )
            val gapTrip = closedTrip("gap-trip", gapBoot, gapStart, gapEnd)
            assertIs<HistoricalEnergyResult.Rejected>(reconstruct(history, gapTrip, businessGeneration, seed))

            val ttlBoot = "history-ttl-boot"
            val ttlGeneration = "history-ttl-poll-generation"
            val ttlStart = 100_000L
            val ttlEnd = ttlStart + 30_001L
            persistPoll(
                store, sessionId, parameters, ttlBoot, ttlGeneration, sequence = 1L,
                elapsedMs = ttlStart, readings = powerOnMeasurements()
            )
            var timerSequence = 2L
            for (elapsedMs in (ttlStart + 2_000L)..(ttlStart + 30_000L) step 2_000L) {
                persistTimer(store, sessionId, ttlBoot, ttlGeneration, timerSequence++, elapsedMs)
            }
            persistTimer(store, sessionId, ttlBoot, ttlGeneration, timerSequence, ttlEnd)
            persistPoll(
                store, sessionId, parameters, ttlBoot, ttlGeneration, sequence = timerSequence + 1L,
                elapsedMs = ttlEnd, readings = powerReadings(on = false)
            )
            val ttlTrip = closedTrip("ttl-trip", ttlBoot, ttlStart, ttlEnd)
            assertIs<HistoricalEnergyResult.Rejected>(reconstruct(history, ttlTrip, businessGeneration, seed))
        } finally {
            store.close()
            context.deleteDatabase(databaseName)
        }
    }

    private fun newTelemetryStore(
        context: android.content.Context,
        helper: TelemetryDatabaseHelper
    ) = TelemetryStore(
        context = context,
        helper = helper,
        operationalEventJournal = OperationalEventJournal(context)
    )

    private fun persistPoll(
        store: TelemetryStore,
        sessionId: Long,
        parameters: List<com.bydcollector.collector.data.local.CatalogParameter>,
        bootId: String,
        generation: String,
        sequence: Long,
        elapsedMs: Long,
        readings: List<PollReading>
    ) {
        val timestamp = atElapsed(elapsedMs)
        store.insertPoll(
            sessionId,
            PersistedPollInput(
                timestamp = timestamp,
                ok = true,
                elapsedMs = 5L,
                requestCount = readings.size,
                errors = null,
                rawResponseBody = null,
                readings = readings,
                source = PollSampleSource(
                    identity = "poll:$bootId:$generation:$sequence",
                    bootId = bootId,
                    capturedElapsedMs = elapsedMs,
                    generatorId = generation,
                    sequence = sequence
                ),
                origin = PollOrigin.LIVE
            ),
            parameters
        )
    }

    private fun persistTimer(
        store: TelemetryStore,
        sessionId: Long,
        bootId: String,
        generation: String,
        sequence: Long,
        elapsedMs: Long
    ) {
        store.enqueueEvaluation(
            BusinessInputTimerSource(
                identity = "timer:$bootId:$generation:$sequence",
                bootId = bootId,
                generation = generation,
                sequence = sequence,
                wallMs = wallAtElapsed(elapsedMs),
                elapsedMs = elapsedMs
            ),
            sessionId
        )
    }

    private fun completePendingInputs(store: TelemetryStore) {
        while (true) {
            val ref = store.nextPendingBusinessInput() ?: return
            val delta = store.loadBusinessInputDelta(ref)
            assertTrue(store.completeBusinessInput(ref, delta.sourceInputs))
        }
    }

    private fun historyPages(
        store: BusinessInputStore,
        bootId: String,
        startElapsedMs: Long,
        endElapsedMs: Long,
        pageSize: Int
    ) = buildList {
        var afterId = 0L
        while (true) {
            val page = store.businessInputEventHistory(
                bootId, startElapsedMs, endElapsedMs, afterId, pageSize
            )
            if (page.isEmpty()) break
            addAll(page)
            afterId = page.last().id
            if (page.size < pageSize) break
        }
    }

    private fun reconstruct(
        store: BusinessInputStore,
        trip: TripSession,
        businessGeneration: String,
        seed: Map<String, NormalizedSourceInput>
    ): HistoricalEnergyResult {
        val accumulator = HistoricalBusinessEnergyAccumulator(trip, businessGeneration, seed)
        val refs = historyPages(
            store,
            requireNotNull(trip.startBootId),
            0L,
            requireNotNull(trip.endElapsedMs),
            pageSize = 64
        )
        refs.forEach { accumulator.accept(it, store.loadBusinessInputDelta(it)) }
        return accumulator.finish()
    }

    private fun powerOnMeasurements() = listOf(
        PollReading(POWER_KEY, "1", "1"),
        PollReading(VOLTAGE_KEY, "4000", "400.0"),
        PollReading(CURRENT_KEY, "1000", "100.0"),
        PollReading(GUN_KEY, "1", null)
    )

    private fun powerReadings(on: Boolean) = listOf(
        PollReading(POWER_KEY, if (on) "1" else "0", if (on) "1" else "0")
    )

    private fun closedTrip(
        tripId: String,
        bootId: String,
        startElapsedMs: Long,
        endElapsedMs: Long
    ) = TripSession(
        tripId = tripId,
        state = TripSession.STATE_CLOSED,
        startedAt = atElapsed(startElapsedMs),
        endedAt = atElapsed(endElapsedMs),
        startElapsedMs = startElapsedMs,
        endElapsedMs = endElapsedMs,
        startBootId = bootId,
        endBootId = bootId,
        startSegmentId = "history-segment",
        endSegmentId = "history-segment",
        movementObserved = true
    )

    private fun atElapsed(elapsedMs: Long): String = Instant.ofEpochMilli(wallAtElapsed(elapsedMs)).toString()

    private fun wallAtElapsed(elapsedMs: Long): Long = BASE_WALL_MS + elapsedMs

    private fun nowIso(): String = Instant.now().toString()

    private companion object {
        const val POWER_KEY = "bodywork_power_level"
        const val VOLTAGE_KEY = "charging_charge_battery_volt"
        const val CURRENT_KEY = "charging_charge_current"
        const val GUN_KEY = "charging_1009_876609586_5"
        const val START_ELAPSED_MS = 1_000L
        const val END_ELAPSED_MS = 3_000L
        val BASE_WALL_MS: Long = Instant.parse("2026-10-26T12:00:00Z").toEpochMilli()
    }
}
