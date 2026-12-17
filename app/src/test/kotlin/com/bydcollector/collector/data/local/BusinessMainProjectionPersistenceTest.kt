package com.bydcollector.collector.data.local

import android.app.Application
import com.bydcollector.collector.data.normalized.*
import com.bydcollector.collector.diagnostics.OperationalEventJournal
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class BusinessMainProjectionPersistenceTest {
    @Test fun mainCommitWithoutAcknowledgementReopensWithoutDuplicatingHistory() {
        val context = RuntimeEnvironment.getApplication()
        val names = listOf("projection-business.db", "projection-main.db", "projection-other-main.db")
        fun open(name: String, stream: Int = 1) = TelemetryStore(context, TelemetryDatabaseHelper(context, name),
            operationalEventJournal = OperationalEventJournal(context), businessSourceStream = stream)
        fun history(store: TelemetryStore) = store.businessDatabase().rawQuery(
            "SELECT COUNT(*) FROM vehicle_state_history", null).use { it.moveToFirst(); it.getLong(0) }
        try {
            var business = open(names[0], 4)
            var main = open(names[1])
            val destination = main.businessInputGeneration()
            val observations = listOf(
                NormalizedObservation(NormalizedFieldCatalog.locationLatitude, NormalizedValue(NormalizedValueType.NUMBER, number = 50.45),
                    NormalizedQuality.OK, null, "android_gps", "2026-12-10T12:00:00Z"),
                NormalizedObservation(NormalizedFieldCatalog.locationLongitude, NormalizedValue(NormalizedValueType.NUMBER, number = 30.4),
                    NormalizedQuality.OK, null, "android_gps", "2026-12-10T12:00:00Z")
            )
            business.close()
            val waiting = DeferredMainWindows()
            waiting.begin("boot", 100L, destination, 1L)
            waiting.end(200L)
            waiting.begin("boot", 300L, destination, 2L)
            business = open(names[0], 4)
            waiting.attach(business.mainBusinessProjections)
            // A delayed mixed page. Only the first pair belongs to a running session.
            business.applyBusinessObservations(listOf(100L, 200L, 299L).flatMap { time ->
                observations.map { it.copy(acquisitionBoot = "boot", acquisitionElapsedMs = time) }
            }, null)
            assertEquals(0L, history(main))
            business.close()
            business = open(names[0], 4)
            val retained = assertNotNull(business.mainBusinessProjections.next(destination))
            assertEquals(observations, retained.observations())
            open(names[2]).use { other ->
                val db = business.businessDatabase()
                assertTrue(BusinessRetention.hasBlockingProjection(db, setOf(other.businessInputGeneration())))
                assertFalse(BusinessRetention.hasBlockingProjection(db, setOf(destination)))
                assertEquals(retained, business.mainBusinessProjections.next(destination))
                assertNull(business.mainBusinessProjections.next(other.businessInputGeneration()))
                assertFailsWith<IllegalStateException> { other.applyMainBusinessProjection(retained) }
                assertEquals(0L, history(other))
            }
            assertNotNull(main.applyMainBusinessProjection(retained))
            val committedRows = history(main)
            assertEquals(2L, committedRows)
            // Actual Main commit followed by both databases closing, before the business ACK.
            main.close(); business.close()
            main = open(names[1]); business = open(names[0], 4)
            val replay = assertNotNull(business.mainBusinessProjections.next(destination))
            assertNull(main.applyMainBusinessProjection(replay))
            assertEquals(committedRows, history(main))
            assertEquals(50.45, main.normalizedCurrentState().single { it.fieldKey == "location_latitude" }.valueNumber)
            business.mainBusinessProjections.acknowledge(replay)
            assertNull(business.mainBusinessProjections.next(destination))
            main.close(); business.close()
        } finally { names.forEach(context::deleteDatabase) }
    }
}
