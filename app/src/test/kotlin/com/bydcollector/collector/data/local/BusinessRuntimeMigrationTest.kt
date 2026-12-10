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
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class BusinessRuntimeMigrationTest {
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
                val delta = store.loadBusinessInputDelta(store.pendingBusinessInputs().last())
                val state = delta.continuityUpdates.getValue("charging_charge_battery_volt")
                assertTrue(state.seedValid)
                assertEquals("get_event", state.seedKind)
                assertEquals(header.eventIdentity(seed), state.seedIdentity)
                assertEquals(4, state.stream)
            }
        } finally { context.deleteDatabase(name) }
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
                    assertEquals(expected.size + 1, reopened.pendingBusinessInputs().size)
                }
            }
        } finally { context.deleteDatabase(sourceName); context.deleteDatabase(targetName) }
    }

    private fun batch(stream: Int, sequence: Long, raw: Int) = TelemetryCallbackBatch("boot", "helper", stream,
        1, sequence, 1, listOf(TelemetryCallbackBatch.Event(sequence, 1009, 1145045000, 1,
            raw, null, 1000 + sequence, 100 + sequence, null, "callback")), emptyList())
}
