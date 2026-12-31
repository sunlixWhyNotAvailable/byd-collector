package com.bydcollector.collector.service

import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.direct.DirectFidRegistry
import com.bydcollector.collector.data.energy.CompressorEnergy
import com.bydcollector.collector.data.energy.EnergyIntegrationQuality
import com.bydcollector.collector.data.energy.EnergySnapshot
import com.bydcollector.collector.direct.CallbackValueSource
import com.bydcollector.collector.data.normalized.VehicleStateNormalizer
import com.bydcollector.collector.data.normalized.AuxVoltageSource
import com.bydcollector.collector.data.polling.PollOrigin
import com.bydcollector.collector.data.polling.PollSampleSource
import com.bydcollector.collector.telegram.TelegramEventType
import com.bydcollector.collector.telegram.TelegramTemplateLanguage
import com.bydcollector.collector.telegram.renderTelegramPayload
import java.time.Instant
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TelegramCallbackDeadlineTest {
    @Test fun compressorUsesEachParkBoundaryAndOnlyRejectsBlocksCrossingTheLoss() {
        for (loss in listOf(0L, 1L)) {
            fun point(ms: Long, used: Double, compressor: Double) = EnergySnapshot(
                "s$ms", "sample:$ms", "on:1", Instant.ofEpochMilli(base).toString(),
                Instant.ofEpochMilli(base + ms).toString(), "boot", ms, true, used, 0.0, used, ms, 0, false,
                EnergyIntegrationQuality.COVERED, "integrated", compressor = CompressorEnergy(compressor,
                    if (ms < 61_000) 0 else loss, 0.6))
            var engine = TelegramEventEngine()
            input(engine, 0, GEAR to "1", ODOMETER to "1000", SOC to "75", startedPowerSessionId = "on:1")
            input(engine, 1000, GEAR to "4", energySnapshot = point(1000, 0.0, 0.0))
            input(engine, 61_000, GEAR to "1", ODOMETER to "1010", energySnapshot = point(61_000, 0.3, 0.01))
            val first = tick(engine, 91_000).events.single()
            assertTrue(first.omitCurrent)
            assertEquals(if (loss == 0L) "0.01" else "n/a", first.variables["total_compressor_kwh"])
            input(engine, 121_000, GEAR to "4", energySnapshot = point(121_000, 0.31, 0.02))
            engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
            val end = point(241_000, 0.314, 0.036)
            val active = assertNotNull(engine.commandTripReport(end, TelegramTemplateLanguage.EN))
            assertEquals("-0.01", active.getJSONObject("variables").getString("trip_driving_kwh"))
            input(engine, 241_000, GEAR to "1", ODOMETER to "1020", energySnapshot = end)
            val second = tick(engine, 271_000).events.single()
            assertFalse(second.omitCurrent)
            assertEquals("0.02", second.variables["trip_compressor_kwh"])
            assertEquals("-0.01", second.variables["trip_driving_kwh"])
            assertEquals("0.31", second.variables["total_discharged_kwh"])
            assertEquals(if (loss == 0L) "0.04" else "n/a", second.variables["total_compressor_kwh"])
            val off = point(361_000, 0.4, 0.056).copy(active = false)
            val final = engine.onPowerOffConfirmed(config, TelegramPowerOffSnapshot(102.0, 75.0, energySnapshot = off),
                nowMs = base + 361_000).events.single()
            assertEquals(if (loss == 0L) "0.06" else "n/a", final.variables["total_compressor_kwh"])
            val cached = assertNotNull(engine.commandTripReport(null, TelegramTemplateLanguage.EN))
            assertEquals(second.variables["total_compressor_kwh"], cached.getJSONObject("variables").getString("total_compressor_kwh"))
        }
    }

    @Test fun commandTripProjectionLeavesTheDetectorUntouchedAndRetainsTheLatestCompletedLeg() {
        var engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", ODOMETER to "1000", SOC to "75", startedPowerSessionId = "on:command")
        input(engine, 100, GEAR to "4")
        input(engine, 1000, ODOMETER to "1010", SOC to "74")
        val before = engine.state.toJson()
        val active = assertNotNull(engine.commandTripReport(null, TelegramTemplateLanguage.EN))
        assertFalse(active.getBoolean("completed"))
        assertTrue(active.getBoolean("omit_current"))
        assertEquals("1", active.getJSONObject("variables").getString("trip_distance_km"))
        assertEquals(before, engine.state.toJson())
        input(engine, 2000, GEAR to "1")
        tick(engine, 32_000)
        engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        assertTrue(assertNotNull(engine.commandTripReport(null, TelegramTemplateLanguage.EN)).getBoolean("completed"))
        input(engine, 40_000, GEAR to "4")
        input(engine, 41_000, ODOMETER to "1020", SOC to "73")
        engine.onPowerOffConfirmed(config, TelegramPowerOffSnapshot(odometerKm = 102.0, soc = 73.0), nowMs = base + 42_000)
        engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        val latest = assertNotNull(engine.commandTripReport(null, TelegramTemplateLanguage.EN))
        assertTrue(latest.getBoolean("completed"))
        assertEquals("2", latest.getJSONObject("variables").getString("total_distance_km"))
    }

    private var config = TelegramEventConfig(TelegramEventType.entries.toSet(), 5, 12.0,
        60_000L, 30_000L, language = TelegramTemplateLanguage.EN)
    private val normalizer = VehicleStateNormalizer()
    private val base = 1_797_000_000_000L

    private fun input(engine: TelegramEventEngine, elapsed: Long, vararg values: Pair<String, String>,
        startedPowerSessionId: String? = null,
        energySnapshot: com.bydcollector.collector.data.energy.EnergySnapshot? = null) =
        engine.onSourcePoll(elapsed, Instant.ofEpochMilli(base + elapsed).toString(),
            PollSampleSource("sample:$elapsed", "boot", elapsed, "source", elapsed),
            values.mapIndexed { index, value ->
                val entry = DirectFidRegistry.entries.first { it.key == value.first }
                val callback = if (elapsed == 0L) null else CallbackValueSource(
                    "boot", "source", 1, 1L, 1L, elapsed * 100 + index,
                    entry.dev, entry.fid, if (entry.tx == 7) 2 else 1, value.second.toInt(),
                    base + elapsed, elapsed, null, "callback")
                PollReading(value.first, value.second,
                    if (value.first in setOf(VOLTAGE, SUPPLY, CURRENT, ENERGY, REMAINING)) Float.fromBits(value.second.toInt()).toString() else value.second,
                    callback)
            }, PollOrigin.REPLAY,
            "boot", config, base + 1_000_000L, normalizer, nowElapsedMs = 1_000_000L,
            startedPowerSessionId = startedPowerSessionId, energySnapshot = energySnapshot)

    @Test fun powerSessionKeepsTheOnBoundaryAcrossParkingDrivingAndReload() {
        var engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", ODOMETER to "1000", SOC to "75", startedPowerSessionId = "on:1")
        assertNull(engine.state.tripId)
        assertEquals(0.0, engine.state.powerSession!!.distance.completeKm)
        input(engine, 60_000, SOC to "74")
        input(engine, 120_000, GEAR to "4")
        assertEquals(74.0, engine.state.tripStartSoc)
        input(engine, 180_000, ODOMETER to "1010", SOC to "73")
        engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        input(engine, 240_000, GEAR to "1")
        assertEquals(base, engine.state.powerSession!!.startedAtMs)
        assertEquals(75.0, engine.state.powerSession!!.startSoc)
        assertEquals(1.0, engine.state.powerSession!!.distance.completeKm)
        input(engine, 245_000, SOC to "72")
        assertEquals(73.0, engine.state.tripEndPowerSession!!.endSoc)
        assertEquals(72.0, engine.state.powerSession!!.endSoc)
        input(engine, 246_000, ODOMETER to "-1")
        assertNull(engine.state.powerSession!!.distance.completeKm)
        input(engine, 247_000, ODOMETER to "10")
        assertNull(engine.state.powerSession!!.distance.completeKm)
    }

    private fun tick(engine: TelegramEventEngine, elapsed: Long) =
        engine.onDetectorTimer(config, base + elapsed, "boot", elapsed, normalizer)

    @Test fun legacyEnergyPreservesKnownSubtotalWithoutCertifyingMissingStartOrReset() {
        var engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", ODOMETER to "1000")
        input(engine, 100, GEAR to "4")
        input(engine, 500, ENERGY to 10f.toRawBits().toString(), SOC to "72")
        assertNull(engine.state.tripStartSoc)
        assertNull(engine.state.bootStartSoc)
        input(engine, 1_000, ENERGY to 11f.toRawBits().toString(), ODOMETER to "1010")
        assertEquals(1.0, assertNotNull(engine.state.tripAccumulatedEnergyKwh), 1e-6, engine.state.toJson())
        engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        input(engine, 2_000, GEAR to "1")
        val first = tick(engine, 32_000).events.single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("n/a", first.variables["trip_energy_kwh"])
        assertEquals("n/a", first.variables["total_energy_kwh"])
        assertEquals(1.0, engine.state.bootTotalEnergyKwh, 1e-6)
        input(engine, 33_000, GEAR to "4")
        input(engine, 34_000, ENERGY to 12f.toRawBits().toString(), ODOMETER to "1020")
        input(engine, 35_000, GEAR to "1")
        val second = tick(engine, 65_000).events.single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("1", second.variables["trip_energy_kwh"])
        assertEquals("n/a", second.variables["total_energy_kwh"])
        input(engine, 66_000, GEAR to "4")
        input(engine, 67_000, ENERGY to 1f.toRawBits().toString(), ODOMETER to "1030")
        input(engine, 68_000, GEAR to "1")
        assertEquals("n/a", tick(engine, 98_000).events.single { it.type == TelegramEventType.TRIP_SUMMARY }
            .variables["trip_energy_kwh"])
    }

    @Test fun delayedAcquisitionBeforeDepartureCanRecoverSocAndLegacyEnergyStart() {
        val engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", ODOMETER to "1000")
        input(engine, 100, GEAR to "4")
        input(engine, 50, ENERGY to 10f.toRawBits().toString(), SOC to "72")
        assertEquals(72.0, engine.state.tripStartSoc)
        input(engine, 1_000, ENERGY to 11f.toRawBits().toString(), ODOMETER to "1010")
        input(engine, 2_000, GEAR to "1")
        assertEquals("1", tick(engine, 32_000).events.single { it.type == TelegramEventType.TRIP_SUMMARY }
            .variables["total_energy_kwh"])
    }

    @Test fun odometerDistanceUsesCachedStartWithoutGpsAndSurvivesStateReload() {
        var engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", ODOMETER to "1000", SOC to "72")
        input(engine, 100, GEAR to "4")
        engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        input(engine, 1_000, GEAR to "1")
        // Exactly at the report deadline: this real input must update distance before rendering.
        val result = input(engine, 31_000, ODOMETER to "1008")
        val report = result.events.single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("0.8", report.variables["trip_distance_km"])
        assertEquals("0.8", report.variables["total_distance_km"])
        assertTrue(tick(engine, 32_000).events.none { it.type == TelegramEventType.TRIP_SUMMARY })
    }

    @Test fun lateStartKeepsKnownDistanceButDoesNotTurnIncompleteTotalIntoZero() {
        var engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", SOC to "72")
        input(engine, 100, GEAR to "4")
        input(engine, 500, ODOMETER to "1000")
        input(engine, 1_000, ODOMETER to "1008", SOC to "70")
        engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        assertEquals(0.8, engine.state.tripDistance.knownKm!!, 0.00001)
        assertNull(engine.state.tripDistance.completeKm)
        input(engine, 2_000, GEAR to "1")
        val first = tick(engine, 32_000).events.single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("n/a", first.variables["total_distance_km"])
        assertEquals("n/a", first.variables["total_net_kwh_per_100km"])
        assertEquals(0.8, engine.state.bootTotalDistanceKm, 0.00001)
        input(engine, 33_000, GEAR to "4")
        input(engine, 34_000, ODOMETER to "1018")
        input(engine, 35_000, GEAR to "1")
        val second = tick(engine, 65_000).events.single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("1", second.variables["trip_distance_km"])
        assertEquals("n/a", second.variables["total_distance_km"])
        assertEquals(1.8, engine.state.bootTotalDistanceKm, 0.00001)
        val legacy = org.json.JSONObject(engine.state.toJson()).apply {
            remove("tripDistance"); remove("bootTotalDistanceComplete")
        }
        val restored = TelegramEventState.fromJson(legacy.toString())
        assertFalse(restored.bootTotalDistanceComplete)
        assertEquals(engine.state.bootTotalDistanceKm, restored.bootTotalDistanceKm)
    }

    @Test fun delayedPreDepartureEvidenceRecoversStartButCounterResetRemainsInvalid() {
        val engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", SOC to "72")
        input(engine, 100, GEAR to "4")
        // Delivery is late, but the source captured this value before departure.
        input(engine, 50, ODOMETER to "1000")
        input(engine, 1_000, ODOMETER to "1008")
        assertEquals(0.8, engine.state.tripDistance.completeKm!!, 0.00001)
        input(engine, 2_000, ODOMETER to "10", SOC to "70")
        input(engine, 3_000, ODOMETER to "1010")
        assertEquals("odometer_reset", engine.state.tripDistance.error)
        val report = engine.onPowerOffConfirmed(config, TelegramPowerOffSnapshot(soc = 70.0), nowMs = base + 4_000).events
            .single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("n/a", report.variables["trip_distance_km"])
        assertEquals("n/a", report.variables["total_distance_km"])
    }

    @Test fun validUnchangedOdometerStaysZeroAtPowerOff() {
        val engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", ODOMETER to "1000", SOC to "72")
        input(engine, 100, GEAR to "4")
        input(engine, 1_000, SOC to "70")
        val report = engine.onPowerOffConfirmed(config, TelegramPowerOffSnapshot(soc = 70.0), nowMs = base + 2_000).events
            .single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("0", report.variables["total_distance_km"])
    }

    @Test fun completionWithNewerOdometerUpdatesTheFinalDistance() {
        val engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", ODOMETER to "1000", SOC to "72")
        input(engine, 100, GEAR to "4")
        val report = engine.onPowerOffConfirmed(config,
            TelegramPowerOffSnapshot(odometerKm = 100.8, soc = 72.0), nowMs = base + 2_000).events
            .single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("0.8", report.variables["total_distance_km"])
    }

    @Test fun completionDoesNotRevalidateAnOdometerAfterAnInvalidSourceValue() {
        val engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", ODOMETER to "1000", SOC to "72")
        input(engine, 100, GEAR to "4")
        input(engine, 1_000, ODOMETER to "-10011", SOC to "70")
        val report = engine.onPowerOffConfirmed(config,
            TelegramPowerOffSnapshot(odometerKm = 100.0, soc = 70.0), nowMs = base + 2_000).events
            .single { it.type == TelegramEventType.TRIP_SUMMARY }
        assertEquals("n/a", report.variables["total_distance_km"])
    }

    @Test fun unreadableStateBaselinesCurrentConditionsWithoutReplayingOldNotifications() {
        assertFails { TelegramEventState.fromJson("{broken") }
        val recovered = TelegramEventState.recoverJson("{broken")
        val engine = TelegramEventEngine(TelegramEventState.fromJson(recovered.toJson()))
        assertTrue(input(engine, 0, GUN to "2", SOC to "100", BMS to "1",
            VOLTAGE to 11f.toRawBits().toString()).events.isEmpty())
        assertTrue(tick(engine, 61_000L).events.isEmpty())
        input(engine, 62_000L, GUN to "1")
        assertTrue(tick(engine, 65_000L).events.any { it.type == TelegramEventType.CHARGE_GUN_DISCONNECTED })
    }

    @Test fun singleCableAndChargingEdgesSurviveAppRestartAndConfirmWithoutMoreSamples() {
        val engine = TelegramEventEngine()
        input(engine, 0, GUN to "1")
        input(engine, 10, SOC to "50", BMS to "1")
        val candidate = input(engine, 100, GUN to "2")
        assertTrue(candidate.events.isEmpty())
        val restored = TelegramEventEngine(TelegramEventState.fromJson(candidate.state.toJson()))
        assertTrue(tick(restored, 1099).events.isEmpty())
        val confirmed = tick(restored, 1100)
        assertEquals(setOf(TelegramEventType.CHARGE_GUN_CONNECTED, TelegramEventType.CHARGING_STARTED),
            confirmed.events.map { it.type }.toSet())
        assertTrue(tick(restored, 5000).events.isEmpty())
        input(restored, 6000, SOC to "100")
        assertEquals(listOf(TelegramEventType.CHARGED_TO_100), tick(restored, 7000).events.map { it.type })
        assertTrue(tick(restored, 8000).events.isEmpty())
    }

    @Test fun invalidCableCancelsCandidateAndNewValidValueGetsItsOwnSecond() {
        val engine = TelegramEventEngine()
        input(engine, 0, GUN to "1")
        input(engine, 100, GUN to "2")
        input(engine, 500, GUN to "-10011")
        assertTrue(tick(engine, 1500).events.isEmpty())
        input(engine, 2000, GUN to "2")
        assertTrue(tick(engine, 2999).events.isEmpty())
        assertEquals(listOf(TelegramEventType.CHARGE_GUN_CONNECTED), tick(engine, 3000).events.map { it.type })
    }

    @Test fun briefDisconnectIsCancelledAndPersistentDisconnectSurvivesRestart() {
        val engine = TelegramEventEngine()
        input(engine, 0, GUN to "2")
        input(engine, 100, GUN to "1")
        assertTrue(tick(engine, 1100).events.isEmpty())
        assertTrue(input(engine, 1101, GUN to "2").events.isEmpty())
        assertTrue(tick(engine, 4101).events.isEmpty())
        val candidate = input(engine, 5000, GUN to "1")
        val restored = TelegramEventEngine(TelegramEventState.fromJson(candidate.state.toJson()))
        assertTrue(tick(restored, 7999).events.isEmpty())
        assertEquals(listOf(TelegramEventType.CHARGE_GUN_DISCONNECTED), tick(restored, 8000).events.map { it.type })
        assertTrue(tick(restored, 9000).events.isEmpty())
    }

    @Test fun legacyDisconnectDeadlineIsExtendedOnceFromItsOriginalStart() {
        val engine = TelegramEventEngine()
        input(engine, 0, GUN to "2")
        val candidate = input(engine, 100, GUN to "1")
        val legacy = org.json.JSONObject(candidate.state.toJson())
        legacy.getJSONObject("detectorTiming").getJSONObject("pending").getJSONObject("gun").apply {
            remove("duration")
            put("elapsed", 1100L)
        }
        val restored = TelegramEventEngine(TelegramEventState.fromJson(legacy.toString()))
        assertTrue(tick(restored, 1100).events.isEmpty())
        val reopened = TelegramEventEngine(TelegramEventState.fromJson(restored.state.toJson()))
        assertTrue(tick(reopened, 3099).events.isEmpty())
        assertEquals(listOf(TelegramEventType.CHARGE_GUN_DISCONNECTED), tick(reopened, 3100).events.map { it.type })
    }

    @Test fun onlySelectedSupplyCanConfirmLowVoltageAfterRestart() {
        config = config.copy(auxVoltageSource = AuxVoltageSource.SUPPLY)
        var engine = TelegramEventEngine()
        val low = 11.5f.toRawBits().toString()
        val normal = 13.5f.toRawBits().toString()
        input(engine, 0, SOC to "50")
        input(engine, 100, VOLTAGE to low)
        assertTrue(tick(engine, 60_100).events.isEmpty())
        input(engine, 61_000, SUPPLY to low)
        input(engine, 70_000, VOLTAGE to normal)
        engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        assertTrue(tick(engine, 120_999).events.isEmpty())
        val event = tick(engine, 121_000).events.single()
        assertEquals(TelegramEventType.LOW_12V_VOLTAGE, event.type)
        assertEquals("11.5", event.variables["battery_12v"])
        input(engine, 122_000, SUPPLY to 12.2f.toRawBits().toString())
        input(engine, 123_000, SUPPLY to low)
        assertTrue(tick(engine, 183_000).events.isEmpty())
    }

    @Test fun lateSocSeedsProgressAndQuietLowVoltageHasARealDeadline() {
        val engine = TelegramEventEngine()
        input(engine, 0, GUN to "2", BMS to "1")
        input(engine, 100, SOC to "50", VOLTAGE to 11.5f.toRawBits().toString())
        assertEquals(listOf(TelegramEventType.CHARGING_PROGRESS), input(engine, 200, SOC to "55").events.map { it.type })
        assertTrue(tick(engine, 60099).events.isEmpty())
        assertEquals(listOf(TelegramEventType.LOW_12V_VOLTAGE), tick(engine, 60100).events.map { it.type })
        assertTrue(tick(engine, 120100).events.isEmpty())
    }

    @Test fun replayedShortParkingDoesNotEndTripUsingHostTime() {
        val engine = TelegramEventEngine()
        input(engine, 0, GEAR to "1", SOC to "80")
        val moving = input(engine, 100, GEAR to "4")
        val leg = assertNotNull(moving.state.tripId)
        engine.bindTripPowerSession(leg, "power-session")
        input(engine, 200, SOC to "78")
        input(engine, 1000, GEAR to "1")
        val resumed = input(engine, 2000, GEAR to "4")
        assertTrue(resumed.events.isEmpty())
        assertEquals(leg, resumed.state.tripId)
        input(engine, 3000, GEAR to "1")
        val parked = tick(engine, 33000)
        assertEquals(listOf(TelegramEventType.TRIP_SUMMARY), parked.events.map { it.type })
        assertNull(parked.state.tripId)
        val reset = engine.reset()
        val restored = TelegramEventState.fromJson(reset.toJson())
        assertEquals("power-session", restored.detectorTiming.reportedPowerSessionId)
        assertTrue(restored.tripSummaryCreatedInPowerSession)
        assertTrue(restored.detectorTiming.pending.isEmpty())
    }

    @Test fun quietLowChargingPowerStopsOnlyAfterSixtyContinuousSeconds() {
        val engine = TelegramEventEngine()
        input(engine, 0, GUN to "1")
        input(engine, 100, GUN to "2", BMS to "0", "charging_charge_battery_volt" to "400",
            CURRENT to (-50f).toRawBits().toString())
        assertTrue(tick(engine, 1100).events.any { it.type == TelegramEventType.CHARGING_STARTED })
        input(engine, 2000, CURRENT to 0f.toRawBits().toString())
        assertTrue(tick(engine, 61999).events.isEmpty())
        assertEquals(listOf(TelegramEventType.CHARGING_STOPPED), tick(engine, 62000).events.map { it.type })
        assertTrue(tick(engine, 120000).events.isEmpty())
    }

    @Test fun chargingStopReportsTheObservedSessionAndUpgradesOnlyExactDefaults() {
        val engine = TelegramEventEngine(ecMeanKwhPer100Km = { 20.0 })
        input(engine, 0, GUN to "1")
        input(engine, 100, SOC to "50", REMAINING to 40f.toRawBits().toString(), GUN to "2", BMS to "1")
        tick(engine, 1_100)
        input(engine, 360_000, SOC to "55", REMAINING to 44f.toRawBits().toString())
        input(engine, 360_100, GUN to "1")
        val event = tick(engine, 363_100).events.single { it.type == TelegramEventType.CHARGING_STOPPED }
        val context = RuntimeEnvironment.getApplication()
        val settings = CollectorSettings(context)
        val clock = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        val period = "${clock.format(java.util.Date(base + 100))} → ${clock.format(java.util.Date(base + 360_100))} (00:06)"
        for ((language, old) in listOf(
            TelegramTemplateLanguage.UK to "⏹️ Заряджання зупинено\n🔋 SOC: {soc}%\n⏱️ Тривалість: {charge_duration}\n🕒 Час: {time}",
            TelegramTemplateLanguage.EN to "⏹️ Charging stopped\n🔋 SOC: {soc}%\n⏱️ Duration: {charge_duration}\n🕒 Time: {time}"
        )) {
            settings.setUiLanguageCode(language.name.lowercase())
            settings.setTelegramTemplate(event.type.key, old)
            fun saved() = CollectorSettings(context).telegramTemplate(event.type.key)
            val report = renderTelegramPayload(event, saved(), language)
            assertFalse(report.usedFallback)
            assertEquals(if (language == TelegramTemplateLanguage.UK)
                "⏹️ Заряджання зупинено на 55%\n📈 Заряджено: 5% / 4 кВт·год\n⏱️ Час заряджання: $period\n🔋 Енергія: 44 кВт·год\n🛣️ Запас ходу: 220 км"
            else
                "⏹️ Charging stopped at 55%\n📈 Charged: 5% / 4 kWh\n⏱️ Charging time: $period\n🔋 Energy: 44 kWh\n🛣️ Range: 220 km", report.text)
            settings.setTelegramTemplate(event.type.key, "$old ")
            assertEquals("$old ", saved())
            assertFalse(renderTelegramPayload(event, saved(), language).usedFallback)
        }
    }

    @Test fun chargingSurvivesShortCablePulseAndStopsOnTheSharedDisconnectDeadline() {
        var engine = TelegramEventEngine()
        input(engine, 0, GUN to "1", SOC to "50")
        input(engine, 100, GUN to "2", BMS to "1")
        tick(engine, 1_100)
        val session = assertNotNull(engine.state.chargingSessionId)
        input(engine, 2_000, GUN to "1")
        assertTrue(tick(engine, 3_100).events.isEmpty())
        engine = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        assertTrue(input(engine, 4_900, GUN to "2").events.isEmpty())
        assertEquals(session, engine.state.chargingSessionId)
        assertTrue(tick(engine, 5_000).events.isEmpty())
        input(engine, 6_000, GUN to "1")
        assertTrue(tick(engine, 8_999).events.isEmpty())
        val stopped = tick(engine, 9_000)
        assertEquals(setOf(TelegramEventType.CHARGE_GUN_DISCONNECTED, TelegramEventType.CHARGING_STOPPED),
            stopped.events.map { it.type }.toSet())
        assertNull(engine.state.chargingSessionId)
        assertTrue(tick(engine, 10_000).events.isEmpty())
    }

    companion object {
        private const val GUN = "charging_1009_876609586_5"
        private const val BMS = "charging_1009_876609560_5"
        private const val SOC = "statistic_1014_1145045040_5"
        private const val GEAR = "gearbox_1011_555745336_5"
        private const val ODOMETER = "statistic_1014_1246765072_5"
        private const val VOLTAGE = "ota_battery_voltage"
        private const val SUPPLY = "ota_battery_power_voltage"
        private const val CURRENT = "charging_charge_current"
        private const val REMAINING = "power_battery_remain_electricity"
        private const val ENERGY = "statistic_statistic_this_trip_total_elec_consumption"
    }
}
