package com.bydcollector.collector.service

import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.direct.DirectGetLineage
import com.bydcollector.collector.data.input.BusinessContinuityState
import com.bydcollector.collector.data.input.BusinessInputContinuity
import com.bydcollector.collector.data.normalized.VehicleStateNormalizer
import com.bydcollector.collector.data.polling.PollOrigin
import com.bydcollector.collector.data.polling.PollSampleSource
import com.bydcollector.collector.telegram.TelegramCommand
import com.bydcollector.collector.telegram.TelegramCommandReports
import com.bydcollector.collector.telegram.TelegramCommands
import com.bydcollector.collector.telegram.TelegramEventType
import com.bydcollector.collector.telegram.TelegramTemplateCatalog
import com.bydcollector.collector.telegram.TelegramTemplateLanguage
import com.bydcollector.collector.telegram.TelegramTemplateParser
import com.bydcollector.collector.telegram.TelegramTemplateToken
import com.bydcollector.collector.telegram.ChargingEtaSelection
import com.bydcollector.collector.telegram.renderTelegramPayload
import java.time.Instant
import java.util.Date
import java.util.Locale
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TelegramChargingEtaRuntimeTest {
    @Test fun losingBmsRevertsTheStatusClockToTheAvailablePowerEvidence() {
        val engine = TelegramEventEngine()
        val config = config().copy(commandReportsEnabled = true)
        val bms = "charging_1009_876609560_5"
        for (sequence in 0L..2L) poll(engine, config, sequence, 50.0, qualified = true)
        poll(engine, config, 3, 50.0, qualified = true, onlyKeys = setOf(bms))
        assertEquals(WALL_BASE + 3 * SAMPLE_INTERVAL_MS, engine.state.confirmedChargingObservedAtMs)
        val lost = engine.state.rawSourceInputs.getValue(bms).stamp.copy(identity = "lost-bms",
            sequence = 4, elapsedMs = 4 * SAMPLE_INTERVAL_MS, wallMs = WALL_BASE + 4 * SAMPLE_INTERVAL_MS)
        val result = poll(engine, config, 4, 50.0, qualified = true, onlyKeys = emptySet(),
            continuityUpdates = mapOf(bms to BusinessInputContinuity(BusinessContinuityState.LOST,
                lost, null, null, null, false, "source_lost")))
        assertEquals(true, result.state.chargingActive)
        assertEquals(WALL_BASE + 2 * SAMPLE_INTERVAL_MS, result.state.confirmedChargingObservedAtMs)
    }

    @Test fun lowPowerDoesNotDateTheActiveStatusBeforeStopConfirmation() {
        val engine = TelegramEventEngine()
        val config = config().copy(commandReportsEnabled = true)
        for (sequence in 0L..2L) poll(engine, config, sequence, 50.0, qualified = true)
        val lastActive = WALL_BASE + 2 * SAMPLE_INTERVAL_MS
        assertEquals(lastActive, engine.state.confirmedChargingObservedAtMs)
        val pending = poll(engine, config, 3, 50.0, bmsState = 0, currentAmps = 0.0, qualified = true)
        assertEquals(true, pending.state.chargingActive)
        assertNotNull(pending.state.chargingLowPowerSinceMs)
        val restored = TelegramEventState.fromJson(pending.state.toJson())
        assertEquals(lastActive, restored.confirmedChargingObservedAtMs)
        val stopped = poll(TelegramEventEngine(restored), config, 16, 50.0, bmsState = 0,
            currentAmps = 0.0, qualified = true)
        assertEquals(false, stopped.state.chargingActive)
        assertEquals(WALL_BASE + 16 * SAMPLE_INTERVAL_MS, stopped.state.confirmedChargingObservedAtMs)
    }

    @Test fun firstChargingReportShowsOnlySessionThenRestoresStepAfterRestart() {
        for (language in TelegramTemplateLanguage.entries) {
            val config = config().copy(language = language, commandReportsEnabled = true)
            val uk = language == TelegramTemplateLanguage.UK
            val step = if (uk) "За крок" else "This step"
            val duration = if (uk) "Час кроку" else "Step time"
            val total = if (uk) "За сесію" else "Session total"
            fun checkBlocks(text: String, both: Boolean) {
                assertEquals(both, step in text, text)
                assertEquals(both, duration in text, text)
                assertTrue(total in text && (if (uk) "Час сесії" else "Session time") in text, text)
                assertTrue("\n\n\n" !in text)
            }
            fun command(engine: TelegramEventEngine, soc: Double, custom: String? = null) =
                TelegramCommandReports.render(TelegramCommand.CHARGING, custom, language, TelegramCommands.defaults(),
                    emptyList(), null, engine.commandChargingReport(soc, 20.0, 20.0, language), emptyMap(),
                    null, 0, chargingActive = true)

            val engine = TelegramEventEngine()
            poll(engine, config, 0, 51.0)
            checkBlocks(command(engine, 52.0), both = false)
            val custom = "🔋 {charge_step_added_percent}% / {charge_added_percent}%"
            assertEquals("🔋 1% / 1%", command(engine, 52.0, custom))
            val first = poll(engine, config, 1, 55.0).events.single()
            checkBlocks(assertNotNull(renderTelegramPayload(first, null, language).text), both = false)
            assertEquals("🔋 4% / 4%", renderTelegramPayload(first, custom, language).text)
            val resumed = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
            checkBlocks(command(resumed, 56.0), both = true)
            val second = poll(resumed, config, 2, 60.0).events.single()
            val text = assertNotNull(renderTelegramPayload(second, null, language).text)
            checkBlocks(text, both = true)
            assertTrue("$step: +5%" in text && "$total: +9%" in text, text)
        }
    }

    @Test fun lateSocSurvivesRestartAsStepWithoutInventingSessionGains() {
        val config = config().copy(commandReportsEnabled = true)
        val engine = TelegramEventEngine()
        val charging = setOf("charging_1009_876609560_5", "charging_1009_876609586_5")
        val soc = "statistic_1014_1145045040_5"
        poll(engine, config, 0, 51.0, qualified = true, onlyKeys = charging)
        assertNotNull(engine.state.chargingSessionId)
        val noGains = engine.commandChargingReport(null, null, null, config.language)
        poll(engine, config, 1, 51.0, qualified = true, onlyKeys = charging + soc)
        val resumed = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        val before = resumed.commandChargingReport(51.0, null, null, config.language)
        assertEquals("0", before["charge_step_added_percent"])
        val first = poll(resumed, config, 2, 55.0, qualified = true, onlyKeys = charging + soc).events.single()
        assertTrue(first.omitCurrent)
        assertEquals("4", first.variables["charge_step_added_percent"])
        val fields = setOf("charge_step_added_percent", "charge_step_added_kwh", "charge_step_duration",
            "charge_added_percent", "charge_added_kwh", "charge_duration")
        fun selected(template: String) = TelegramTemplateParser.parse(template).tokens
            .filterIsInstance<TelegramTemplateToken.Variable>().map { it.name }.intersect(fields)
        val measured = setOf("charge_step_added_percent", "charge_step_duration", "charge_duration")
        for (language in TelegramTemplateLanguage.entries) {
            assertEquals(setOf("charge_duration"), selected(TelegramCommands.chargingTemplate(language, true, noGains)))
            assertEquals(measured, selected(TelegramCommands.chargingTemplate(language, true, before)))
            val stock = TelegramTemplateCatalog.defaultTemplate(first.type, language)
            assertEquals(measured, selected(TelegramTemplateCatalog.templateForRendering(
                first.type, stock, language, first.omitCurrent, first.variables)))
            assertNotNull(renderTelegramPayload(first, null, language).text)
        }
    }

    @Test fun disabledProgressDoesNotConsumeFirstReportAndNewChargeStartsOver() {
        val engine = TelegramEventEngine()
        val config = config()
        val disabled = config.copy(enabledEvents = emptySet(), commandReportsEnabled = true)
        poll(engine, disabled, 0, 50.0)
        assertTrue(poll(engine, disabled, 1, 55.0).events.isEmpty())
        val resumed = TelegramEventEngine(TelegramEventState.fromJson(engine.state.toJson()))
        val first = poll(resumed, config, 2, 60.0).events.single()
        assertTrue(first.omitCurrent)
        assertEquals("10", first.variables["charge_added_percent"])
        assertEquals("5", first.variables["charge_step_added_percent"])
        for (i in 3L..5L) poll(resumed, config, i, 60.0, bmsState = 2, currentAmps = 0.0)
        assertNull(resumed.state.chargingSessionId)
        for (i in 6L..8L) poll(resumed, config, i, 60.0)
        assertTrue(poll(resumed, config, 9, 65.0).events.single().omitCurrent)
    }

    @Test fun commandBlocksUseRealSessionBaselinesKeepZeroAndDisappearWhenInactive() {
        val engine = TelegramEventEngine()
        val config = config().copy(commandReportsEnabled = true)
        for (sequence in 0L..2L) poll(engine, config, sequence, 50.0)
        val active = engine.commandChargingReport(50.0, 20.0, 20.0, TelegramTemplateLanguage.EN)
        assertTrue(active.getValue("charge_step_summary").contains("+0%"))
        assertTrue(active.getValue("charge_session_summary").contains("+0 kWh"))
        assertEquals("", active.getValue("charge_forecast"))
        for (sequence in 3L..5L) poll(engine, config, sequence, 50.0, bmsState = 2, currentAmps = 0.0)
        val inactive = engine.commandChargingReport(50.0, 20.0, 0.0, TelegramTemplateLanguage.EN)
        assertEquals("", inactive.getValue("charge_step_summary"))
        assertEquals("", inactive.getValue("charge_session_summary"))
        assertEquals("", inactive.getValue("charge_forecast"))
    }

    @Test
    fun sparseQualifiedSourcesKeepEtaAndReportedInvalidVoltageRemovesIt() {
        val engine = TelegramEventEngine()
        val config = config()
        for (sequence in 0L..2L) poll(engine, config, sequence, 50.0, qualified = true)
        val progress = poll(engine, config, 42L, 55.0, qualified = true,
            onlyKeys = setOf("statistic_1014_1145045040_5"))
            .events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals("50m", progress.variables["charge_time_to_full"])
        poll(engine, config, 43L, 55.0, qualified = true,
            onlyKeys = setOf("charging_charge_battery_volt"), invalidVoltage = true)
        val lost = poll(engine, config, 44L, 60.0, qualified = true,
            onlyKeys = setOf("statistic_1014_1145045040_5"))
            .events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals("—", lost.variables["charge_time_to_full"])
    }

    @Test
    fun progressUsesFreshAcWindowAndTypeChangeResetsOnlyEtaHistory() {
        val engine = TelegramEventEngine()
        val config = config()

        var result = poll(engine, config, 0, 50.0)
        assertTrue(result.events.isEmpty())
        val sessionId = assertNotNull(result.state.chargingSessionId)
        result = poll(engine, config, 1, 50.0)
        assertEquals(sessionId, result.state.chargingSessionId)
        result = poll(engine, config, 2, 50.0)
        assertEquals(sessionId, result.state.chargingSessionId)

        for (sequence in 3L..14L) {
            result = poll(
                engine,
                config,
                sequence,
                if (sequence == 14L) 55.0 else 50.0
            )
        }

        val progress = result.events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals("AC (slow)", progress.variables["charge_type"])
        assertEquals("50m", progress.variables["charge_time_to_full"])
        val finishAt = Instant.ofEpochMilli(WALL_BASE + 70_000L + 50L * 60_000L)
        assertEquals(
            java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date.from(finishAt)),
            progress.variables["charge_full_time"]
        )
        assertEquals("$sessionId:progress:55", progress.dedupeKey)
        assertTrue(progress.chargingEtaDiagnosticDetail.orEmpty().contains("window_power_kw=20"))

        val changedType = poll(engine, config, 15, 60.0, chargeType = 4, gunType = 3)
        val dcProgress = changedType.events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals("DC (fast)", dcProgress.variables["charge_type"])
        assertEquals("—", dcProgress.variables["charge_time_to_full"])
        assertEquals("—", dcProgress.variables["charge_full_time"])
        assertEquals("$sessionId:progress:60", dcProgress.dedupeKey)
        assertTrue(changedType.chargingEtaStateDiagnosticDetail.orEmpty().contains("eta_reason=type_changed"))
        assertEquals(sessionId, changedType.state.chargingSessionId)
    }

    @Test
    fun replaySampleDoesNotFillTheLivePowerCoverageGap() {
        val engine = TelegramEventEngine()
        val config = config()
        poll(engine, config, 0, 50.0)
        poll(engine, config, 1, 50.0)
        poll(engine, config, 2, 50.0)
        val replay = poll(engine, config, 3, 50.0, origin = PollOrigin.REPLAY)
        assertTrue(replay.events.isEmpty())

        var result = replay
        for (sequence in 4L..14L) {
            result = poll(
                engine,
                config,
                sequence,
                if (sequence == 14L) 55.0 else 50.0
            )
        }
        val progress = result.events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals("—", progress.variables["charge_time_to_full"])
        assertEquals("—", progress.variables["charge_full_time"])
        assertTrue(progress.chargingEtaDiagnosticDetail.orEmpty().contains("eta_reason=insufficient_power_window"))
    }

    @Test
    fun delayedReportsPreserveTheirMeasurementTimeForecastForAcAndOem() {
        val delayMs = 72L * 60L * 60L * 1_000L
        for (selection in ChargingEtaSelection.entries) {
            val config = config(acSelection = selection)
            // Replay the same persisted session, not separately generated session IDs.
            val seed = poll(TelegramEventEngine(), config, 0, 50.0, oemMinutes = 48)
            fun report(offsetMs: Long, delayedOnlyAtThreshold: Boolean = false): TelegramDetectedEvent {
                val engine = TelegramEventEngine(TelegramEventState.fromJson(seed.state.toJson()))
                var result = seed
                for (sequence in 1L..14L) {
                    result = poll(engine, config, sequence, if (sequence == 14L) 55.0 else 50.0,
                        oemMinutes = 48, nowOffsetMs = if (!delayedOnlyAtThreshold || sequence == 14L) offsetMs else 0L)
                }
                return result.events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
            }

            val immediate = report(0)
            val delayed = report(delayMs)
            val delayedThresholdOnly = report(delayMs, delayedOnlyAtThreshold = true)
            val minutes = if (selection == ChargingEtaSelection.CALCULATED) 50L else 48L
            val finishAt = Instant.ofEpochMilli(WALL_BASE + 70_000L + minutes * 60_000L)
            assertEquals(minutes.toString() + "m", immediate.variables["charge_time_to_full"])
            assertEquals(
                java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date.from(finishAt)),
                immediate.variables["charge_full_time"]
            )
            for (event in listOf(delayed, delayedThresholdOnly)) {
                assertEquals(WALL_BASE + 70_000L, event.occurredAtMs)
                assertEquals(immediate.dedupeKey, event.dedupeKey)
                assertEquals(immediate.variables, event.variables)
                assertEquals(immediate.chargingEtaDiagnosticDetail, event.chargingEtaDiagnosticDetail)
            }
        }
    }

    @Test
    fun delayedReportStillRejectsPowerThatWasAlreadyStaleAtTheMeasurement() {
        val engine = TelegramEventEngine()
        val config = config()
        for (sequence in 0L..14L) poll(engine, config, sequence, 50.0)
        val result = poll(engine, config, 20L, 55.0,
            onlyKeys = setOf("statistic_1014_1145045040_5"), nowOffsetMs = 72L * 3_600_000L)
        val event = result.events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals("—", event.variables["charge_time_to_full"])
        assertEquals("—", event.variables["charge_full_time"])
        assertTrue(event.chargingEtaDiagnosticDetail.orEmpty().contains("eta_reason=insufficient_power_window"))
    }

    @Test
    fun selectorChangesUseWarmHistoryAndRestartPauseResumeDoNotChangeChargeIdentity() {
        val engine = TelegramEventEngine()
        val oemOnly = config(acSelection = ChargingEtaSelection.OEM_ONLY)
        poll(engine, oemOnly, 0, 50.0)
        poll(engine, oemOnly, 1, 50.0)
        poll(engine, oemOnly, 2, 50.0)
        var firstProgress = poll(engine, oemOnly, 3, 50.0)
        for (sequence in 4L..14L) {
            firstProgress = poll(
                engine,
                oemOnly,
                sequence,
                if (sequence == 14L) 55.0 else 50.0
            )
        }
        val sessionId = assertNotNull(firstProgress.state.chargingSessionId)
        val oemOnlyEvent = firstProgress.events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals("—", oemOnlyEvent.variables["charge_time_to_full"])

        val calculated = oemOnly.copy(
            acEtaSelection = ChargingEtaSelection.CALCULATED,
            dcEtaSelection = ChargingEtaSelection.OEM_ONLY
        )
        val calculatedResult = poll(engine, calculated, 15, 60.0)
        val calculatedProgress = calculatedResult
            .events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals("$sessionId:progress:60", calculatedProgress.dedupeKey)
        assertEquals("40m", calculatedProgress.variables["charge_time_to_full"])

        val restarted = TelegramEventEngine(TelegramEventState.fromJson(calculatedResult.state.toJson()))
        var result = poll(restarted, calculated, 16, 65.0)
        val afterRestart = result.events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals(sessionId, result.state.chargingSessionId)
        assertEquals("$sessionId:progress:65", afterRestart.dedupeKey)
        assertEquals("—", afterRestart.variables["charge_time_to_full"])

        result = poll(restarted, calculated, 17, 65.0, bmsState = 13)
        assertNotNull(
            result.chargingEtaStateDiagnosticDetail,
            "active=${result.state.chargingActive} evidence=${result.state.chargingEvidenceSource}"
        )
        assertTrue(
            result.chargingEtaStateDiagnosticDetail.orEmpty().contains("eta_reason=paused"),
            result.chargingEtaStateDiagnosticDetail.orEmpty()
        )
        result = poll(restarted, calculated, 18, 65.0, bmsState = 13)
        assertNull(result.chargingEtaStateDiagnosticDetail)
        result = poll(restarted, calculated, 19, 65.0, bmsState = 1)
        assertTrue(result.chargingEtaStateDiagnosticDetail.orEmpty().contains("eta_reason=resumed"))
        result = poll(restarted, calculated, 20, 70.0)
        val afterResume = result.events.single { it.type == TelegramEventType.CHARGING_PROGRESS }
        assertEquals(sessionId, result.state.chargingSessionId)
        assertEquals("$sessionId:progress:70", afterResume.dedupeKey)
        assertEquals("—", afterResume.variables["charge_time_to_full"])

        val inactiveAfterRestart = TelegramEventEngine(
            TelegramEventState.fromJson(calculatedResult.state.toJson())
        )
        poll(inactiveAfterRestart, calculated, 16, 65.0)
        result = poll(inactiveAfterRestart, calculated, 17, 65.0, bmsState = 2, currentAmps = 0.0)
        assertEquals(sessionId, result.state.chargingSessionId)
        assertTrue(result.chargingEtaStateDiagnosticDetail.orEmpty().contains("eta_reason=inactive"))
        result = poll(inactiveAfterRestart, calculated, 18, 65.0, bmsState = 2, currentAmps = 0.0)
        assertNull(result.chargingEtaStateDiagnosticDetail)
    }

    private fun poll(
        engine: TelegramEventEngine,
        config: TelegramEventConfig,
        sequence: Long,
        soc: Double,
        origin: PollOrigin = PollOrigin.LIVE,
        chargeType: Int = 2,
        gunType: Int = 2,
        bmsState: Int = 1,
        currentAmps: Double = -50.0,
        nowOffsetMs: Long = 0L,
        qualified: Boolean = false,
        onlyKeys: Set<String>? = null,
        invalidVoltage: Boolean = false,
        oemMinutes: Int = 0,
        continuityUpdates: Map<String, BusinessInputContinuity> = emptyMap()
    ): TelegramEventResult {
        val elapsedMs = sequence * SAMPLE_INTERVAL_MS
        val source = PollSampleSource(
            identity = "eta-runtime:$sequence",
            bootId = BOOT_ID,
            capturedElapsedMs = elapsedMs,
            generatorId = "eta-runtime",
            sequence = sequence
        )
        val readings = listOf(
            PollReading("statistic_1014_1145045040_5", soc.toInt().toString()),
            floatReading("power_battery_remain_electricity", 20.0),
            PollReading("charging_charge_battery_volt", if (invalidVoltage) null else "400"),
            floatReading("charging_charge_current", currentAmps),
            PollReading("charging_1009_876609586_5", gunType.toString(), gunType.toString()),
            PollReading("charging_1009_876609592_5", chargeType.toString(), chargeType.toString()),
            PollReading("charging_1009_876609560_5", bmsState.toString(), bmsState.toString()),
            PollReading("charging_1009_1146095640_5", "0", "0"),
            PollReading("charging_1009_1146095648_5", oemMinutes.toString(), oemMinutes.toString())
        ).filter { onlyKeys == null || it.rawKey in onlyKeys }.map { reading ->
            if (!qualified) reading else reading.copy(getLineage = DirectGetLineage(
                BOOT_ID, "eta-helper", 1, 1L, "eta-read:$sequence:${reading.rawKey}", sequence,
                WALL_BASE + elapsedMs, elapsedMs, WALL_BASE + elapsedMs, elapsedMs, -1L, -1L, false
            ))
        }
        val wallMs = WALL_BASE + elapsedMs
        return engine.onSourcePoll(
            pollId = sequence,
            timestamp = Instant.ofEpochMilli(wallMs).toString(),
            source = source,
            readings = readings,
            origin = origin,
            currentBootId = BOOT_ID,
            config = config,
            nowMs = wallMs,
            normalizer = VehicleStateNormalizer(),
            nowElapsedMs = elapsedMs + nowOffsetMs,
            continuityUpdates = continuityUpdates
        )
    }

    private fun floatReading(key: String, value: Double) = PollReading(
        rawKey = key,
        rawValue = value.toFloat().toRawBits().toString(),
        descValue = value.toString()
    )

    private fun config(
        acSelection: ChargingEtaSelection = ChargingEtaSelection.CALCULATED,
        dcSelection: ChargingEtaSelection = ChargingEtaSelection.CALCULATED
    ) = TelegramEventConfig(
        enabledEvents = setOf(TelegramEventType.CHARGING_PROGRESS),
        chargeStepPercent = 5,
        lowVoltageThreshold = 12.0,
        unavailableDelayMs = 60_000L,
        tripEndDelayMs = 30_000L,
        language = TelegramTemplateLanguage.EN,
        acEtaSelection = acSelection,
        dcEtaSelection = dcSelection
    )

    companion object {
        private const val BOOT_ID = "eta-runtime-boot"
        private const val WALL_BASE = 1_797_000_000_000L
        private const val SAMPLE_INTERVAL_MS = 5_000L
    }
}
