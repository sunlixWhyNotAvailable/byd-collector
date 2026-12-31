package com.bydcollector.collector.service

import com.bydcollector.collector.data.normalized.AuxVoltageSource

import com.bydcollector.collector.data.normalized.NormalizedFieldCatalog

import com.bydcollector.collector.data.energy.EnergySnapshot
import com.bydcollector.collector.data.energy.RemainingRangeResolver
import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.input.BusinessInputContinuity
import com.bydcollector.collector.data.normalized.NormalizedObservation
import com.bydcollector.collector.data.normalized.NormalizedQuality
import com.bydcollector.collector.data.normalized.NormalizedSourceKind
import com.bydcollector.collector.data.normalized.NormalizedSourceOrder
import com.bydcollector.collector.data.normalized.NormalizedSourceOrdering
import com.bydcollector.collector.data.normalized.NormalizedSourceStamp
import com.bydcollector.collector.data.normalized.compatibleContributor
import com.bydcollector.collector.data.normalized.VehicleStateNormalizer
import com.bydcollector.collector.data.normalized.normalizedPollSourceStamp
import com.bydcollector.collector.data.polling.PollOrigin
import com.bydcollector.collector.data.polling.PollSampleSource
import com.bydcollector.collector.data.trips.TripTime
import com.bydcollector.collector.data.trips.TripMetrics
import com.bydcollector.collector.data.trips.TripSession
import com.bydcollector.collector.diagnostics.diagnosticSha256
import com.bydcollector.collector.telegram.ChargingEtaCalculator
import com.bydcollector.collector.telegram.ChargingEtaInput
import com.bydcollector.collector.telegram.ChargingEtaResult
import com.bydcollector.collector.telegram.ChargingEtaSelection
import com.bydcollector.collector.telegram.ChargingEtaSessionId
import com.bydcollector.collector.telegram.ChargingType
import com.bydcollector.collector.telegram.DcChargingProfile
import com.bydcollector.collector.telegram.TelegramEventType
import com.bydcollector.collector.telegram.TelegramNavigatorMask
import com.bydcollector.collector.telegram.TelegramTemplateLanguage
import com.bydcollector.collector.telegram.formatTelegramChargeType
import com.bydcollector.collector.telegram.resolveTelegramChargingType
import org.json.JSONObject
import java.util.UUID
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt

data class TelegramEventConfig(
    val enabledEvents: Set<TelegramEventType>,
    val chargeStepPercent: Int,
    val lowVoltageThreshold: Double,
    val unavailableDelayMs: Long,
    val tripEndDelayMs: Long,
    val sendLocation: Boolean = false,
    val language: TelegramTemplateLanguage = TelegramTemplateLanguage.UK,
    val navigatorMask: Int = TelegramNavigatorMask.NONE,
    val acEtaSelection: ChargingEtaSelection = ChargingEtaSelection.CALCULATED,
    val dcEtaSelection: ChargingEtaSelection = ChargingEtaSelection.CALCULATED,
    val commandReportsEnabled: Boolean = false,
    val auxVoltageSource: AuxVoltageSource = AuxVoltageSource.BATTERY
)

data class TelegramLocationSnapshot(
    val latitude: Double,
    val longitude: Double,
    val capturedAt: String,
    val ageSeconds: Long,
    val osmUrl: String,
    val googleUrl: String,
    val appleUrl: String,
    val wazeUrl: String = ""
)

data class TelegramPowerOffSnapshot(
    val odometerKm: Double? = null,
    val soc: Double? = null,
    val tripEnergyKwh: Double? = null,
    val energySnapshot: EnergySnapshot? = null,
    val session: com.bydcollector.collector.data.trips.TripSession? = null,
    val completionIdentity: String? = null
)

data class TelegramDetectedEvent(
    val type: TelegramEventType,
    val dedupeKey: String,
    val variables: Map<String, String>,
    val textSuffix: String? = null,
    val omitCurrent: Boolean = false,
    val locationOnly: Boolean = false,
    val waitsForSummaryKey: String? = null,
    val occurredAtMs: Long? = null,
    val sourceIdentityHash: String? = null,
    val chargingEtaDiagnosticDetail: String? = null,
    val tripEnergyEvidence: JSONObject? = null
)

data class TelegramEventResult(
    val state: TelegramEventState,
    val events: List<TelegramDetectedEvent>,
    val shouldPersist: Boolean,
    val nextWakeAtMs: Long?,
    val locationEligibilityReason: String? = null,
    val sourceOrderStats: TelegramSourceOrderStats? = null,
    val detectorDecisions: List<TelegramDetectorDecision> = emptyList(),
    val chargingEtaStateDiagnosticDetail: String? = null
)

data class TelegramDetectorDecision(
    val detector: String,
    val sourceIdentityHash: String,
    val sourceAtMs: Long,
    val decisionAtMs: Long,
    val candidate: String,
    val confirmed: String,
    val reason: String
)

data class TelegramEventState(
    val initialized: Boolean = false,
    val charging: String? = null,
    val chargingCandidate: String? = null,
    val chargingCandidateCount: Int = 0,
    val chargingActive: Boolean? = null,
    val chargingEvidenceKnown: Boolean = false,
    val chargingActiveCandidate: Boolean? = null,
    val chargingActiveCandidateCount: Int = 0,
    val chargingActiveCandidateSource: String? = null,
    val chargingEvidenceSource: String? = null,
    val bmsFinishHighPowerConflictActive: Boolean = false,
    val chargingLowPowerSinceMs: Long? = null,
    val chargeGunConnected: Boolean? = null,
    val chargeGunCandidate: Boolean? = null,
    val chargeGunCandidateCount: Int = 0,
    val gear: String? = null,
    val gearCandidate: String? = null,
    val gearCandidateCount: Int = 0,
    val awaitingInitialTripGear: Boolean = false,
    val chargingSessionId: String? = null,
    val chargingStartedAtMs: Long? = null,
    val chargingStartBoundary: NormalizedSourceStamp? = null,
    val chargingStartSoc: Double? = null,
    val chargingStartEnergyKwh: Double? = null,
    val chargingProgressBaselineSoc: Double? = null,
    val chargingProgressBaselineEnergyKwh: Double? = null,
    val chargingStepStartedAtMs: Long? = null,
    val chargingProgressCreatedInSession: Boolean = false,
    val lastProgressThreshold: Int? = null,
    val fullCandidateCount: Int = 0,
    val fullSent: Boolean = false,
    val lowVoltageSinceMs: Long? = null,
    val lowVoltageSent: Boolean = false,
    val lastCommandTripJson: String? = null,
    val lastSuccessfulPollAtMs: Long? = null,
    val telemetryExpectedSinceMs: Long? = null,
    val telemetryOutageSent: Boolean = false,
    val telemetryFailureSinceMs: Long? = null,
    val tripId: String? = null,
    val tripPowerSessionId: String? = null,
    val tripStartedAtMs: Long? = null,
    val tripDistance: TelegramTripDistance = TelegramTripDistance(),
    val tripStartSoc: Double? = null,
    val tripStartEnergyKwh: Double? = null,
    val tripParkedSinceMs: Long? = null,
    val tripEndedAtMs: Long? = null,
    val tripEndSoc: Double? = null,
    val tripEndEnergyKwh: Double? = null,
    val tripAccumulatedEnergyKwh: Double? = null,
    val powerEnergyPoint: TelegramEnergyPoint? = null,
    val powerSession: TelegramPowerSession? = null,
    val tripEndPowerSession: TelegramPowerSession? = null,
    val tripStartEnergyPoint: TelegramEnergyPoint? = null,
    val tripEndEnergyPoint: TelegramEnergyPoint? = null,
    val tripEndEnergyBoundary: NormalizedSourceStamp? = null,
    val pendingPowerOffLocationTripId: String? = null,
    val pendingPowerOffLocationPowerSessionId: String? = null,
    val pendingPowerOffLocationSummaryDelivered: Boolean = false,
    val bootStartSoc: Double? = null,
    val bootEndSoc: Double? = null,
    val bootTotalDistanceKm: Double = 0.0,
    val bootTotalDistanceComplete: Boolean = true,
    val bootTotalEnergyKwh: Double = 0.0,
    val bootTotalEnergyComplete: Boolean = true,
    val tripEnergyContinuous: Boolean = true,
    val bootTotalDurationMs: Long = 0L,
    val tripSummaryCreatedInPowerSession: Boolean = false,
    val bootTotalStartedAtMs: Long? = null,
    val bootTotalEndedAtMs: Long? = null,
    val lastTripEnergyCounterKwh: Double? = null,
    val lastPersistedAtMs: Long = 0L,
    val rawSourceInputs: Map<String, TelegramRawSourceCursor> = emptyMap(),
    val detectorTiming: TelegramDetectorTiming = TelegramDetectorTiming(),
    val recoveryBaselines: Set<String> = emptySet(),
    val initialSeedRecoveryVersion: Int = 3,
    val confirmedChargingObservedAtMs: Long? = null
) {
    val tripStartOdometerKm: Double? get() = tripDistance.start?.km
    val tripEndOdometerKm: Double? get() = tripDistance.end?.km

    fun hasDeferredStorageWork(): Boolean {
        return powerSession != null || tripId != null ||
            tripParkedSinceMs != null ||
            tripEndedAtMs != null ||
            pendingPowerOffLocationTripId != null ||
            chargingSessionId != null ||
            chargingActive == true ||
            chargingLowPowerSinceMs != null ||
            (chargingActiveCandidate != null && chargingActiveCandidateCount > 0) ||
            bmsFinishHighPowerConflictActive ||
            (chargeGunCandidate != null && chargeGunCandidateCount > 0) ||
            (gearCandidate != null && gearCandidateCount > 0) ||
            awaitingInitialTripGear ||
            fullCandidateCount > 0 ||
            fullSent ||
            lowVoltageSinceMs != null ||
            lowVoltageSent ||
            telemetryFailureSinceMs != null ||
            telemetryOutageSent ||
            powerEnergyPoint != null ||
            tripStartEnergyPoint != null ||
            tripEndEnergyPoint != null ||
            bootStartSoc != null ||
            bootEndSoc != null ||
            bootTotalDistanceKm > 0.0 ||
            bootTotalEnergyKwh > 0.0 ||
            bootTotalDurationMs > 0L ||
            tripSummaryCreatedInPowerSession ||
            bootTotalStartedAtMs != null ||
            bootTotalEndedAtMs != null ||
            rawSourceInputs.isNotEmpty()
    }

    fun toJson(): String = JSONObject().apply {
        put("recoveryBaselines", org.json.JSONArray(recoveryBaselines.toList()))
        put("detectorTiming", detectorTiming.toJson())
        put("initialized", initialized)
        putNullable("charging", charging)
        putNullable("chargingCandidate", chargingCandidate)
        put("chargingCandidateCount", chargingCandidateCount)
        putNullable("chargingActive", chargingActive)
        put("chargingEvidenceKnown", chargingEvidenceKnown)
        putNullable("confirmedChargingObservedAtMs", confirmedChargingObservedAtMs)
        putNullable("chargingActiveCandidate", chargingActiveCandidate)
        put("chargingActiveCandidateCount", chargingActiveCandidateCount)
        putNullable("chargingActiveCandidateSource", chargingActiveCandidateSource)
        putNullable("chargingEvidenceSource", chargingEvidenceSource)
        put("bmsFinishHighPowerConflictActive", bmsFinishHighPowerConflictActive)
        putNullable("chargingLowPowerSinceMs", chargingLowPowerSinceMs)
        putNullable("chargeGunConnected", chargeGunConnected)
        putNullable("chargeGunCandidate", chargeGunCandidate)
        put("chargeGunCandidateCount", chargeGunCandidateCount)
        putNullable("gear", gear)
        putNullable("gearCandidate", gearCandidate)
        put("gearCandidateCount", gearCandidateCount)
        put("awaitingInitialTripGear", awaitingInitialTripGear)
        putNullable("chargingSessionId", chargingSessionId)
        putNullable("chargingStartedAtMs", chargingStartedAtMs)
        chargingStartBoundary?.let { put("chargingStartBoundary", it.toJson()) }
        putNullable("chargingStartSoc", chargingStartSoc)
        putNullable("chargingStartEnergyKwh", chargingStartEnergyKwh)
        putNullable("chargingProgressBaselineSoc", chargingProgressBaselineSoc)
        putNullable("chargingProgressBaselineEnergyKwh", chargingProgressBaselineEnergyKwh)
        putNullable("chargingStepStartedAtMs", chargingStepStartedAtMs)
        put("chargingProgressCreatedInSession", chargingProgressCreatedInSession)
        putNullable("lastProgressThreshold", lastProgressThreshold)
        put("fullCandidateCount", fullCandidateCount)
        put("fullSent", fullSent)
        putNullable("lowVoltageSinceMs", lowVoltageSinceMs)
        put("lowVoltageSent", lowVoltageSent)
        putNullable("lastCommandTripJson", lastCommandTripJson)
        putNullable("lastSuccessfulPollAtMs", lastSuccessfulPollAtMs)
        putNullable("telemetryExpectedSinceMs", telemetryExpectedSinceMs)
        put("telemetryOutageSent", telemetryOutageSent)
        putNullable("telemetryFailureSinceMs", telemetryFailureSinceMs)
        putNullable("tripId", tripId)
        putNullable("tripPowerSessionId", tripPowerSessionId)
        putNullable("tripStartedAtMs", tripStartedAtMs)
        putNullable("tripStartOdometerKm", tripStartOdometerKm)
        put("tripDistance", tripDistance.toJson())
        putNullable("tripStartSoc", tripStartSoc)
        putNullable("tripStartEnergyKwh", tripStartEnergyKwh)
        putNullable("tripParkedSinceMs", tripParkedSinceMs)
        putNullable("tripEndedAtMs", tripEndedAtMs)
        putNullable("tripEndOdometerKm", tripEndOdometerKm)
        putNullable("tripEndSoc", tripEndSoc)
        putNullable("tripEndEnergyKwh", tripEndEnergyKwh)
        putNullable("tripAccumulatedEnergyKwh", tripAccumulatedEnergyKwh)
        putNullable("powerEnergyPoint", powerEnergyPoint?.toJson())
        putNullable("powerSession", powerSession?.toJson())
        putNullable("tripEndPowerSession", tripEndPowerSession?.toJson())
        putNullable("tripStartEnergyPoint", tripStartEnergyPoint?.toJson())
        putNullable("tripEndEnergyPoint", tripEndEnergyPoint?.toJson())
        putNullable("tripEndEnergyBoundary", tripEndEnergyBoundary?.toJson())
        putNullable("pendingPowerOffLocationTripId", pendingPowerOffLocationTripId)
        putNullable("pendingPowerOffLocationPowerSessionId", pendingPowerOffLocationPowerSessionId)
        put("pendingPowerOffLocationSummaryDelivered", pendingPowerOffLocationSummaryDelivered)
        putNullable("bootStartSoc", bootStartSoc)
        putNullable("bootEndSoc", bootEndSoc)
        put("bootTotalDistanceKm", bootTotalDistanceKm)
        put("bootTotalDistanceComplete", bootTotalDistanceComplete)
        put("bootTotalEnergyKwh", bootTotalEnergyKwh)
        put("bootTotalEnergyComplete", bootTotalEnergyComplete)
        put("tripEnergyContinuous", tripEnergyContinuous)
        put("bootTotalDurationMs", bootTotalDurationMs)
        put("tripSummaryCreatedInPowerSession", tripSummaryCreatedInPowerSession)
        putNullable("bootTotalStartedAtMs", bootTotalStartedAtMs)
        putNullable("bootTotalEndedAtMs", bootTotalEndedAtMs)
        putNullable("lastTripEnergyCounterKwh", lastTripEnergyCounterKwh)
        put("lastPersistedAtMs", lastPersistedAtMs)
        put("rawSourceInputs", TelegramOrderedInput.encodeCursors(rawSourceInputs))
        put("initialSeedRecoveryVersion", initialSeedRecoveryVersion)
    }.toString()

    companion object {
        fun fromJson(value: String?): TelegramEventState {
            if (value == null) return TelegramEventState()
            require(value.isNotBlank()) { "Blank Telegram detector state" }
            return parseJson(JSONObject(value))
        }

        fun fromJsonOrNull(value: String?): TelegramEventState? {
            return runCatching { fromJson(value) }.getOrNull()
        }

        /** Called only after the original bytes and exception have been retained by the store. */
        fun recoverJson(value: String): TelegramEventState {
            val json = try { JSONObject(value) } catch (_: org.json.JSONException) {
                return TelegramEventState(initialized = true, recoveryBaselines = setOf("full", "low_12v"))
            }
            // A damaged timing section must not erase delivery/trip/charging identities.
            val reportedPower = json.optJSONObject("detectorTiming")?.opt("reported_power") as? String
            json.remove("detectorTiming")
            json.remove("recoveryBaselines")
            return parseJson(json).copy(
                chargeGunCandidate = null, chargeGunCandidateCount = 0,
                chargingActiveCandidate = null, chargingActiveCandidateCount = 0,
                chargingActiveCandidateSource = null, chargingLowPowerSinceMs = null,
                gearCandidate = null, gearCandidateCount = 0, fullCandidateCount = 0,
                lowVoltageSinceMs = null,
                detectorTiming = TelegramDetectorTiming(reportedPowerSessionId = reportedPower)
            )
        }

        private fun parseJson(json: JSONObject): TelegramEventState {
            require(json.isNull("detectorTiming") || json.get("detectorTiming") is JSONObject) {
                "Invalid Telegram detector timing type"
            }
            val baselines = json.optJSONArray("recoveryBaselines")
            val baselineKeys = buildSet {
                if (baselines != null) for (index in 0 until baselines.length()) {
                    val key = baselines.getString(index)
                    require(key in setOf("full", "low_12v")) { "Unknown Telegram recovery baseline: $key" }
                    add(key)
                }
            }
            val chargeStart = json.optLongOrNull("chargingStartedAtMs")
            val stepStart = json.optLongOrNull("chargingStepStartedAtMs")
                ?: json.optLongOrNull("chargingProgressStartedAtMs") ?: chargeStart
            return TelegramEventState(
                    initialized = json.optBoolean("initialized", false),
                    //legacy semantic charging fields are accepted but intentionally discarded
                    charging = null,
                    chargingCandidate = null,
                    chargingCandidateCount = 0,
                    chargingActive = json.optBooleanOrNull("chargingActive"),
                    chargingEvidenceKnown = json.optBoolean("chargingEvidenceKnown", false),
                    confirmedChargingObservedAtMs = json.optLongOrNull("confirmedChargingObservedAtMs"),
                    chargingActiveCandidate = json.optBooleanOrNull("chargingActiveCandidate"),
                    chargingActiveCandidateCount = json.optInt("chargingActiveCandidateCount"),
                    chargingActiveCandidateSource = json.optStringOrNull("chargingActiveCandidateSource"),
                    chargingEvidenceSource = json.optStringOrNull("chargingEvidenceSource"),
                    bmsFinishHighPowerConflictActive =
                        json.optBoolean("bmsFinishHighPowerConflictActive", false),
                    chargingLowPowerSinceMs = json.optLongOrNull("chargingLowPowerSinceMs"),
                    chargeGunConnected = json.optBooleanOrNull("chargeGunConnected"),
                    chargeGunCandidate = json.optBooleanOrNull("chargeGunCandidate"),
                    chargeGunCandidateCount = json.optInt("chargeGunCandidateCount"),
                    gear = json.optStringOrNull("gear"),
                    gearCandidate = json.optStringOrNull("gearCandidate"),
                    gearCandidateCount = json.optInt("gearCandidateCount"),
                    awaitingInitialTripGear = json.optBoolean("awaitingInitialTripGear", false),
                    chargingSessionId = json.optStringOrNull("chargingSessionId"),
                    chargingStartedAtMs = chargeStart,
                    chargingStartBoundary = json.optJSONObject("chargingStartBoundary")?.let(TelegramRawSourceCursor::stampFromJson),
                    chargingStartSoc = json.optDoubleOrNull("chargingStartSoc"),
                    chargingStartEnergyKwh = json.optDoubleOrNull("chargingStartEnergyKwh"),
                    chargingProgressBaselineSoc = json.optDoubleOrNull("chargingProgressBaselineSoc"),
                    chargingProgressBaselineEnergyKwh = json.optDoubleOrNull("chargingProgressBaselineEnergyKwh"),
                    chargingStepStartedAtMs = stepStart,
                    // Pre-upgrade sessions only recorded whether the step baseline had advanced.
                    chargingProgressCreatedInSession = json.optBoolean("chargingProgressCreatedInSession",
                        chargeStart != null && stepStart != null && stepStart > chargeStart),
                    lastProgressThreshold = json.optIntOrNull("lastProgressThreshold"),
                    fullCandidateCount = json.optInt("fullCandidateCount"),
                    fullSent = json.optBoolean("fullSent"),
                    lowVoltageSinceMs = json.optLongOrNull("lowVoltageSinceMs"),
                    lowVoltageSent = json.optBoolean("lowVoltageSent"),
                    lastCommandTripJson = json.optStringOrNull("lastCommandTripJson"),
                    lastSuccessfulPollAtMs = json.optLongOrNull("lastSuccessfulPollAtMs"),
                    telemetryExpectedSinceMs = json.optLongOrNull("telemetryExpectedSinceMs"),
                    telemetryOutageSent = json.optBoolean("telemetryOutageSent"),
                    telemetryFailureSinceMs = json.optLongOrNull("telemetryFailureSinceMs"),
                    tripId = json.optStringOrNull("tripId"),
                    tripPowerSessionId = json.optStringOrNull("tripPowerSessionId"),
                    tripStartedAtMs = json.optLongOrNull("tripStartedAtMs"),
                    tripDistance = json.optJSONObject("tripDistance")?.let(TelegramTripDistance::fromJson)
                        ?: TelegramTripDistance.legacy(json.optDoubleOrNull("tripStartOdometerKm"),
                            json.optDoubleOrNull("tripEndOdometerKm"), json.optLongOrNull("tripStartedAtMs"),
                            json.optLongOrNull("tripEndedAtMs")),
                    tripStartSoc = json.optDoubleOrNull("tripStartSoc"),
                    tripStartEnergyKwh = json.optDoubleOrNull("tripStartEnergyKwh"),
                    tripParkedSinceMs = json.optLongOrNull("tripParkedSinceMs"),
                    tripEndedAtMs = json.optLongOrNull("tripEndedAtMs"),
                    tripEndSoc = json.optDoubleOrNull("tripEndSoc"),
                    tripEndEnergyKwh = json.optDoubleOrNull("tripEndEnergyKwh"),
                    tripAccumulatedEnergyKwh = json.optDoubleOrNull("tripAccumulatedEnergyKwh")
                        ?.takeIf { it.isFinite() && it >= 0.0 },
                    powerEnergyPoint = TelegramEnergyPoint.fromJsonOrNull(json.optJSONObject("powerEnergyPoint")),
                    powerSession = json.optJSONObject("powerSession")?.let(TelegramPowerSession::fromJson),
                    tripEndPowerSession = json.optJSONObject("tripEndPowerSession")?.let(TelegramPowerSession::fromJson),
                    tripStartEnergyPoint = TelegramEnergyPoint.fromJsonOrNull(json.optJSONObject("tripStartEnergyPoint")),
                    tripEndEnergyPoint = TelegramEnergyPoint.fromJsonOrNull(json.optJSONObject("tripEndEnergyPoint")),
                    tripEndEnergyBoundary = json.optJSONObject("tripEndEnergyBoundary")?.let(TelegramRawSourceCursor::stampFromJson),
                    pendingPowerOffLocationTripId = json.optStringOrNull("pendingPowerOffLocationTripId"),
                    pendingPowerOffLocationPowerSessionId =
                        json.optStringOrNull("pendingPowerOffLocationPowerSessionId"),
                    pendingPowerOffLocationSummaryDelivered =
                        json.optBoolean("pendingPowerOffLocationSummaryDelivered", false),
                    bootStartSoc = json.optDoubleOrNull("bootStartSoc"),
                    bootEndSoc = json.optDoubleOrNull("bootEndSoc"),
                    bootTotalDistanceKm = json.optDoubleOrNull("bootTotalDistanceKm")
                        ?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                    bootTotalDistanceComplete = if (json.has("bootTotalDistanceComplete"))
                        json.getBoolean("bootTotalDistanceComplete") else
                        json.optLong("bootTotalDurationMs", 0L) == 0L &&
                            json.optDouble("bootTotalDistanceKm", 0.0) == 0.0 &&
                            !json.optBoolean("tripSummaryCreatedInPowerSession", false),
                    bootTotalEnergyKwh = json.optDoubleOrNull("bootTotalEnergyKwh")
                        ?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0,
                    bootTotalEnergyComplete = json.optBoolean("bootTotalEnergyComplete",
                        json.optLong("bootTotalDurationMs", 0L) == 0L && json.optDouble("bootTotalEnergyKwh", 0.0) == 0.0 &&
                            !json.optBoolean("tripSummaryCreatedInPowerSession", false)),
                    tripEnergyContinuous = json.optBoolean("tripEnergyContinuous", json.optStringOrNull("tripId") == null),
                    bootTotalDurationMs = (json.optLongOrNull("bootTotalDurationMs") ?: 0L).coerceAtLeast(0L),
                    tripSummaryCreatedInPowerSession = if (json.has("tripSummaryCreatedInPowerSession")) {
                        json.optBoolean("tripSummaryCreatedInPowerSession", false)
                    } else {
                        json.optStringOrNull("pendingPowerOffLocationTripId") != null
                    },
                    bootTotalStartedAtMs = json.optLongOrNull("bootTotalStartedAtMs"),
                    bootTotalEndedAtMs = json.optLongOrNull("bootTotalEndedAtMs"),
                    lastTripEnergyCounterKwh = json.optDoubleOrNull("lastTripEnergyCounterKwh")
                        ?.takeIf { it.isFinite() && it >= 0.0 },
                    lastPersistedAtMs = json.optLong("lastPersistedAtMs"),
                    rawSourceInputs = TelegramOrderedInput.decodeCursors(json.optJSONArray("rawSourceInputs")),
                    detectorTiming = TelegramDetectorTiming.fromJson(json.optJSONObject("detectorTiming")),
                    recoveryBaselines = baselineKeys,
                    initialSeedRecoveryVersion = json.optInt("initialSeedRecoveryVersion", 0)
                )
        }
    }
}

class TelegramEventEngine(
    initialState: TelegramEventState = TelegramEventState(),
    private val ecMeanKwhPer100Km: () -> Double? = { null },
    private val retainedEnergyAtBoundary: (String, String, Long, Long) -> EnergySnapshot? = { _, _, _, _ -> null },
    private val measuredEnergyEdge: (String, String, Long, Long, Boolean) -> EnergySnapshot? = { _, _, _, _, _ -> null }
) {
    private var commandEta: ChargingEtaPresentation? = null
    private var chargingEtaCalculator = ChargingEtaCalculator()
    private var chargingEtaSession: ChargingEtaSessionId? = null
    private var chargingEtaType: ChargingType? = null
    private var chargingEtaPaused = false
    private var chargingEtaLastPowerElapsedMs: Long? = null

    private val recoverableFirstTripSoc = initialState.tripStartSoc
        ?.takeIf { initialState.tripId != null }
        ?.takeIf {
            initialState.bootTotalDistanceKm == 0.0 &&
                initialState.bootTotalEnergyKwh == 0.0 &&
                initialState.bootTotalDurationMs == 0L
        }
    var state: TelegramEventState = initialState.copy(
        charging = null,
        chargingCandidate = null,
        chargingCandidateCount = 0,
        bootStartSoc = validSoc(initialState.bootStartSoc) ?: validSoc(recoverableFirstTripSoc),
        bootEndSoc = validSoc(initialState.bootEndSoc)
            ?: validSoc(initialState.tripEndSoc)
            ?: validSoc(recoverableFirstTripSoc),
        detectorTiming = initialState.detectorTiming.let { timing ->
            val gun = timing.pending["gun"]
            // Old persisted disconnect candidates used 1s; extend from their original observation.
            if (initialState.chargeGunCandidate == false && gun != null && gun.durationMs == null) {
                timing.copy(pending = timing.pending + ("gun" to gun.copy(
                    elapsedMs = Math.addExact(gun.elapsedMs, CABLE_DISCONNECT_CONFIRM_MS - CONFIRMATION_MS),
                    durationMs = CABLE_DISCONNECT_CONFIRM_MS)))
            } else timing
        }
    )
        private set

    fun reset(): TelegramEventState {
        val previous = state
        state = TelegramEventState(
            bootStartSoc = previous.bootStartSoc, bootEndSoc = previous.bootEndSoc,
            bootTotalDistanceKm = previous.bootTotalDistanceKm,
            bootTotalDistanceComplete = previous.bootTotalDistanceComplete,
            bootTotalEnergyKwh = previous.bootTotalEnergyKwh,
            bootTotalEnergyComplete = previous.bootTotalEnergyComplete,
            bootTotalDurationMs = previous.bootTotalDurationMs,
            bootTotalStartedAtMs = previous.bootTotalStartedAtMs,
            bootTotalEndedAtMs = previous.bootTotalEndedAtMs,
            tripSummaryCreatedInPowerSession = previous.tripSummaryCreatedInPowerSession,
            powerEnergyPoint = previous.powerEnergyPoint,
            powerSession = previous.powerSession,
            pendingPowerOffLocationTripId = previous.pendingPowerOffLocationTripId,
            pendingPowerOffLocationPowerSessionId = previous.pendingPowerOffLocationPowerSessionId,
            pendingPowerOffLocationSummaryDelivered = previous.pendingPowerOffLocationSummaryDelivered,
            recoveryBaselines = previous.recoveryBaselines,
            initialSeedRecoveryVersion = previous.initialSeedRecoveryVersion,
            detectorTiming = TelegramDetectorTiming(
                reportedPowerSessionId = previous.detectorTiming.reportedPowerSessionId
                    ?: previous.pendingPowerOffLocationPowerSessionId)
        )
        clearChargingEtaHistory()
        return state
    }

    /** Binds a Trips power-session parent; persistence runs before assignment and may abort the bind. */
    fun bindTripPowerSession(
        legId: String,
        powerSessionId: String,
        persist: (TelegramEventState) -> Unit = {}
    ): TelegramEventState? {
        val normalizedLegId = legId.trim()
        val normalizedPowerSessionId = powerSessionId.trim()
        if (normalizedLegId.isEmpty() || normalizedPowerSessionId.isEmpty()) return null

        val next = when {
            state.tripId == normalizedLegId -> {
                if (!state.tripPowerSessionId.isNullOrBlank()) return null
                state.copy(tripPowerSessionId = normalizedPowerSessionId)
            }
            state.pendingPowerOffLocationTripId == normalizedLegId -> {
                if (!state.pendingPowerOffLocationPowerSessionId.isNullOrBlank()) return null
                state.copy(pendingPowerOffLocationPowerSessionId = normalizedPowerSessionId)
            }
            else -> return null
        }
        persist(next)
        state = next
        return next
    }

    /** Persists proof only after the matching delayed-P summary leaves the durable outbox. */
    fun markTripSummaryDelivered(dedupeKey: String, nowMs: Long): TelegramEventState? {
        val tripId = state.pendingPowerOffLocationTripId ?: return null
        if (dedupeKey != "$tripId:summary" || state.pendingPowerOffLocationSummaryDelivered) return null
        state = state.copy(
            pendingPowerOffLocationSummaryDelivered = true,
            lastPersistedAtMs = nowMs
        )
        return state
    }

    /** Finalizes a parked trip restored from durable state before fresh telemetry can replace it. */
    fun recoverPendingTrip(
        config: TelegramEventConfig,
        nowMs: Long,
        energySnapshot: EnergySnapshot? = null
    ): TelegramEventResult {
        val events = mutableListOf<TelegramDetectedEvent>()
        val original = state
        observeEnergySnapshot(energySnapshot, allowInactive = false)
        if (state.tripId != null && state.tripParkedSinceMs != null) {
            finalizePendingTrip(config, nowMs, events)
        }
        return persistedResult(events, nowMs, force = state != original || events.isNotEmpty(), config = config)
    }

    fun onSuccessfulPoll(
        observations: List<NormalizedObservation>,
        config: TelegramEventConfig,
        nowMs: Long,
        energySnapshot: EnergySnapshot? = null
    ): TelegramEventResult {
        val original = state
        advanceDetectorClock("normalized-input", nowMs, nowMs)
        return processSuccessfulPoll(
        observations = observations,
        config = config,
        nowMs = nowMs,
        energySnapshot = energySnapshot,
        freshness = null,
        origin = PollOrigin.LIVE,
        original = original
        )
    }

    fun onSourcePoll(
        pollId: Long,
        timestamp: String,
        source: PollSampleSource,
        readings: List<PollReading>,
        origin: PollOrigin,
        currentBootId: String,
        config: TelegramEventConfig,
        nowMs: Long,
        normalizer: VehicleStateNormalizer,
        energySnapshot: EnergySnapshot? = null,
        nowElapsedMs: Long = source.capturedElapsedMs,
        continuityUpdates: Map<String, BusinessInputContinuity> = emptyMap(),
        startedPowerSessionId: String? = null
    ): TelegramEventResult {
        val original = state
        val pollStamp = normalizedPollSourceStamp(source, timestamp)
        // Replay time advances only after decisions strictly before this input.
        // An input exactly at a deadline gets the first chance to cancel it.
        val priorEvents = mutableListOf<TelegramDetectedEvent>()
        while (state.detectorTiming.bootId == source.bootId) {
            val dueAt = state.detectorTiming.pending.values.minOfOrNull { it.elapsedMs }
                ?.takeIf { it < source.capturedElapsedMs } ?: break
            priorEvents += onDetectorTimer(config,
                pollStamp.wallMs - (source.capturedElapsedMs - dueAt), source.bootId, dueAt, normalizer,
                energySnapshot?.atBoundary(source.bootId, dueAt)).events
            check(state.detectorTiming.pending.values.none { it.elapsedMs <= dueAt }) {
                "Telegram detector did not settle elapsed deadline $dueAt"
            }
        }
        if (source.bootId == currentBootId || state.detectorTiming.bootId != currentBootId) {
            advanceDetectorClock(source.bootId, source.capturedElapsedMs, pollStamp.wallMs)
        }
        val sessionId = startedPowerSessionId ?: energySnapshot?.takeIf { it.active && state.powerSession == null }?.powerSessionId
        if (sessionId != null && state.powerSession?.id != sessionId) {
            val continuing = sessionId == (state.powerEnergyPoint?.powerSessionId ?: state.tripPowerSessionId)
            if (!continuing && startedPowerSessionId != null) {
                clearTrip()
                clearPowerSessionTotals()
                clearPendingPowerOffLocation()
                state = state.copy(gear = null)
            }
            val startedAt = energySnapshot?.takeIf { it.powerSessionId == sessionId }?.startedAt
                ?.let { TripTime.instant(it)?.toEpochMilli() } ?: pollStamp.wallMs
            // A restored wall time does not prove initial counter/SOC source coverage.
            val boundary = pollStamp.takeIf { startedAt == pollStamp.wallMs }
            state = state.copy(powerSession = TelegramPowerSession(sessionId, boundary, startedAt),
                bootTotalStartedAtMs = startedAt)
        }
        if (startedPowerSessionId == null && energySnapshot == null && readings.none { it.rawKey in TelegramOrderedInput.rawSourceKeys } &&
            continuityUpdates.keys.none { it in TelegramOrderedInput.rawSourceKeys } &&
            state.detectorTiming.pending.values.none { it.elapsedMs <= state.detectorTiming.evaluatedElapsedMs }) {
            // Speed-only input still advances ordered time, but has no Telegram values to normalize.
            return TelegramEventResult(state, priorEvents, state != original || priorEvents.isNotEmpty(), nextDetectorDeadlineAtMs())
        }
        val ordered = TelegramOrderedInput.merge(
            previous = state.rawSourceInputs,
            readings = readings,
            pollStamp = pollStamp,
            pollId = pollId,
            currentBootId = currentBootId,
            continuityUpdates = continuityUpdates
        )
        val currentSocStamp = ordered.sourceStamp("soc", freshOnly = false)
        val currentEnergyStamp = ordered.sourceStamp("battery_remaining_energy_kwh", freshOnly = false)
        val previousEnergyCursor = original.rawSourceInputs["power_battery_remain_electricity"]
            ?.takeIf {
                currentSocStamp != null && currentEnergyStamp?.elapsedMs?.let { it > currentSocStamp.elapsedMs } == true &&
                    it.stamp.bootId == currentBootId && it.stamp.elapsedMs <= currentSocStamp.elapsedMs
            }
        val previousEnergyObservation = previousEnergyCursor?.let { cursor ->
            normalizer.normalizeSparse(
                mapOf("power_battery_remain_electricity" to cursor.toInput("power_battery_remain_electricity")),
                setOf("power_battery_remain_electricity")
            ).firstOrNull { it.field.fieldKey == "battery_remaining_energy_kwh" }
        }
        // Reconstruct the current bounded telemetry view from accepted and cached cursors.
        // Freshness is gated separately below; this keeps evidence selection coherent on sparse polls.
        val observations = normalizer.normalizeSparse(ordered.inputs, ordered.inputs.keys)
            .filter { it.field.fieldKey != "battery_charge_power_kw" || ordered.hasCompatibleSources("battery_charge_power_kw") }
        state = state.copy(rawSourceInputs = ordered.cursors)
        val result = processSuccessfulPoll(
            observations = observations,
            config = config,
            nowMs = nowMs,
            energySnapshot = energySnapshot,
            freshness = ordered,
            origin = origin,
            original = original,
            etaCurrentBootId = currentBootId,
            etaCycleBootId = source.bootId,
            etaCycleElapsedMs = source.capturedElapsedMs,
            etaNowElapsedMs = nowElapsedMs,
            etaPreviousEnergyKwh = previousEnergyObservation?.value?.number,
            etaPreviousEnergyStamp = previousEnergyCursor?.stamp
        )
        return result.copy(
            events = priorEvents + result.events,
            shouldPersist = result.shouldPersist || priorEvents.isNotEmpty(),
            sourceOrderStats = ordered.stats,
            detectorDecisions = detectorDecisions(original, result.state, ordered, result.events, nowMs,
                config.auxVoltageSource.fieldKey)
        )
    }

    /** Called behind durable source input, never directly by the wall-clock sender tick. */
    fun onDetectorTimer(
        config: TelegramEventConfig,
        nowMs: Long,
        bootId: String,
        elapsedMs: Long,
        normalizer: VehicleStateNormalizer,
        energySnapshot: EnergySnapshot? = null
    ): TelegramEventResult {
        val priorEvents = mutableListOf<TelegramDetectedEvent>()
        while (state.detectorTiming.bootId == bootId) {
            val dueAt = state.detectorTiming.pending.values.minOfOrNull { it.elapsedMs }
                ?.takeIf { it < elapsedMs } ?: break
            priorEvents += evaluateDetectorTime(config, nowMs - (elapsedMs - dueAt), bootId, dueAt,
                normalizer, energySnapshot?.atBoundary(bootId, dueAt)).events
            check(state.detectorTiming.pending.values.none { it.elapsedMs <= dueAt }) {
                "Telegram detector did not settle elapsed deadline $dueAt"
            }
        }
        val result = evaluateDetectorTime(config, nowMs, bootId, elapsedMs, normalizer,
            energySnapshot?.atBoundary(bootId, elapsedMs))
        return result.copy(events = priorEvents + result.events,
            shouldPersist = result.shouldPersist || priorEvents.isNotEmpty())
    }

    private fun evaluateDetectorTime(config: TelegramEventConfig, nowMs: Long, bootId: String,
        elapsedMs: Long, normalizer: VehicleStateNormalizer, energySnapshot: EnergySnapshot?): TelegramEventResult {
        val original = state
        advanceDetectorClock(bootId, elapsedMs, nowMs)
        if (state.detectorTiming.pending["park"]?.elapsedMs?.let { it <= elapsedMs } == true &&
            energySnapshot == null && state.powerEnergyPoint?.let {
                it.sourceBootId != bootId || it.sourceElapsedMs != elapsedMs
            } == true
        ) state = state.copy(powerEnergyPoint = null)
        val stamp = NormalizedSourceStamp(NormalizedSourceKind.POLL,
            "telegram-timer:$bootId:$elapsedMs", bootId, null, null, nowMs, elapsedMs)
        val input = TelegramOrderedInput.merge(state.rawSourceInputs, emptyList(), stamp, 0L, bootId)
        return processSuccessfulPoll(
            observations = normalizer.normalizeSparse(input.inputs, input.inputs.keys),
            config = config, nowMs = nowMs, energySnapshot = energySnapshot?.atBoundary(bootId, elapsedMs), freshness = input,
            origin = PollOrigin.REPLAY, original = original, timerEvaluation = true
        )
    }

    private fun advanceDetectorClock(bootId: String, elapsedMs: Long, wallMs: Long) {
        val old = state.detectorTiming
        if (old.bootId != bootId) {
            state = state.copy(
                chargingEvidenceKnown = false,
                confirmedChargingObservedAtMs = null,
                chargeGunCandidate = null, chargeGunCandidateCount = 0,
                chargingActiveCandidate = null, chargingActiveCandidateCount = 0,
                chargingActiveCandidateSource = null, chargingLowPowerSinceMs = null,
                fullCandidateCount = 0, lowVoltageSinceMs = null,
                detectorTiming = old.copy(bootId = bootId, evaluatedElapsedMs = elapsedMs,
                    evaluatedWallMs = wallMs, pending = emptyMap(), pendingStopAtMs = null)
            )
        } else if (elapsedMs >= old.evaluatedElapsedMs) {
            state = state.copy(detectorTiming = old.copy(evaluatedElapsedMs = elapsedMs, evaluatedWallMs = wallMs))
        }
    }

    private fun deadline(key: String, delayMs: Long, observedAtMs: Long, sourceIdentity: String? = null): TelegramDetectorDeadline {
        state.detectorTiming.pending[key]?.let { return it }
        val timing = state.detectorTiming
        val value = TelegramDetectorDeadline(timing.evaluatedElapsedMs + delayMs, observedAtMs, sourceIdentity, delayMs)
        state = state.copy(detectorTiming = timing.copy(pending = timing.pending + (key to value)))
        return value
    }

    private fun cancelDeadline(vararg keys: String) {
        val timing = state.detectorTiming
        if (keys.any { it in timing.pending }) {
            state = state.copy(detectorTiming = timing.copy(pending = timing.pending - keys.toSet()))
        }
    }

    private fun due(value: TelegramDetectorDeadline): Boolean = state.detectorTiming.evaluatedElapsedMs >= value.elapsedMs

    private fun detectorDecisions(
        before: TelegramEventState,
        after: TelegramEventState,
        input: TelegramOrderedPollInput,
        events: List<TelegramDetectedEvent>,
        decisionAtMs: Long,
        voltageField: String
    ): List<TelegramDetectorDecision> = buildList {
        fun record(
            detector: String,
            fieldKey: String,
            fresh: Boolean,
            beforeCandidate: String,
            afterCandidate: String,
            beforeConfirmed: String,
            afterConfirmed: String
        ) {
            if (!fresh || beforeCandidate == afterCandidate && beforeConfirmed == afterConfirmed) return
            val stamp = input.sourceStamp(fieldKey, freshOnly = true) ?: return
            val sourceHash = diagnosticSha256(stamp.identity)
            val matchingEvent = events.firstOrNull { it.sourceIdentityHash == sourceHash }
            add(TelegramDetectorDecision(
                detector = detector,
                sourceIdentityHash = sourceHash,
                sourceAtMs = stamp.wallMs,
                decisionAtMs = decisionAtMs,
                candidate = afterCandidate,
                confirmed = afterConfirmed,
                reason = matchingEvent?.type?.key ?: if (afterCandidate.startsWith("null") || afterCandidate == "0") "candidate_reset" else "candidate_updated"
            ))
        }
        record(
            "charge_gun", "charge_gun_connected_raw", input.hasFresh("charge_gun_connected_raw"),
            "${before.chargeGunCandidate}:${before.chargeGunCandidateCount}",
            "${after.chargeGunCandidate}:${after.chargeGunCandidateCount}",
            before.chargeGunConnected.toString(), after.chargeGunConnected.toString()
        )
        record(
            "gear", "gear_auto_mode_raw", input.hasFresh("gear_auto_mode_raw"),
            "${before.gearCandidate}:${before.gearCandidateCount}",
            "${after.gearCandidate}:${after.gearCandidateCount}",
            before.gear.orEmpty(), after.gear.orEmpty()
        )
        val chargingStamp = when (after.chargingEvidenceSource ?: before.chargingEvidenceSource) {
            ChargingEvidenceSource.PRIMARY_DISCONNECTED.key -> input.latestFreshStamp("charge_gun_connected_raw")
            ChargingEvidenceSource.BMS_CHARGING.key -> input.latestFreshStamp(
                "charge_gun_connected_raw", "charging_battery_device_state"
            )
            ChargingEvidenceSource.BMS_FINISHED.key -> input.latestFreshStamp(
                "charging_battery_device_state", "battery_charge_power_kw"
            )
            ChargingEvidenceSource.PRIMARY_POWER.key,
            ChargingEvidenceSource.PRIMARY_LOW_POWER.key -> input.latestFreshStamp("battery_charge_power_kw")
            ChargingEvidenceSource.UNKNOWN.key -> input.latestFreshStamp(
                "charge_gun_connected_raw", "charging_battery_device_state", "battery_charge_power_kw"
            )
            else -> null
        }
        if (chargingStamp != null &&
            (before.chargingActive != after.chargingActive ||
                before.chargingActiveCandidate != after.chargingActiveCandidate ||
                before.chargingActiveCandidateCount != after.chargingActiveCandidateCount)
        ) {
            val sourceHash = diagnosticSha256(chargingStamp.identity)
            val matchingEvent = events.firstOrNull { it.sourceIdentityHash == sourceHash }
            add(TelegramDetectorDecision(
                detector = "charging_evidence",
                sourceIdentityHash = sourceHash,
                sourceAtMs = chargingStamp.wallMs,
                decisionAtMs = decisionAtMs,
                candidate = "${after.chargingActiveCandidate}:${after.chargingActiveCandidateCount}:${after.chargingActiveCandidateSource ?: "unknown"}",
                confirmed = after.chargingActive.toString(),
                reason = matchingEvent?.type?.key ?: if (after.chargingActiveCandidate == null) "candidate_reset" else "candidate_updated"
            ))
        }
        record(
            "charging_progress", "soc", input.hasFresh("soc"),
            before.fullCandidateCount.toString(), after.fullCandidateCount.toString(),
            before.fullSent.toString(), after.fullSent.toString()
        )
        record(
            "low_12v", voltageField, input.hasFresh(voltageField),
            "${before.lowVoltageSinceMs}:${before.lowVoltageSent}",
            "${after.lowVoltageSinceMs}:${after.lowVoltageSent}",
            before.lowVoltageSent.toString(), after.lowVoltageSent.toString()
        )
    }

    private fun processSuccessfulPoll(
        observations: List<NormalizedObservation>,
        config: TelegramEventConfig,
        nowMs: Long,
        energySnapshot: EnergySnapshot?,
        freshness: TelegramOrderedPollInput?,
        origin: PollOrigin,
        original: TelegramEventState,
        etaCurrentBootId: String? = null,
        etaCycleBootId: String? = null,
        etaCycleElapsedMs: Long? = null,
        etaNowElapsedMs: Long? = null,
        etaPreviousEnergyKwh: Double? = null,
        etaPreviousEnergyStamp: NormalizedSourceStamp? = null,
        timerEvaluation: Boolean = false
    ): TelegramEventResult {
        val values = observations.asSequence()
            .filter { it.quality == NormalizedQuality.OK }
            .associateBy { it.field.fieldKey }
        fun currentBootNumber(fieldKey: String): Double? = values.number(fieldKey)
            .takeIf { freshness == null || freshness.hasCurrentBoot(fieldKey) }
        val soc = currentBootNumber("soc")
        val remainingEnergy = currentBootNumber("battery_remaining_energy_kwh")
        val batteryChargePower = currentBootNumber("battery_charge_power_kw")
        val voltageField = config.auxVoltageSource.fieldKey
        val auxVoltage = currentBootNumber(voltageField)
        val odometer = currentBootNumber("odometer_km")
        val tripEnergy = currentBootNumber("trip_energy_kwh")
        val range = RemainingRangeResolver.resolve(
            ecMeanKwhPer100Km = runCatching(ecMeanKwhPer100Km).getOrNull(),
            cumulativeEnergyKwh = currentBootNumber("cumulative_energy_kwh"),
            odometerKm = currentBootNumber("odometer_km"),
            remainingEnergyKwh = currentBootNumber("battery_remaining_energy_kwh"),
            oemRangeKm = currentBootNumber("remaining_range_km")
        ).rangeKm
        val rawGun = values.bool("charge_gun_connected_raw")
        val bmsState = values.text("charging_battery_device_state")
        val resolvedChargeType = resolveTelegramChargingType(
            values.text("charging_type").takeIf {
                freshness == null || freshness.hasCurrentBoot("charging_type")
            },
            values.text("charging_gun_type").takeIf {
                freshness == null || freshness.hasCurrentBoot("charging_gun_type")
            }
        )
        val paused = bmsState == "charging_pause" &&
            (freshness == null || freshness.hasCurrentBoot("charging_battery_device_state"))
        val rawGear = values.text("gear_auto_mode_raw")
        val events = mutableListOf<TelegramDetectedEvent>()
        val currentEnergyPoint = observeEnergySnapshot(energySnapshot, allowInactive = false)
        val tripEnergyFresh = freshness == null || NormalizedFieldCatalog.tripEnergy.sourceKeys.any {
            it in freshness.acceptedSourceKeys
        }
        val socFresh = freshness?.hasAccepted("soc") ?: true
        val gunFresh = freshness?.hasAccepted("charge_gun_connected_raw") ?: true
        val gearFresh = freshness?.hasAccepted("gear_auto_mode_raw") ?: true
        val bmsFresh = freshness?.hasAccepted("charging_battery_device_state") ?: true
        val powerRawFresh = freshness?.hasAccepted("battery_charge_power_kw") ?: true
        val voltageFresh = freshness?.hasAccepted(voltageField) ?: true
        fun usable(key: String): Boolean = freshness == null || freshness.hasValid(key, state.detectorTiming.bootId)
        if ("full" in state.recoveryBaselines && socFresh && soc != null && usable("soc")) {
            state = state.copy(fullSent = soc >= FULL_SOC_THRESHOLD,
                recoveryBaselines = state.recoveryBaselines - "full")
        }
        if ("low_12v" in state.recoveryBaselines && voltageFresh && auxVoltage != null && usable(voltageField)) {
            state = state.copy(lowVoltageSent = auxVoltage < config.lowVoltageThreshold,
                recoveryBaselines = state.recoveryBaselines - "low_12v")
        }
        if (!usable("charge_gun_connected_raw") || rawGun == null) {
            cancelDeadline("gun")
            state = state.copy(chargeGunCandidate = null, chargeGunCandidateCount = 0)
        }
        if (!usable("soc") || soc == null) {
            cancelDeadline("full")
            state = state.copy(fullCandidateCount = 0)
        }
        if (!usable(voltageField) || auxVoltage == null) {
            cancelDeadline("low_12v")
            state = state.copy(lowVoltageSinceMs = null)
        }
        if (!usable("gear_auto_mode_raw") || rawGear == null) cancelDeadline("park")
        if (tripEnergyFresh && state.tripId != null && state.tripDistance.boundary?.let { boundary ->
                freshness?.latestAcceptedStamp("trip_energy_kwh")?.bootId?.let { it != boundary.bootId }
            } == true) state = state.copy(tripEnergyContinuous = false)
        val tripCounterResetObserved = tripEnergyFresh && observeTripEnergyCounter(tripEnergy, invalidateMissing = true)
        val firstPoll = !state.initialized
        if (socFresh) updatePowerSessionSoc(soc)
        val gearStamp = freshness?.sourceStamp("gear_auto_mode_raw", freshOnly = false)
        val gearAtMs = gearStamp?.wallMs ?: nowMs
        val currentOdometer = if (usable("odometer_km")) odometerPoint(odometer,
            freshness?.sourceStamp("odometer_km", freshOnly = false) ?: distanceSource(nowMs)) else null
        val gearSource = gearStamp ?: distanceSource(gearAtMs)
        fun atStart(value: Double?, field: String, boundary: NormalizedSourceStamp): Double? = value?.takeIf {
            val stamp = freshness?.sourceStamp(field, freshOnly = false)
            if (stamp == null) freshness == null && nowMs <= boundary.wallMs
            else stamp.bootId == boundary.bootId && stamp.elapsedMs <= boundary.elapsedMs
        }
        state.powerSession?.let { session ->
            val updated = session.observe(currentOdometer, soc.takeIf { usable("soc") },
                freshness?.sourceStamp("soc", freshOnly = false) ?: distanceSource(nowMs))
            state = state.copy(powerSession = updated, bootStartSoc = updated.startSoc,
                bootEndSoc = updated.endSoc)
        }
        state.tripDistance.boundary?.takeIf { state.tripId != null }?.let { boundary ->
            val recoveredSoc = atStart(soc, "soc", boundary)
            val recoveredEnergy = atStart(tripEnergy, "trip_energy_kwh", boundary)
            if (state.tripStartSoc == null && recoveredSoc != null) state = state.copy(
                tripStartSoc = recoveredSoc,
                bootStartSoc = state.bootStartSoc ?: recoveredSoc.takeIf { state.powerSession == null && state.bootTotalDurationMs == 0L })
            if (state.tripStartEnergyKwh == null && recoveredEnergy != null) state = state.copy(
                tripStartEnergyKwh = recoveredEnergy,
                tripAccumulatedEnergyKwh = nonNegativeDelta(state.lastTripEnergyCounterKwh, recoveredEnergy)
                    ?: state.tripAccumulatedEnergyKwh)
        }
        val gearEnergyPoint = if (rawGear != null && rawGear != state.gear && gearFresh && usable("gear_auto_mode_raw")) {
            energyAtBoundary(energySnapshot, gearSource)
        } else null
        if (state.tripStartEnergyPoint == null && state.tripId != null) {
            state.tripDistance.boundary?.let { boundary ->
                energyAtBoundary(energySnapshot, boundary, consultHistory = false).compatibleWithActiveLeg()?.let {
                    state = state.copy(tripStartEnergyPoint = it, tripPowerSessionId = it.powerSessionId)
                }
            }
        }
        if (state.tripEndEnergyPoint == null) state.tripEndEnergyBoundary?.let { boundary ->
            energyAtBoundary(energySnapshot, boundary, consultHistory = false).compatibleWithActiveLeg()?.let {
                state = state.copy(tripEndEnergyPoint = it)
            }
        }
        // A batch may contain an odometer acquired after the gear edge. Keep an eligible earlier anchor.
        val priorOdometer = original.rawSourceInputs[ODOMETER_KEY]?.takeIf { it.valid }
        val priorPoint = priorOdometer?.takeIf {
            currentOdometer != null && it.stamp.bootId == currentOdometer.source.bootId &&
                it.stamp.generatorId == currentOdometer.source.generatorId &&
                it.stamp.sourceEpoch == currentOdometer.source.sourceEpoch &&
                it.stamp.elapsedMs <= gearSource.elapsedMs
        }?.let { odometerPoint(it.rawValue?.toDoubleOrNull()?.times(0.1), it.stamp) }
        val startPoint = if (currentOdometer != null && currentOdometer.source.elapsedMs > gearSource.elapsedMs)
            priorPoint ?: currentOdometer else currentOdometer
        val gunStamp = freshness?.sourceStamp("charge_gun_connected_raw", freshOnly = false)
        val gunAtMs = gunStamp?.wallMs ?: nowMs

        if (firstPoll) {
            state = state.copy(
                initialized = true,
                awaitingInitialTripGear = state.gear == null && state.tripId == null,
                lastSuccessfulPollAtMs = if (origin == PollOrigin.LIVE) nowMs else state.lastSuccessfulPollAtMs,
                telemetryExpectedSinceMs = if (origin == PollOrigin.LIVE) {
                    state.telemetryExpectedSinceMs ?: nowMs
                } else state.telemetryExpectedSinceMs
            )
        } else {
            if (origin == PollOrigin.LIVE) {
                state = state.copy(
                    lastSuccessfulPollAtMs = nowMs,
                    telemetryExpectedSinceMs = state.telemetryExpectedSinceMs ?: nowMs
                )
            }
        }
        if (usable("charge_gun_connected_raw") && (gunFresh || timerEvaluation)) confirmChargeGun(
            rawGun, gunAtMs, soc, config, events, gunStamp?.identity
        )
        if (usable("gear_auto_mode_raw") && gearFresh) confirmGear(
            rawGear, gearAtMs, startPoint, gearSource, atStart(soc, "soc", gearSource),
            atStart(tripEnergy, "trip_energy_kwh", gearSource), gearEnergyPoint, config
        )
        if (state.tripId != null && (state.tripParkedSinceMs == null || state.powerSession == null))
            state = state.copy(tripDistance = state.tripDistance.observe(currentOdometer))
        if (usable("gear_auto_mode_raw") && rawGear == PARK && state.tripParkedSinceMs != null) {
            // A restored/lost-source parked interval starts a new confirmation window.
            deadline("park", config.tripEndDelayMs, state.tripParkedSinceMs!!)
            finalizePendingTrip(config, state.detectorTiming.evaluatedWallMs, events, energySnapshot = energySnapshot)
        }
        if (state.gear == PARK && state.tripParkedSinceMs != null &&
            (freshness == null || freshness.hasFresh("odometer_km") || socFresh || tripEnergyFresh)
        ) {
            updatePendingTripSnapshot(soc, tripEnergy, currentEnergyPoint)
        }

        val evidence = chargingEvidence(rawGun.takeIf { usable("charge_gun_connected_raw") &&
            (it != false || state.chargeGunConnected == false) },
            batteryChargePower.takeIf { usable("battery_charge_power_kw") },
            bmsState.takeIf { usable("charging_battery_device_state") })
        val chargeEvidenceFresh = freshness == null || gunFresh || bmsFresh || powerRawFresh || timerEvaluation
        if (state.chargingEvidenceKnown != (evidence.active != null))
            state = state.copy(chargingEvidenceKnown = evidence.active != null)
        if (evidence.active == null) {
            commandEta = null
            clearTentativeChargingBaseline()
            cancelDeadline("charging", "low_power", "full")
            state = state.copy(chargingActiveCandidate = null, chargingActiveCandidateCount = 0,
                chargingActiveCandidateSource = null, chargingLowPowerSinceMs = null, fullCandidateCount = 0)
        }
        if (freshness == null || gunFresh || bmsFresh || powerRawFresh) {
            val bmsFinishHighPowerConflict = rawGun != false &&
                bmsState == BMS_FINISHED &&
                batteryChargePower?.let { it.isFinite() && it >= CHARGING_POWER_THRESHOLD_KW } == true
            state = state.copy(bmsFinishHighPowerConflictActive = bmsFinishHighPowerConflict)
        }
        val evidenceStamp = when (evidence.source) {
            ChargingEvidenceSource.PRIMARY_DISCONNECTED -> freshness?.latestFreshStamp("charge_gun_connected_raw")
            ChargingEvidenceSource.BMS_CHARGING -> freshness?.latestFreshStamp(
                "charge_gun_connected_raw", "charging_battery_device_state"
            )
            ChargingEvidenceSource.BMS_FINISHED -> freshness?.latestFreshStamp(
                "charging_battery_device_state", "battery_charge_power_kw"
            )
            ChargingEvidenceSource.PRIMARY_POWER,
            ChargingEvidenceSource.PRIMARY_LOW_POWER -> freshness?.latestFreshStamp("battery_charge_power_kw")
            ChargingEvidenceSource.UNKNOWN -> freshness?.latestFreshStamp(
                "charge_gun_connected_raw", "charging_battery_device_state", "battery_charge_power_kw"
            )
        }
        val evidenceAtMs = evidenceStamp?.wallMs ?: state.detectorTiming.evaluatedWallMs
        val evidenceSourceIdentity = evidenceStamp?.identity
        // Freeze the first observation, not the later confirmation or first percentage step.
        if (chargeEvidenceFresh && evidence.active == true && state.chargingStartedAtMs == null &&
            state.chargingSessionId == null && state.chargingActive != true) {
            state = state.copy(chargingStartBoundary = evidenceStamp ?: freshness?.latestStamp(
                "charge_gun_connected_raw", "charging_battery_device_state", "battery_charge_power_kw")
                ?: distanceSource(evidenceAtMs))
        }
        val chargeStart = state.chargingStartBoundary
        fun chargingBaseline(value: Double?, field: String): Double? {
            if (chargeStart == null) return null
            val source = freshness?.sourceStamp(field, freshOnly = false)
            if (source != null && !source.compatibleContributor(chargeStart)) return null
            return atStart(value, field, chargeStart)
        }
        val initialSoc = if (state.chargingStartSoc == null) chargingBaseline(soc, "soc") else null
        val initialKwh = if (state.chargingStartEnergyKwh == null)
            chargingBaseline(remainingEnergy, "battery_remaining_energy_kwh") else null
        if (state.chargingStartedAtMs != null && chargeStart != null &&
            (state.chargingStartSoc == null && initialSoc != null ||
                state.chargingStartEnergyKwh == null && initialKwh != null)) {
            state = state.copy(chargingStartSoc = state.chargingStartSoc ?: initialSoc,
                chargingStartEnergyKwh = state.chargingStartEnergyKwh ?: initialKwh)
        }
        val starting = evidence.active == true && state.chargingStartedAtMs == null && chargeStart != null
        val stopCharging = if (chargeEvidenceFresh) confirmChargingEvidence(
            evidence = evidence,
            nowMs = evidenceAtMs,
            soc = if (starting) initialSoc else soc,
            remainingEnergy = if (starting) initialKwh else remainingEnergy,
            batteryChargePower = batteryChargePower,
            config = config,
            events = events,
            sourceIdentity = evidenceSourceIdentity
        ) else false
        // During confirmation, a contrary reading must not refresh the previous status.
        // Losing a source can also switch the supporting evidence without a new reading.
        val confirmedAt = when {
            !state.chargingEvidenceKnown -> null
            evidence.active != state.chargingActive -> state.confirmedChargingObservedAtMs
            else -> chargingObservationTime(evidence.source)
        }
        if (confirmedAt != state.confirmedChargingObservedAtMs) {
            state = state.copy(confirmedChargingObservedAtMs = confirmedAt)
        }
        chargingEtaSession?.takeIf { freshness != null && it.bootId == etaCycleBootId }?.let { session ->
            if (!freshness!!.hasCurrentBoot("battery_charge_power_kw") || batteryChargePower == null) {
                chargingEtaCalculator.invalidatePower(session)
                chargingEtaLastPowerElapsedMs = null
            }
            if (!freshness.hasCurrentBoot("charging_time_remaining")) chargingEtaCalculator.invalidateOem(session)
        }
        // Processing time only bounds valid source stamps. Forecast freshness is event-relative.
        val etaCycleTimeValid = etaCycleElapsedMs != null && etaNowElapsedMs != null &&
            etaCycleElapsedMs in 0L..etaNowElapsedMs
        val chargingEtaStateDiagnosticDetail = if (freshness != null && origin == PollOrigin.LIVE &&
            etaCycleBootId == etaCurrentBootId && etaCurrentBootId != null &&
            etaCycleElapsedMs != null && etaCycleTimeValid
        ) {
            updateChargingEtaHistory(
                input = freshness,
                observations = observations,
                currentBootId = etaCurrentBootId,
                cycleElapsedMs = etaCycleElapsedMs,
                chargeType = resolvedChargeType,
                batteryChargePower = batteryChargePower,
                confirmedActive = state.chargingActive == true && evidence.active != false,
                evidenceActive = evidence.active == true,
                paused = paused
            )?.let { reason ->
                chargingEtaStateDiagnosticDetail(
                    reason = reason,
                    chargeType = resolvedChargeType,
                    selection = etaSelection(resolvedChargeType, config),
                    soc = soc,
                    powerKw = batteryChargePower
                )
            }
        } else null
        if (config.commandReportsEnabled && freshness != null && socFresh && etaCurrentBootId != null &&
            etaCycleBootId == etaCurrentBootId && etaCycleElapsedMs != null && etaCycleTimeValid) {
            commandEta = chargingEtaPresentation(freshness, etaCurrentBootId, etaCycleElapsedMs, soc, remainingEnergy,
                batteryChargePower, etaPreviousEnergyKwh, etaPreviousEnergyStamp, resolvedChargeType,
                etaSelection(resolvedChargeType, config), state.chargingActive == true && evidence.active != false, paused)
        }
        val fullFinished = evidence.active != null && (state.chargingSessionId != null || stopCharging) &&
            if (usable("soc") && (socFresh || timerEvaluation)) evaluateChargingProgress(
                freshness?.sourceStamp("soc")?.wallMs ?: nowMs,
                soc, remainingEnergy, batteryChargePower, range, config, events,
                freshness?.sourceStamp("soc")?.identity,
                progressEta = {
                    if (origin == PollOrigin.LIVE && freshness != null && etaCurrentBootId != null &&
                        etaCycleBootId == etaCurrentBootId &&
                        etaCycleElapsedMs != null && etaCycleTimeValid
                    ) {
                        chargingEtaPresentation(
                            input = freshness,
                            currentBootId = etaCurrentBootId,
                            cycleElapsedMs = etaCycleElapsedMs,
                            soc = soc,
                            remainingEnergy = remainingEnergy,
                            batteryChargePower = batteryChargePower,
                            previousRemainingEnergy = etaPreviousEnergyKwh,
                            previousRemainingEnergyStamp = etaPreviousEnergyStamp,
                            chargeType = resolvedChargeType,
                            selection = etaSelection(resolvedChargeType, config),
                            active = state.chargingActive == true && evidence.active != false,
                            paused = paused
                        )
                    } else {
                        ChargingEtaPresentation(resolvedChargeType, etaSelection(resolvedChargeType, config), null)
                    }
                }
            ) else false
        if (freshness != null && socFresh && soc == null && state.chargingSessionId != null) {
            state = state.copy(fullCandidateCount = 0)
        }
        val stopPending = stopCharging || state.detectorTiming.pendingStopAtMs != null
        if (stopPending && !fullFinished && state.chargingSessionId != null && "full" !in state.detectorTiming.pending) {
            stopChargingSession(state.detectorTiming.pendingStopAtMs ?: evidenceAtMs, soc, remainingEnergy,
                batteryChargePower, range, config, events, evidenceSourceIdentity)
        } else if (stopCharging && !fullFinished) {
            state = state.copy(fullSent = false)
        }
        if (usable(voltageField) && (voltageFresh || timerEvaluation)) {
            if (freshness != null && auxVoltage == null) {
                state = state.copy(lowVoltageSinceMs = null)
            } else {
                evaluateLowVoltage(
                    freshness?.sourceStamp(voltageField)?.wallMs ?: nowMs,
                    auxVoltage,
                    config,
                    events,
                    freshness?.sourceStamp(voltageField)?.identity
                )
            }
        }

        val powerEnergySessionChanged =
            state.powerEnergyPoint?.powerSessionId != original.powerEnergyPoint?.powerSessionId
        val changedBeyondHeartbeat = state.copy(
            lastSuccessfulPollAtMs = original.lastSuccessfulPollAtMs,
            lastTripEnergyCounterKwh = original.lastTripEnergyCounterKwh,
            powerEnergyPoint = original.powerEnergyPoint
        ) != original
        return persistedResult(
            events = events,
            nowMs = nowMs,
            force = firstPoll || tripCounterResetObserved || powerEnergySessionChanged || changedBeyondHeartbeat ||
                nowMs - state.lastPersistedAtMs >= STATE_HEARTBEAT_MS,
            config = config
        ).copy(chargingEtaStateDiagnosticDetail = chargingEtaStateDiagnosticDetail)
    }

    fun onTick(
        config: TelegramEventConfig,
        businessExpected: Boolean,
        nowMs: Long,
        health: TelegramTelemetryHealthSnapshot = TelegramTelemetryHealthSnapshot()
    ): TelegramEventResult {
        val events = mutableListOf<TelegramDetectedEvent>()
        val original = state
        if (!businessExpected || health.confirmedHealthy) {
            state = state.copy(telemetryExpectedSinceMs = null, telemetryOutageSent = false,
                telemetryFailureSinceMs = null)
            return persistedResult(events, nowMs, force = state != original || events.isNotEmpty(), config = config)
        }
        // Keep a persisted episode across APP restart; only actual recovery rearms it.
        val previousFailure = state.telemetryFailureSinceMs
        if (previousFailure != null && health.recoveredAtMs?.let { it > previousFailure } == true) {
            state = state.copy(telemetryFailureSinceMs = null, telemetryOutageSent = false)
        }
        val error = health.error ?: return persistedResult(events, nowMs,
            force = state != original || events.isNotEmpty(), config = config)
        val outageBaseline = state.telemetryFailureSinceMs ?: (health.failureSinceMs ?: nowMs).also {
            // Legacy polling-era outage flags are not confirmed acquisition failures.
            state = state.copy(telemetryFailureSinceMs = it, telemetryOutageSent = false)
        }
        if (
            !state.telemetryOutageSent &&
            nowMs - outageBaseline >= config.unavailableDelayMs
        ) {
            state = state.copy(telemetryOutageSent = true)
            addIfEnabled(
                events,
                config,
                TelegramEventType.TELEMETRY_UNAVAILABLE,
                "telemetry-unavailable:$outageBaseline",
                mapOf(
                    "last_data_time" to state.lastSuccessfulPollAtMs?.let(::formatTime).orEmpty().ifBlank { "n/a" },
                    "error" to error.take(300),
                    "time" to formatTime(nowMs)
                ),
                occurredAtMs = nowMs
            )
        }
        return persistedResult(events, nowMs, force = state != original || events.isNotEmpty(), config = config)
    }

    /** The final report ends at OFF, including parking after any already reported leg. */
    fun onPowerOffConfirmed(
        config: TelegramEventConfig,
        snapshot: TelegramPowerOffSnapshot = TelegramPowerOffSnapshot(),
        location: TelegramLocationSnapshot? = null,
        nowMs: Long
    ): TelegramEventResult {
        val original = state
        val events = mutableListOf<TelegramDetectedEvent>()
        val finalEnergyPoint = observeEnergySnapshot(snapshot.energySnapshot, allowInactive = true)
        observeTripEnergyCounter(snapshot.tripEnergyKwh)
        val stored = snapshot.session
        val session = state.powerSession?.takeIf { stored == null || it.id == stored.tripId }
        val sessionId = stored?.tripId ?: session?.id ?: state.tripPowerSessionId
            ?: state.pendingPowerOffLocationPowerSessionId ?: finalEnergyPoint?.powerSessionId
        val hasSummary = state.tripSummaryCreatedInPowerSession &&
            (sessionId == null || state.detectorTiming.reportedPowerSessionId == null ||
                state.detectorTiming.reportedPowerSessionId == sessionId)
        val tripId = state.tripId
        if (stored == null && session == null && tripId == null && !hasSummary) {
            clearPendingPowerOffLocation()
            clearPowerSessionTotals()
            return persistedResult(events, nowMs, state != original, config)
        }
        val cachedOdometer = state.rawSourceInputs[ODOMETER_KEY]
        val confirmedEndKm = stored?.lastOdometerKm?.takeIf { stored.counterCoverage?.odometerEndKnown == true &&
            "odometer_end_missing" !in stored.quality && "odometer_reset" !in stored.quality }
        val confirmedEndSoc = validSoc(stored?.endSoc)?.takeIf { stored?.counterCoverage?.socEndKnown == true &&
            "soc_end_missing" !in stored.quality }
        val finalOdometer = (confirmedEndKm ?: snapshot.odometerKm?.takeIf { cachedOdometer?.valid != false })?.let { km ->
            val stamp = cachedOdometer?.takeIf { it.rawValue?.toDoubleOrNull()?.times(0.1) == km }?.stamp
            odometerPoint(km, stamp ?: distanceSource(nowMs).copy(identity = "power-off-odometer:$nowMs"))
        }
        if (tripId != null && state.tripParkedSinceMs == null) {
            val offBoot = stored?.endBootId ?: snapshot.energySnapshot?.acquiredBootId
            val offElapsed = stored?.endElapsedMs ?: snapshot.energySnapshot?.acquiredElapsedMs
            val offBoundary = if (offBoot != null && offElapsed != null) {
                distanceSource(nowMs).copy(identity = "power-off:$sessionId", bootId = offBoot, elapsedMs = offElapsed)
            } else null
            state = state.copy(tripEndEnergyBoundary = offBoundary)
        }
        recoverLegEnergy(snapshot.energySnapshot)
        if (tripId != null && state.tripParkedSinceMs == null) state = state.copy(
            tripDistance = if (finalOdometer != null || cachedOdometer?.valid == false)
                state.tripDistance.observe(finalOdometer) else state.tripDistance,
            tripEndSoc = confirmedEndSoc ?: validSoc(snapshot.soc)
        )
        val liveDistance = session?.distance?.let {
            if (finalOdometer != null || cachedOdometer?.valid == false) it.observe(finalOdometer) else it
        }
        val totalDistance = if (stored != null) stored.distanceKm.takeIf {
            stored.counterCoverage?.odometerStartKnown == true && "odometer_end_missing" !in stored.quality &&
                (stored.counterCoverage.odometerEndKnown == true || stored.counterCoverage.odometerEndKnown == null &&
                    cachedOdometer?.valid != false && liveDistance?.completeKm != null && liveDistance.completeKm == it) &&
                liveDistance?.error == null && "odometer_reset" !in stored.quality && it != null && it in 0.0..2_000.0
        } else if (session != null) liveDistance?.completeKm
        else (state.bootTotalDistanceKm + (state.tripDistance.completeKm ?: 0.0)).takeIf {
            state.bootTotalDistanceComplete && (tripId == null || state.tripDistance.completeKm != null)
        }
        val totalStart = stored?.startedAt?.let { TripTime.instant(it)?.toEpochMilli() }
            ?: session?.startedAtMs ?: state.bootTotalStartedAtMs
        val totalDuration = stored?.durationMs ?: totalStart?.let { (nowMs - it).coerceAtLeast(0L) }
            ?: state.bootTotalDurationMs
        val totalStartSoc = if (stored != null) stored.startSoc.takeIf { stored.counterCoverage?.socStartKnown == true }
            else session?.startSoc ?: state.bootStartSoc
        val socValid = NormalizedFieldCatalog.soc.sourceKeys.all { state.rawSourceInputs[it]?.valid != false }
        val totalEndSoc = confirmedEndSoc ?: validSoc(snapshot.soc ?: stored?.endSoc ?: session?.endSoc ?: state.bootEndSoc)
            .takeIf { value -> socValid && stored?.quality?.contains("soc_end_missing") != true &&
                (stored == null || stored.counterCoverage?.socEndKnown == true ||
                    stored.counterCoverage?.socEndKnown == null && session?.endSoc != null && session.endSoc == value) }
        val totalMetrics = if (snapshot.energySnapshot != null || stored == null)
            energyTotalMetrics(finalEnergyPoint ?: state.powerEnergyPoint, sessionId, session)
        else stored.reportEnergyMetrics()
        val totalEnergy = if (session != null || stored != null) totalMetrics.netKwh
            else (state.bootTotalEnergyKwh + (currentTripEnergy() ?: 0.0)).takeIf {
                state.bootTotalEnergyComplete && (tripId == null || currentTripEnergy() != null)
            }
        val tripEnd = state.tripEndedAtMs ?: nowMs
        val duration = (tripEnd - (state.tripStartedAtMs ?: tripEnd)).coerceAtLeast(0L)
        val distance = state.tripDistance.completeKm.takeIf { tripId != null }
        val metrics = reportedLegMetrics(state.tripEndEnergyPoint)
        val qualifies = hasSummary ||
            nonNegativeMagnitude(totalEndSoc, totalStartSoc)?.let { meetsThreshold(it, MIN_TRIP_SOC_DELTA_PERCENT) } == true ||
            totalDistance?.let { exceedsThreshold(it, MIN_TRIP_DISTANCE_KM) } == true ||
            totalMetrics.dischargedKwh?.let { exceedsThreshold(it, MIN_TRIP_ENERGY_KWH) } == true ||
            (tripId != null && currentTripEnergy()?.let { exceedsThreshold(it, MIN_TRIP_ENERGY_KWH) } == true)
        val finalVariables = tripSummaryVariables(distance, currentTripEnergy(), duration, totalDistance, totalEnergy, totalDuration,
            state.tripStartSoc, state.tripEndSoc, totalStartSoc, totalEndSoc,
            state.tripStartedAtMs, tripEnd, totalStart, nowMs, metrics, totalMetrics, config.language, nowMs)
        if (qualifies) addIfEnabled(
            events, config, TelegramEventType.TRIP_SUMMARY,
            "${snapshot.completionIdentity ?: sessionId ?: tripId ?: state.pendingPowerOffLocationTripId}:final_summary",
            finalVariables,
            textSuffix = location?.takeIf(::isActualLocation)?.takeIf { config.sendLocation }
                ?.let { formatLocation(it, config.navigatorMask) }?.takeIf(String::isNotEmpty),
            omitCurrent = tripId == null || !hasSummary,
            waitsForSummaryKey = state.pendingPowerOffLocationTripId
                ?.takeIf { state.pendingPowerOffLocationPowerSessionId == sessionId }?.let { "$it:summary" },
            tripEnergyEvidence = tripEnergyEvidence(state, metrics, finalEnergyPoint ?: state.powerEnergyPoint, totalMetrics, "off")
                .withCounterEvidence(totalStartSoc, totalEndSoc, totalDistance, liveDistance, stored?.quality),
            occurredAtMs = nowMs, sourceIdentity = "power-off:$sessionId"
        )
        // This final summary owns the location; never leave a second links-only obligation.
        val locationReason = when {
            !config.sendLocation -> "disabled"
            location == null || !isActualLocation(location) -> "no_fix"
            selectedLocationLinks(requireNotNull(location), config.navigatorMask).isEmpty() -> "no_navigator"
            else -> null
        }
        if (tripId == null && sessionId != null && state.pendingPowerOffLocationPowerSessionId == sessionId) {
            val recovered = lastTripReport(config.language) { stored }
            if (recovered != null) state = state.copy(lastCommandTripJson = recovered.toString())
        }
        clearPendingPowerOffLocation()
        if (tripId != null) {
            state = state.copy(lastCommandTripJson = JSONObject().put("variables", JSONObject(finalVariables))
                .put("completed", true).put("omit_current", !hasSummary).put("session_id", sessionId)
                .put("total_start_ms", totalStart).put("total_end_ms", nowMs)
                .put("energy_reason", metrics.unavailableReason ?: JSONObject.NULL).toString())
        }
        clearTrip()
        clearPowerSessionTotals()
        return persistedResult(events, nowMs, true, config, locationReason)
    }

    private fun clearPendingPowerOffLocation() {
        if (state.pendingPowerOffLocationTripId == null) return
        state = state.copy(
            pendingPowerOffLocationTripId = null,
            pendingPowerOffLocationPowerSessionId = null,
            pendingPowerOffLocationSummaryDelivered = false
        )
    }

    private fun confirmChargingEvidence(
        evidence: ChargingEvidence,
        nowMs: Long,
        soc: Double?,
        remainingEnergy: Double?,
        batteryChargePower: Double?,
        config: TelegramEventConfig,
        events: MutableList<TelegramDetectedEvent>,
        sourceIdentity: String? = null
    ): Boolean {
        if (evidence.active == null) {
            cancelDeadline("charging", "low_power")
            clearTentativeChargingBaseline()
            state = state.copy(
                chargingActiveCandidate = null,
                chargingActiveCandidateCount = 0,
                chargingActiveCandidateSource = null,
                chargingLowPowerSinceMs = null,
                fullCandidateCount = 0
            )
            return false
        }
        // Cable absence has already passed the shared three-second confirmation.
        if (evidence.source == ChargingEvidenceSource.PRIMARY_DISCONNECTED) {
            val stop = state.chargingActive == true || state.chargingSessionId != null
            cancelDeadline("charging", "low_power")
            state = state.copy(chargingActive = false, chargingActiveCandidate = null,
                chargingActiveCandidateCount = 0, chargingActiveCandidateSource = null,
                chargingEvidenceSource = evidence.source.key, chargingLowPowerSinceMs = null,
                detectorTiming = state.detectorTiming.copy(pendingStopAtMs = nowMs.takeIf { stop }))
            return stop
        }

        if (
            evidence.source == ChargingEvidenceSource.PRIMARY_LOW_POWER &&
            (state.chargingActive == true || state.chargingSessionId != null)
        ) {
            cancelDeadline("charging")
            val confirmation = deadline("low_power", CHARGING_LOW_POWER_CONFIRM_MS, nowMs, sourceIdentity)
            val lowPowerSince = confirmation.observedAtMs
            state = state.copy(
                chargingActiveCandidate = null,
                chargingActiveCandidateCount = 0,
                chargingActiveCandidateSource = null,
                chargingEvidenceSource = evidence.source.key,
                chargingLowPowerSinceMs = lowPowerSince
            )
            if (!due(confirmation)) return false
            cancelDeadline("low_power")
            state = state.copy(chargingActive = false, chargingLowPowerSinceMs = null,
                detectorTiming = state.detectorTiming.copy(pendingStopAtMs = lowPowerSince))
            return true
        }

        cancelDeadline("low_power")
        state = state.copy(chargingLowPowerSinceMs = null)
        if (state.chargingActive == null) {
            // A first usable snapshot establishes the baseline, not a historical edge.
            cancelDeadline("charging")
            state = state.copy(chargingActive = evidence.active, chargingEvidenceSource = evidence.source.key,
                chargingActiveCandidate = null, chargingActiveCandidateCount = 0, chargingActiveCandidateSource = null)
            if (evidence.active && state.chargingSessionId == null) {
                startChargingSession(nowMs, soc, remainingEnergy, config.chargeStepPercent,
                    fullAlreadySent = state.fullSent && soc?.let { it >= FULL_SOC_THRESHOLD } == true)
            } else if (!evidence.active && state.chargingSessionId != null) {
                state = state.copy(detectorTiming = state.detectorTiming.copy(pendingStopAtMs = nowMs))
                return true
            }
            return false
        }
        if (evidence.active == state.chargingActive) {
            cancelDeadline("charging")
            if (evidence.active == false) clearTentativeChargingBaseline()
            state = state.copy(
                chargingActiveCandidate = null,
                chargingActiveCandidateCount = 0,
                chargingActiveCandidateSource = null,
                chargingEvidenceSource = evidence.source.key
            )
            return false
        }
        if (
            evidence.active &&
            state.chargingSessionId == null &&
            state.chargingActiveCandidate != true
        ) {
            val baselineSoc = soc?.takeIf { it.isFinite() && it >= 0.0 }
            val baselineEnergy = remainingEnergy?.takeIf { it.isFinite() && it >= 0.0 }
            state = state.copy(
                chargingStartedAtMs = nowMs,
                chargingStartSoc = baselineSoc,
                chargingStartEnergyKwh = baselineEnergy,
                chargingProgressBaselineSoc = baselineSoc,
                chargingProgressBaselineEnergyKwh = baselineEnergy,
                chargingStepStartedAtMs = nowMs
            )
        } else if (!evidence.active) {
            clearTentativeChargingBaseline()
        }
        if (state.chargingActiveCandidate != evidence.active) cancelDeadline("charging")
        val confirmation = deadline("charging", CONFIRMATION_MS, nowMs, sourceIdentity)
        state = state.copy(
            chargingActiveCandidate = evidence.active,
            chargingActiveCandidateCount = 1,
            chargingActiveCandidateSource = evidence.source.key
        )
        if (!due(confirmation)) return false
        cancelDeadline("charging")
        val previous = state.chargingActive
        state = state.copy(
            chargingActive = evidence.active,
            chargingActiveCandidate = null,
            chargingActiveCandidateCount = 0,
            chargingActiveCandidateSource = null,
            chargingEvidenceSource = evidence.source.key
        )
        if (evidence.active) {
            state = state.copy(detectorTiming = state.detectorTiming.copy(pendingStopAtMs = null))
            if (state.chargingSessionId == null) {
                startChargingSession(
                    nowMs,
                    soc,
                    remainingEnergy,
                    config.chargeStepPercent,
                    fullAlreadySent = previous == null && state.fullSent && soc?.let { it >= FULL_SOC_THRESHOLD } == true
                )
            } else if (state.chargingStartedAtMs == null) {
                // A legacy/persisted session without a timestamp is a cold attach: baseline only what was observed now.
                val baselineSoc = soc?.takeIf { it.isFinite() && it >= 0.0 }
                val baselineEnergy = remainingEnergy?.takeIf { it.isFinite() && it >= 0.0 }
                state = state.copy(
                    chargingStartedAtMs = nowMs,
                    chargingStartSoc = state.chargingStartSoc ?: baselineSoc,
                    chargingStartEnergyKwh = state.chargingStartEnergyKwh ?: baselineEnergy,
                    chargingProgressBaselineSoc = state.chargingProgressBaselineSoc ?: baselineSoc,
                    chargingProgressBaselineEnergyKwh = state.chargingProgressBaselineEnergyKwh ?: baselineEnergy,
                    chargingStepStartedAtMs = state.chargingStepStartedAtMs ?: nowMs
                )
            }
            if (previous == false) {
                addIfEnabled(
                    events, config, TelegramEventType.CHARGING_STARTED,
                    "${state.chargingSessionId}:started",
                    chargingVariables(confirmation.observedAtMs, soc, remainingEnergy, batteryChargePower, config.language),
                    occurredAtMs = confirmation.observedAtMs,
                    sourceIdentity = confirmation.sourceIdentity
                )
            }
            return false
        }
        if (previous == true) state = state.copy(
            detectorTiming = state.detectorTiming.copy(pendingStopAtMs = confirmation.observedAtMs))
        return previous == true
    }

    private fun confirmChargeGun(
        raw: Boolean?,
        nowMs: Long,
        soc: Double?,
        config: TelegramEventConfig,
        events: MutableList<TelegramDetectedEvent>,
        sourceIdentity: String? = null
    ) {
        if (state.chargeGunConnected == null && raw != null) {
            cancelDeadline("gun")
            state = state.copy(chargeGunConnected = raw, chargeGunCandidate = null, chargeGunCandidateCount = 0)
            return
        }
        if (raw == null || raw == state.chargeGunConnected) {
            cancelDeadline("gun")
            state = state.copy(chargeGunCandidate = null, chargeGunCandidateCount = 0)
            return
        }
        if (state.chargeGunCandidate != raw) cancelDeadline("gun")
        val confirmation = deadline("gun", if (raw) CONFIRMATION_MS else CABLE_DISCONNECT_CONFIRM_MS, nowMs, sourceIdentity)
        state = state.copy(chargeGunCandidate = raw, chargeGunCandidateCount = 1)
        if (!due(confirmation)) return
        cancelDeadline("gun")
        state = state.copy(chargeGunConnected = raw, chargeGunCandidate = null, chargeGunCandidateCount = 0)
        val type = if (raw) TelegramEventType.CHARGE_GUN_CONNECTED else TelegramEventType.CHARGE_GUN_DISCONNECTED
        addIfEnabled(
            events, config, type,
            "charge-gun:${diagnosticSha256(confirmation.sourceIdentity ?: "time:${confirmation.observedAtMs}")}:${if (raw) 1 else 0}",
            mapOf("soc" to formatNumber(soc), "time" to formatTime(confirmation.observedAtMs)),
            occurredAtMs = confirmation.observedAtMs,
            sourceIdentity = confirmation.sourceIdentity
        )
    }

    private fun confirmGear(
        raw: String?,
        nowMs: Long,
        odometer: TelegramOdometerPoint?,
        gearSource: NormalizedSourceStamp,
        soc: Double?,
        tripEnergy: Double?,
        energyPoint: TelegramEnergyPoint?,
        config: TelegramEventConfig
    ) {
        if (raw != null && raw != state.gear) {
            run {
                val previous = state.gear
                val initialGearRecovered = previous == null && state.tripId == null
                state = state.copy(
                    gear = raw, gearCandidate = null, gearCandidateCount = 0,
                    awaitingInitialTripGear = false
                )
                if (initialGearRecovered && raw != PARK) {
                    startTrip(nowMs, odometer, gearSource, soc, tripEnergy, energyPoint)
                } else if (previous == PARK && raw != PARK) {
                    if (state.tripId == null) {
                        startTrip(nowMs, odometer, gearSource, soc, tripEnergy, energyPoint)
                    } else {
                        clearPendingTrip()
                    }
                }
                if (raw == PARK && previous != PARK && state.tripId != null) {
                    state = state.copy(tripParkedSinceMs = nowMs, tripEndedAtMs = nowMs,
                        tripDistance = state.tripDistance.observe(odometer),
                        tripEndPowerSession = state.powerSession?.let { session ->
                            val endpoint = odometer?.takeIf {
                                it.source.bootId == gearSource.bootId && it.source.elapsedMs <= gearSource.elapsedMs
                            }
                            session.copy(distance = session.distance.copy(end = endpoint, endUsable = endpoint != null), endSoc = soc)
                        }, tripEndEnergyBoundary = gearSource)
                    deadline("park", config.tripEndDelayMs, nowMs)
                    updatePendingTripSnapshot(soc, tripEnergy, energyPoint)
                }
                if (raw != PARK && previous != PARK) clearPendingTrip()
            }
        } else {
            state = state.copy(gearCandidate = null, gearCandidateCount = 0)
        }
        if (
            state.gear == PARK &&
            state.tripParkedSinceMs != null &&
            state.tripId != null
        ) {
            updatePendingTripSnapshot(soc, tripEnergy, energyPoint)
        }
    }

    private fun evaluateChargingProgress(
        nowMs: Long,
        soc: Double?,
        remainingEnergy: Double?,
        batteryChargePower: Double?,
        range: Double?,
        config: TelegramEventConfig,
        events: MutableList<TelegramDetectedEvent>,
        sourceIdentity: String? = null,
        progressEta: (() -> ChargingEtaPresentation)? = null
    ): Boolean {
        val sessionId = state.chargingSessionId ?: return false
        val currentSoc = soc ?: return false
        val fullNow = currentSoc >= FULL_SOC_THRESHOLD
        if (!fullNow) cancelDeadline("full")
        val confirmation = if (fullNow) deadline("full", CONFIRMATION_MS, nowMs, sourceIdentity) else null
        state = state.copy(fullCandidateCount = if (fullNow) 1 else 0)
        if (confirmation != null && due(confirmation)) {
            if (!state.fullSent) {
                if (TelegramEventType.CHARGED_TO_100 in config.enabledEvents) {
                    addIfEnabled(
                        events, config, TelegramEventType.CHARGED_TO_100, "$sessionId:full",
                        chargeSummaryVariables(confirmation.observedAtMs, soc, remainingEnergy, batteryChargePower, range, config.language),
                        occurredAtMs = confirmation.observedAtMs,
                        sourceIdentity = confirmation.sourceIdentity
                    )
                } else {
                    val eta = progressEta?.takeIf {
                        TelegramEventType.CHARGING_PROGRESS in config.enabledEvents
                    }?.invoke()
                    val variables = chargingProgressVariables(
                        confirmation.observedAtMs, soc, remainingEnergy, batteryChargePower, config.language, eta
                    )
                    advanceChargingProgressBaseline(nowMs, soc, remainingEnergy)
                    addIfEnabled(
                        events, config, TelegramEventType.CHARGING_PROGRESS, "$sessionId:progress:100",
                        variables,
                        occurredAtMs = confirmation.observedAtMs,
                        sourceIdentity = confirmation.sourceIdentity,
                        chargingEtaDiagnosticDetail = eta?.diagnosticDetail(soc, batteryChargePower)
                    )
                }
            }
            finishChargingSession(full = true)
            return true
        }
        val step = config.chargeStepPercent.coerceIn(1, 99)
        var threshold = (floor(currentSoc / step) * step).toInt()
        if (threshold >= 100 && TelegramEventType.CHARGED_TO_100 in config.enabledEvents) threshold = 100 - step
        val previousThreshold = state.lastProgressThreshold ?: run {
            state = state.copy(lastProgressThreshold = threshold,
                chargingProgressBaselineSoc = currentSoc,
                chargingProgressBaselineEnergyKwh = remainingEnergy,
                chargingStepStartedAtMs = nowMs)
            return false
        }
        if (threshold <= previousThreshold) return false
        state = state.copy(lastProgressThreshold = threshold)
        val eta = progressEta?.takeIf {
            TelegramEventType.CHARGING_PROGRESS in config.enabledEvents
        }?.invoke()
        val variables = chargingProgressVariables(
            nowMs, soc, remainingEnergy, batteryChargePower, config.language, eta
        )
        advanceChargingProgressBaseline(nowMs, soc, remainingEnergy)
        addIfEnabled(
            events, config, TelegramEventType.CHARGING_PROGRESS, "$sessionId:progress:$threshold",
            variables,
            occurredAtMs = nowMs,
            sourceIdentity = sourceIdentity,
            chargingEtaDiagnosticDetail = eta?.diagnosticDetail(soc, batteryChargePower)
        )
        return false
    }

    private fun evaluateLowVoltage(
        nowMs: Long,
        voltage: Double?,
        config: TelegramEventConfig,
        events: MutableList<TelegramDetectedEvent>,
        sourceIdentity: String? = null
    ) {
        val current = voltage ?: return
        if (current < config.lowVoltageThreshold) {
            if (state.lowVoltageSent) {
                cancelDeadline("low_12v")
                return
            }
            val confirmation = deadline("low_12v", LOW_VOLTAGE_CONFIRM_MS, nowMs, sourceIdentity)
            val since = confirmation.observedAtMs
            state = state.copy(lowVoltageSinceMs = since)
            if (!state.lowVoltageSent && due(confirmation)) {
                addIfEnabled(
                    events, config, TelegramEventType.LOW_12V_VOLTAGE, "low-12v:$since",
                    mapOf("battery_12v" to formatNumber(current), "time" to formatTime(nowMs)),
                    occurredAtMs = nowMs,
                    sourceIdentity = confirmation.sourceIdentity
                )
                state = state.copy(lowVoltageSent = true)
                cancelDeadline("low_12v")
            }
        } else {
            cancelDeadline("low_12v")
            state = state.copy(lowVoltageSinceMs = null,
                lowVoltageSent = state.lowVoltageSent && current < config.lowVoltageThreshold + LOW_VOLTAGE_HYSTERESIS)
        }
    }

    private fun chargingEvidence(
        chargeGunConnected: Boolean?,
        batteryChargePower: Double?,
        bmsState: String?
    ): ChargingEvidence {
        if (chargeGunConnected == false) {
            return ChargingEvidence(false, ChargingEvidenceSource.PRIMARY_DISCONNECTED)
        }
        if (chargeGunConnected == true && bmsState == BMS_CHARGING) {
            return ChargingEvidence(true, ChargingEvidenceSource.BMS_CHARGING)
        }
        if (
            bmsState == BMS_FINISHED &&
            batteryChargePower?.let { it.isFinite() && it < CHARGING_POWER_THRESHOLD_KW } == true
        ) {
            return ChargingEvidence(false, ChargingEvidenceSource.BMS_FINISHED)
        }
        if (chargeGunConnected == true && batteryChargePower?.isFinite() == true) {
            return if (batteryChargePower >= CHARGING_POWER_THRESHOLD_KW) {
                ChargingEvidence(true, ChargingEvidenceSource.PRIMARY_POWER)
            } else {
                ChargingEvidence(false, ChargingEvidenceSource.PRIMARY_LOW_POWER)
            }
        }
        return ChargingEvidence(null, ChargingEvidenceSource.UNKNOWN)
    }

    private fun stopChargingSession(
        nowMs: Long,
        soc: Double?,
        remainingEnergy: Double?,
        batteryChargePower: Double?,
        range: Double?,
        config: TelegramEventConfig,
        events: MutableList<TelegramDetectedEvent>,
        sourceIdentity: String? = null
    ) {
        val sessionId = state.chargingSessionId ?: return
        addIfEnabled(
            events, config, TelegramEventType.CHARGING_STOPPED, "$sessionId:stopped",
            chargeSummaryVariables(nowMs, soc, remainingEnergy, batteryChargePower, range, config.language),
            occurredAtMs = nowMs,
            sourceIdentity = sourceIdentity
        )
        finishChargingSession(full = false)
    }

    private fun finishChargingSession(full: Boolean) {
        clearChargingEtaHistory()
        cancelDeadline("full", "low_power", "charging")
        state = state.copy(
            chargingSessionId = null,
            chargingStartedAtMs = null,
            chargingStartBoundary = null,
            chargingStartSoc = null,
            chargingStartEnergyKwh = null,
            chargingProgressBaselineSoc = null,
            chargingProgressBaselineEnergyKwh = null,
            chargingStepStartedAtMs = null,
            chargingProgressCreatedInSession = false,
            lastProgressThreshold = null,
            fullCandidateCount = 0,
            fullSent = full,
            detectorTiming = state.detectorTiming.copy(pendingStopAtMs = null)
        )
    }

    private fun finalizePendingTrip(
        config: TelegramEventConfig,
        nowMs: Long,
        events: MutableList<TelegramDetectedEvent>,
        ignoreDeadline: Boolean = false,
        energySnapshot: EnergySnapshot? = null
    ) {
        val parkedSince = state.tripParkedSinceMs ?: return
        val tripId = state.tripId ?: return
        if (!ignoreDeadline && (state.gear != PARK || state.detectorTiming.pending["park"]?.let(::due) != true)) return
        recoverLegEnergy(energySnapshot)
        val commandReport = commandTripReport(energySnapshot, config.language)
        val tripEndAtMs = state.tripEndedAtMs ?: parkedSince
        val distance = state.tripDistance.completeKm
        val energy = currentTripEnergy()
        val tripEnergyMetrics = reportedLegMetrics(state.tripEndEnergyPoint)
        val totalEnergyMetrics = energyTotalMetrics(
            state.tripEndEnergyPoint,
            state.tripStartEnergyPoint?.powerSessionId ?: state.tripPowerSessionId,
            state.tripEndPowerSession ?: state.powerSession
        )
        val durationMs = (tripEndAtMs - (state.tripStartedAtMs ?: tripEndAtMs)).coerceAtLeast(0L)
        val knownDistance = state.tripDistance.knownKm?.let { state.bootTotalDistanceKm + it }
            ?: state.bootTotalDistanceKm
        val totalComplete = state.bootTotalDistanceComplete && distance != null
        val totalDistance = if (state.powerSession != null) state.tripEndPowerSession?.distance?.completeKm
            else knownDistance.takeIf { totalComplete }
        val knownEnergy = state.bootTotalEnergyKwh + (state.tripAccumulatedEnergyKwh ?: 0.0)
        val totalEnergyComplete = state.bootTotalEnergyComplete && energy != null
        val totalEnergy = if (state.powerSession != null) totalEnergyMetrics.netKwh else knownEnergy.takeIf { totalEnergyComplete }
        val totalStartAtMs = state.powerSession?.startedAtMs ?: state.bootTotalStartedAtMs
        val totalDurationMs = if (state.powerSession != null) (tripEndAtMs - state.powerSession!!.startedAtMs).coerceAtLeast(0L)
            else state.bootTotalDurationMs + durationMs.coerceAtLeast(0L)
        val totalStartSoc = if (state.powerSession != null) state.powerSession?.startSoc else state.bootStartSoc
        val totalEndSoc = if (state.powerSession != null) state.tripEndPowerSession?.endSoc else state.tripEndSoc
        val totalEndAtMs = tripEndAtMs
        state = state.copy(
            bootTotalDistanceKm = knownDistance,
            bootTotalDistanceComplete = totalComplete,
            bootTotalEnergyKwh = knownEnergy,
            bootTotalEnergyComplete = totalEnergyComplete,
            bootTotalDurationMs = totalDurationMs,
            bootTotalEndedAtMs = totalEndAtMs
        )
        val socDelta = nonNegativeMagnitude(state.tripEndSoc, state.tripStartSoc)
        if (socDelta?.let { meetsThreshold(it, MIN_TRIP_SOC_DELTA_PERCENT) } == true ||
            distance?.let { exceedsThreshold(it, MIN_TRIP_DISTANCE_KM) } == true ||
            state.tripAccumulatedEnergyKwh?.let { exceedsThreshold(it, MIN_TRIP_ENERGY_KWH) } == true
        ) {
            addIfEnabled(
                events, config, TelegramEventType.TRIP_SUMMARY, "$tripId:summary",
                tripSummaryVariables(
                    distance = distance,
                    energy = energy,
                    durationMs = durationMs,
                    totalDistance = totalDistance,
                    totalEnergy = totalEnergy,
                    totalDurationMs = totalDurationMs,
                    tripStartSoc = state.tripStartSoc,
                    tripEndSoc = state.tripEndSoc,
                    totalStartSoc = totalStartSoc,
                    totalEndSoc = totalEndSoc,
                    tripStartAtMs = state.tripStartedAtMs,
                    tripEndAtMs = tripEndAtMs,
                    totalStartAtMs = totalStartAtMs,
                    totalEndAtMs = totalEndAtMs,
                    tripEnergyMetrics = tripEnergyMetrics,
                    totalEnergyMetrics = totalEnergyMetrics,
                    language = config.language,
                    nowMs = tripEndAtMs
                ),
                occurredAtMs = tripEndAtMs,
                sourceIdentity = "trip:$tripId",
                tripEnergyEvidence = tripEnergyEvidence(state, tripEnergyMetrics, state.tripEndEnergyPoint, totalEnergyMetrics, "park")
                    .withCounterEvidence(totalStartSoc, totalEndSoc, totalDistance, state.tripEndPowerSession?.distance)
            )
            if (TelegramEventType.TRIP_SUMMARY in config.enabledEvents) {
                state = state.copy(
                    pendingPowerOffLocationTripId = tripId,
                    pendingPowerOffLocationPowerSessionId = state.tripPowerSessionId,
                    pendingPowerOffLocationSummaryDelivered = false
                )
            }
        }
        state = state.copy(lastCommandTripJson = commandReport?.toString() ?: state.lastCommandTripJson)
        clearTrip()
    }

    private fun distanceSource(atMs: Long): NormalizedSourceStamp = NormalizedSourceStamp(
        NormalizedSourceKind.POLL, "telegram-observation:$atMs",
        state.detectorTiming.bootId ?: "normalized-input", null, null, atMs,
        (state.detectorTiming.evaluatedElapsedMs + atMs - state.detectorTiming.evaluatedWallMs).coerceAtLeast(0L)
    )

    private fun odometerPoint(km: Double?, source: NormalizedSourceStamp): TelegramOdometerPoint? =
        km?.takeIf { it.isFinite() && it >= 0.0 }?.let { TelegramOdometerPoint(it, source) }

    private fun updatePendingTripSnapshot(
        soc: Double?,
        tripEnergy: Double?,
        energyPoint: TelegramEnergyPoint?
    ) {
        state = state.copy(
            tripEndSoc = if (state.powerSession != null) state.tripEndPowerSession?.endSoc else state.tripEndSoc ?: validSoc(soc),
            tripEndEnergyKwh = tripEnergy?.takeIf { it.isFinite() && it >= 0.0 }
                ?: state.tripEndEnergyKwh,
            tripEndEnergyPoint = state.tripEndEnergyPoint ?: energyPoint.compatibleWithActiveLeg()?.takeIf {
                state.tripEndEnergyBoundary?.let { boundary ->
                    it.sourceBootId == boundary.bootId && it.sourceElapsedMs == boundary.elapsedMs
                } == true
            }
        )
    }

    private fun updatePowerSessionSoc(soc: Double?) {
        if (state.tripId == null && state.bootStartSoc == null &&
            state.bootTotalDistanceKm == 0.0 && state.bootTotalEnergyKwh == 0.0 &&
            state.bootTotalDurationMs == 0L
        ) return
        val current = validSoc(soc) ?: return
        state = state.copy(
            bootEndSoc = current
        )
    }

    private fun clearPendingTrip() {
        cancelDeadline("park")
        state = state.copy(
            tripParkedSinceMs = null,
            tripEndedAtMs = null,
            tripEndSoc = null,
            tripEndEnergyKwh = null,
            tripEndEnergyPoint = null,
            tripEndPowerSession = null,
            tripEndEnergyBoundary = null
        )
    }

    private fun clearTrip() {
        cancelDeadline("park")
        state = state.copy(
            tripId = null,
            tripPowerSessionId = null,
            tripStartedAtMs = null,
            tripDistance = TelegramTripDistance(),
            tripStartSoc = null,
            tripStartEnergyKwh = null,
            tripParkedSinceMs = null,
            tripEndedAtMs = null,
            tripEndSoc = null,
            tripEndEnergyKwh = null,
            tripAccumulatedEnergyKwh = null,
            tripStartEnergyPoint = null,
            tripEndEnergyPoint = null,
            tripEndPowerSession = null,
            tripEndEnergyBoundary = null
        )
    }

    private fun startChargingSession(
        nowMs: Long,
        soc: Double?,
        remainingEnergy: Double?,
        chargeStepPercent: Int,
        fullAlreadySent: Boolean = false
    ) {
        val step = chargeStepPercent.coerceIn(1, 99)
        val startedAtMs = state.chargingStartedAtMs ?: nowMs
        val startSoc = state.chargingStartSoc ?: soc?.takeIf { state.chargingStartedAtMs == null && it.isFinite() && it >= 0.0 }
        val startEnergy = state.chargingStartEnergyKwh ?: remainingEnergy?.takeIf { state.chargingStartedAtMs == null && it.isFinite() && it >= 0.0 }
        state = state.copy(
            chargingSessionId = UUID.randomUUID().toString(),
            chargingStartedAtMs = startedAtMs,
            chargingStartSoc = startSoc,
            chargingStartEnergyKwh = startEnergy,
            chargingProgressBaselineSoc = state.chargingProgressBaselineSoc ?: startSoc,
            chargingProgressBaselineEnergyKwh = state.chargingProgressBaselineEnergyKwh ?: startEnergy,
            chargingStepStartedAtMs = state.chargingStepStartedAtMs ?: startedAtMs,
            chargingProgressCreatedInSession = false,
            lastProgressThreshold = startSoc?.let { (floor(it / step) * step).toInt() },
            fullCandidateCount = 0,
            fullSent = fullAlreadySent
        )
    }

    private fun clearTentativeChargingBaseline() {
        if (state.chargingSessionId != null) return
        if (state.chargingStartedAtMs == null && state.chargingStartBoundary == null &&
            state.chargingStartSoc == null && state.chargingStartEnergyKwh == null &&
            state.chargingProgressBaselineSoc == null && state.chargingProgressBaselineEnergyKwh == null &&
            state.chargingStepStartedAtMs == null) return
        state = state.copy(
            chargingStartedAtMs = null,
            chargingStartBoundary = null,
            chargingStartSoc = null,
            chargingStartEnergyKwh = null,
            chargingProgressBaselineSoc = null,
            chargingProgressBaselineEnergyKwh = null,
            chargingStepStartedAtMs = null
        )
    }

    private fun startTrip(
        nowMs: Long,
        odometer: TelegramOdometerPoint?,
        gearSource: NormalizedSourceStamp,
        soc: Double?,
        tripEnergy: Double?,
        energyPoint: TelegramEnergyPoint?
    ) {
        val startEnergy = tripEnergy?.takeIf { it.isFinite() && it >= 0.0 }
        val startSoc = validSoc(soc)
        val canAnchorPowerSession = state.powerSession == null && state.bootTotalDistanceKm == 0.0 &&
            state.bootTotalEnergyKwh == 0.0 && state.bootTotalDurationMs == 0L
        val canAnchorTotalPeriod = state.bootTotalStartedAtMs == null &&
            state.bootTotalEndedAtMs == null && canAnchorPowerSession &&
            state.bootStartSoc == null && state.bootEndSoc == null &&
            state.pendingPowerOffLocationTripId == null
        state = state.copy(
            tripId = UUID.randomUUID().toString(),
            tripPowerSessionId = state.powerSession?.id ?: energyPoint?.powerSessionId,
            tripStartedAtMs = nowMs,
            tripDistance = TelegramTripDistance.begin(gearSource, odometer),
            tripStartSoc = startSoc,
            tripStartEnergyKwh = startEnergy,
            tripParkedSinceMs = null,
            tripEndedAtMs = null,
            tripEndSoc = null,
            tripEndEnergyKwh = null,
            tripStartEnergyPoint = energyPoint,
            tripEndEnergyPoint = null,
            tripEndPowerSession = null,
            tripEndEnergyBoundary = null,
            bootTotalStartedAtMs = state.bootTotalStartedAtMs ?: nowMs.takeIf { canAnchorTotalPeriod },
            bootTotalEndedAtMs = if (canAnchorTotalPeriod) null else state.bootTotalEndedAtMs,
            bootStartSoc = state.bootStartSoc ?: startSoc?.takeIf { canAnchorPowerSession },
            bootEndSoc = startSoc ?: state.bootEndSoc,
            tripAccumulatedEnergyKwh = startEnergy?.let { 0.0 },
            tripEnergyContinuous = true,
            lastTripEnergyCounterKwh = startEnergy
        )
    }

    /** Pure command projection: the live detector, deadlines and report counters are untouched. */
    internal fun commandTripReport(energy: EnergySnapshot?, language: TelegramTemplateLanguage, endAtMs: Long? = null,
        liveBootId: String? = state.detectorTiming.bootId,
        latestTrip: () -> com.bydcollector.collector.data.trips.TripSession? = { null }): JSONObject? {
        val started = state.tripStartedAtMs ?: return lastTripReport(language, latestTrip)
        val end = state.tripEndedAtMs ?: endAtMs ?: energy?.observedAt?.let { TripTime.instant(it)?.toEpochMilli() }
            ?: state.lastSuccessfulPollAtMs ?: started
        val point = state.tripEndEnergyPoint ?: TelegramEnergyPoint.fromSnapshot(energy) ?: state.powerEnergyPoint
        val leg = reportedLegMetrics(point)
        val total = energyTotalMetrics(point, state.tripPowerSessionId, state.tripEndPowerSession ?: state.powerSession)
        val power = state.tripEndPowerSession ?: state.powerSession
        val distance = state.tripDistance.completeKm
        val moving = state.tripEndedAtMs == null
        val liveSoc = (if (power == null) state.bootEndSoc else power.endSoc).takeIf {
            NormalizedFieldCatalog.soc.sourceKeys.all { key -> state.rawSourceInputs[key]?.let {
                it.valid && it.stamp.bootId == state.detectorTiming.bootId && it.stamp.bootId == liveBootId &&
                    (power?.boundary == null || it.stamp.bootId == power.boundary.bootId)
            } == true }
        }
        val totalStart = power?.startedAtMs ?: state.bootTotalStartedAtMs ?: started
        val variables = tripSummaryVariables(distance, leg.netKwh, (end - started).coerceAtLeast(0),
            if (power != null) power.distance.completeKm
            else distance?.takeIf { state.bootTotalDistanceComplete }?.plus(state.bootTotalDistanceKm),
            total.netKwh, (end - (power?.startedAtMs ?: state.bootTotalStartedAtMs ?: started)).coerceAtLeast(0),
            state.tripStartSoc, if (moving) liveSoc else state.tripEndSoc, if (power != null) power.startSoc else state.bootStartSoc,
            if (moving) liveSoc else if (power != null) power.endSoc else state.tripEndSoc, started, end,
            totalStart, end, leg, total, language, end)
        return JSONObject().put("variables", JSONObject(variables)).put("omit_current", !state.tripSummaryCreatedInPowerSession)
            .put("session_id", power?.id ?: state.tripPowerSessionId)
            .put("total_start_ms", totalStart).put("total_end_ms", end)
            .put("end_km", power?.distance?.takeIf { it.endUsable && it.error == null }?.end?.km)
            .put("net_kwh", total.netKwh).put("covered_ms", total.coveredMs)
            .put("completed", state.tripEndedAtMs != null).put("energy_reason", leg.unavailableReason ?: JSONObject.NULL)
    }

    private fun lastTripReport(language: TelegramTemplateLanguage,
        latestTrip: () -> com.bydcollector.collector.data.trips.TripSession?): JSONObject? {
        val cached = state.lastCommandTripJson?.let(::JSONObject)
            ?: return latestTrip()?.let { completedCommandTripReport(it, language) }
        val values = cached.getJSONObject("variables")
        if (!cached.has("session_id")) {
            // Only a still-bound, completed park can identify an older unkeyed cache.
            val power = state.powerSession ?: return cached
            val parked = state.bootTotalEndedAtMs ?: return cached
            if (state.tripId != null || state.pendingPowerOffLocationPowerSessionId != power.id ||
                state.pendingPowerOffLocationTripId == null || state.bootTotalStartedAtMs != power.startedAtMs ||
                values.optString("total_start_time") != formatLocalTime(power.startedAtMs) ||
                values.optString("time") != formatTime(parked)) return cached
            cached.put("session_id", power.id).put("total_start_ms", power.startedAtMs).put("total_end_ms", parked)
            power.distance.end?.takeIf { power.distance.endUsable && power.distance.error == null &&
                it.source.bootId == power.boundary?.bootId && it.source.wallMs <= parked }?.let {
                cached.put("end_km", it.km)
            }
        }
        if (listOf("total_soc_start", "total_soc_end", "total_distance_km", "total_net_kwh")
                .none { values.optString(it) == "n/a" }) return cached
        val session = latestTrip()?.takeIf { it.tripId == cached.getString("session_id") } ?: return cached
        val start = TripTime.instant(session.startedAt)?.toEpochMilli() ?: return cached
        val end = session.endedAt?.let { TripTime.instant(it)?.toEpochMilli() } ?: return cached
        val parked = cached.optLong("total_end_ms", -1L)
        if (start != cached.optLong("total_start_ms", -1L) || parked !in start..end) return cached
        val proof = session.counterCoverage ?: return cached
        if (proof.socStartKnown && values.optString("total_soc_start") == "n/a")
            values.put("total_soc_start", formatNumber(validSoc(session.startSoc)))
        // The stored OFF may be much later than P. Never extend a parked report to OFF.
        if (parked == end) {
            val complete = completedCommandTripReport(session, language).getJSONObject("variables")
            if (proof.socEndKnown == true && values.optString("total_soc_end") == "n/a")
                values.put("total_soc_end", complete.getString("total_soc_end"))
            if (proof.odometerEndKnown == true && values.optString("total_distance_km") == "n/a")
                values.put("total_distance_km", complete.getString("total_distance_km"))
            if (values.optString("total_net_kwh") == "n/a" && complete.getString("total_net_kwh") != "n/a") {
                listOf("total_discharged_kwh", "total_regenerated_kwh", "total_net_kwh", "total_energy_kwh",
                    "total_driving_kwh", "total_compressor_kwh",
                    "total_partial", "total_partial_warning", "total_partial_average",
                    "total_net_kwh_per_100km", "total_avg_kwh_per_100km")
                    .forEach { values.put(it, complete.getString(it)) }
            }
        }
        if (proof.odometerStartKnown && "odometer_reset" !in session.quality) {
            val distance = if (parked == end && proof.odometerEndKnown == true && "odometer_end_missing" !in session.quality)
                session.distanceKm else nonNegativeDelta(cached.optDoubleOrNull("end_km"), session.startOdometerKm)
            if (distance != null && distance in 0.0..2_000.0 && values.optString("total_distance_km") == "n/a")
                values.put("total_distance_km", formatNumber(distance))
            if (distance != null && distance in 0.0..2_000.0 && values.optString("total_distance_km") == formatNumber(distance)) {
                val net = cached.optDoubleOrNull("net_kwh") ?: session.netKwh.takeIf { parked == end }
                if (values.optString("total_partial") == "false" && net != null) {
                    values.put("total_net_kwh_per_100km", formatConsumption(net, distance))
                    values.put("total_avg_kwh_per_100km", formatConsumption(net, distance))
                } else if (cached.optLong("covered_ms", 0L) > 0 && net != null) {
                    values.put("total_partial_average", TelegramEnergyMetrics(netKwh = net, partial = true,
                        coveredMs = cached.getLong("covered_ms")).partialAverage(distance))
                }
            }
        }
        return cached
    }

    /** Use only the detector inputs behind the confirmed state, never a timer or an unrelated poll. */
    private fun chargingObservationTime(source: ChargingEvidenceSource): Long? {
        fun latest(keys: List<String>): Long? {
            var time = 0L
            for (key in keys) {
                val cursor = state.rawSourceInputs[key] ?: return null
                if (!cursor.valid || cursor.stamp.bootId != state.detectorTiming.bootId) return null
                time = maxOf(time, cursor.stamp.wallMs)
            }
            return time.takeIf { it > 0L }
        }
        val gun = NormalizedFieldCatalog.chargeGunConnected.sourceKeys
        val bms = NormalizedFieldCatalog.chargingBatteryDeviceState.sourceKeys
        val power = NormalizedFieldCatalog.batteryChargePower.sourceKeys
        return when (source) {
            ChargingEvidenceSource.PRIMARY_DISCONNECTED -> latest(gun)
            ChargingEvidenceSource.BMS_CHARGING -> maxOf(latest(gun) ?: return null, latest(bms) ?: return null)
            ChargingEvidenceSource.BMS_FINISHED -> maxOf(latest(bms) ?: return null, latest(power) ?: return null)
            ChargingEvidenceSource.PRIMARY_POWER, ChargingEvidenceSource.PRIMARY_LOW_POWER ->
                maxOf(latest(gun) ?: return null, latest(power) ?: return null)
            ChargingEvidenceSource.UNKNOWN -> null
        }
    }

    internal fun commandForecast(): ChargingEtaResult? = commandEta?.result

    internal fun commandChargingReport(soc: Double?, remaining: Double?, power: Double?, language: TelegramTemplateLanguage,
        confirmed: Boolean? = state.chargingActive.takeIf { state.chargingEvidenceKnown }): Map<String, String> {
        val values = chargingProgressVariables(state.lastSuccessfulPollAtMs ?: 0L, soc, remaining, power, language, commandEta)
            .mapValues { (key, value) -> if ((confirmed != true || state.chargingSessionId == null) && key.startsWith("charge_") && key != "charge_type") "n/a" else value }
            .toMutableMap()
        val uk = language == TelegramTemplateLanguage.UK
        val activeSession = confirmed == true && state.chargingSessionId != null
        values["omit_current"] = (!state.chargingProgressCreatedInSession).toString()
        fun section(percentKey: String, energyKey: String, durationKey: String, started: Long?, title: String, durationTitle: String): String {
            if (!activeSession || started == null) {
                // Automatic progress can fall back to session time. A command needs an actual baseline.
                values[percentKey] = "n/a"
                values[energyKey] = "n/a"
                values[durationKey] = "n/a"
                return ""
            }
            val deltas = buildList {
                values[percentKey]?.takeUnless { it == "n/a" || it == "—" }?.let { add("+$it%") }
                values[energyKey]?.takeUnless { it == "n/a" || it == "—" }?.let { add("+$it ${if (uk) "кВт·год" else "kWh"}") }
            }
            return buildList {
                if (deltas.isNotEmpty()) add("$title: ${deltas.joinToString(" / ")}")
                add("$durationTitle: ${values.getValue(durationKey)}")
            }.joinToString("\n")
        }
        values["charge_step_summary"] = section("charge_step_added_percent", "charge_step_added_kwh", "charge_step_duration",
            state.chargingStepStartedAtMs.takeIf { state.chargingProgressBaselineSoc != null || state.chargingProgressBaselineEnergyKwh != null },
            if (uk) "📈 За крок" else "📈 This step", if (uk) "⏱️ Час кроку" else "⏱️ Step time")
        values["charge_session_summary"] = section("charge_added_percent", "charge_added_kwh", "charge_duration",
            state.chargingStartedAtMs, if (uk) "📊 За сесію" else "📊 Session total", if (uk) "⏱️ Час сесії" else "⏱️ Session time")
        values["charge_forecast"] = if (activeSession && commandEta?.result?.roundedUpMinutes != null && commandEta?.result?.finishAtWallMs != null)
            "${if (uk) "⏳ Заряд до 100%" else "⏳ Time to 100%"}: ${values.getValue("charge_time_to_full")}\n" +
                "${if (uk) "🏁 Повний заряд об" else "🏁 Full charge at"}: ${values.getValue("charge_full_time")}" else ""
        return values
    }

    private fun chargingVariables(
        nowMs: Long,
        soc: Double?,
        remainingEnergy: Double?,
        batteryPower: Double?,
        language: TelegramTemplateLanguage
    ): Map<String, String> {
        val startSoc = state.chargingStartSoc.takeIf { state.chargingStartBoundary != null }
        val startEnergy = state.chargingStartEnergyKwh.takeIf { state.chargingStartBoundary != null }
        val addedPercent = nonNegativeDelta(soc, startSoc)
        val addedEnergy = nonNegativeDelta(remainingEnergy, startEnergy)
        return mapOf(
            "soc" to formatNumber(soc),
            "battery_power_kw" to formatNumber(batteryPower),
            "charge_added_percent" to formatNumber(addedPercent),
            "charge_added_kwh" to formatNumber(addedEnergy),
            "charge_duration" to formatChargeDuration(nowMs - (state.chargingStartedAtMs ?: nowMs), language),
            "charge_start_time" to formatLocalTime(state.chargingStartedAtMs),
            "charge_end_time" to formatLocalTime(nowMs),
            "charge_duration_hhmm" to formatChargeDurationHhmm(nowMs - (state.chargingStartedAtMs ?: nowMs)),
            "time" to formatTime(nowMs)
        )
    }

    private fun chargeSummaryVariables(
        nowMs: Long,
        soc: Double?,
        remainingEnergy: Double?,
        batteryPower: Double?,
        range: Double?,
        language: TelegramTemplateLanguage
    ) = chargingVariables(nowMs, soc, remainingEnergy, batteryPower, language) + mapOf(
        "remaining_energy_kwh" to formatNumber(remainingEnergy),
        "range_km" to formatNumber(range)
    )

    private fun chargingProgressVariables(
        nowMs: Long,
        soc: Double?,
        remainingEnergy: Double?,
        batteryPower: Double?,
        language: TelegramTemplateLanguage,
        eta: ChargingEtaPresentation? = null
    ): Map<String, String> {
        return chargingVariables(nowMs, soc, remainingEnergy, batteryPower, language) + mapOf(
            "charge_step_added_percent" to formatNumber(
                nonNegativeDelta(soc, state.chargingProgressBaselineSoc)
            ),
            "charge_step_added_kwh" to formatNumber(
                nonNegativeDelta(remainingEnergy, state.chargingProgressBaselineEnergyKwh)
            ),
            "charge_step_duration" to formatChargeDuration(
                nowMs - (state.chargingStepStartedAtMs ?: state.chargingStartedAtMs ?: nowMs),
                language
            ),
            "charge_type" to formatTelegramChargeType(eta?.chargeType, language),
            "charge_time_to_full" to formatEtaDuration(eta?.result?.roundedUpMinutes, language),
            "charge_full_time" to formatEtaFullTime(eta?.result?.finishAtWallMs)
        )
    }

    private fun advanceChargingProgressBaseline(nowMs: Long, soc: Double?, remainingEnergy: Double?) {
        state = state.copy(
            chargingProgressBaselineSoc = soc?.takeIf { it.isFinite() && it >= 0.0 },
            chargingProgressBaselineEnergyKwh = remainingEnergy?.takeIf { it.isFinite() && it >= 0.0 },
            chargingStepStartedAtMs = nowMs
        )
    }

    private fun observeTripEnergyCounter(value: Double?, invalidateMissing: Boolean = false): Boolean {
        val current = value?.takeIf { it.isFinite() && it >= 0.0 } ?: run {
            if (invalidateMissing && state.tripId != null) state = state.copy(tripEnergyContinuous = false)
            return false
        }
        val previous = state.lastTripEnergyCounterKwh
            ?: state.tripEndEnergyKwh
            ?: state.tripStartEnergyKwh
        val accumulated = state.tripAccumulatedEnergyKwh
            ?: state.tripId?.let { nonNegativeDelta(previous, state.tripStartEnergyKwh) }
        val update = TripMetrics.advanceEnergyCounter(
            accumulatedKwh = accumulated,
            lastCounterKwh = previous,
            currentCounterKwh = current,
            resetToleranceKwh = TRIP_ENERGY_RESET_TOLERANCE_KWH
        )
        state = state.copy(
            tripAccumulatedEnergyKwh = update.accumulatedKwh.takeIf { state.tripId != null },
            tripEnergyContinuous = state.tripEnergyContinuous && !update.resetObserved,
            lastTripEnergyCounterKwh = update.lastCounterKwh
        )
        return update.resetObserved
    }

    private fun currentTripEnergy(): Double? = (state.tripAccumulatedEnergyKwh
        ?: nonNegativeDelta(state.tripEndEnergyKwh, state.tripStartEnergyKwh))
        .takeIf { state.tripStartEnergyKwh != null && state.tripEnergyContinuous }

    private fun recoverLegEnergy(snapshot: EnergySnapshot?) {
        if (state.tripId == null) return
        if (state.tripStartEnergyPoint == null) state.tripDistance.boundary?.let { boundary ->
            energyAtBoundary(snapshot, boundary).compatibleWithActiveLeg()?.let {
                state = state.copy(tripStartEnergyPoint = it, tripPowerSessionId = it.powerSessionId)
            }
        }
        if (state.tripEndEnergyPoint == null) state.tripEndEnergyBoundary?.let { boundary ->
            energyAtBoundary(snapshot, boundary).compatibleWithActiveLeg()?.let {
                state = state.copy(tripEndEnergyPoint = it)
            }
        }
        // Only a finished leg may use interior measurements. Keep their real timestamps in evidence.
        val start = state.tripDistance.boundary ?: return
        val end = state.tripEndEnergyBoundary ?: return
        if (start.bootId != end.bootId || start.elapsedMs >= end.elapsedMs) return
        val session = state.tripPowerSessionId ?: state.tripStartEnergyPoint?.powerSessionId
            ?: state.tripEndEnergyPoint?.powerSessionId ?: state.powerSession?.id ?: return
        fun edge(first: Boolean) = TelegramEnergyPoint.fromSnapshot(
            measuredEnergyEdge(session, start.bootId, start.elapsedMs, end.elapsedMs, first)
        )?.takeIf { it.sourceBootId == start.bootId && it.powerSessionId == session &&
            it.sourceElapsedMs > start.elapsedMs && it.sourceElapsedMs < end.elapsedMs }
        if (state.tripStartEnergyPoint?.baselineDischargedKwh() == null) edge(true)?.let {
            state = state.copy(tripStartEnergyPoint = it, tripPowerSessionId = session)
        }
        if (state.tripEndEnergyPoint?.dischargedKwh == null) edge(false)?.let {
            state = state.copy(tripEndEnergyPoint = it.copy(energyPartial = true))
        }
    }

    private fun reportedLegMetrics(end: TelegramEnergyPoint?): TelegramEnergyMetrics {
        val start = state.tripStartEnergyPoint
        val result = energyLegMetrics(start, end)
        if (start == null || end == null || result.unavailableReason != null) return result
        val missingStart = state.tripDistance.boundary?.let { it.elapsedMs != start.sourceElapsedMs || it.bootId != start.sourceBootId }
        val missingEnd = state.tripEndEnergyBoundary?.let { it.elapsedMs != end.sourceElapsedMs || it.bootId != end.sourceBootId }
        return if (missingStart == true || missingEnd == true) result.copy(partial = true, uncoveredMs = null) else result
    }

    private fun energyAtBoundary(
        snapshot: EnergySnapshot?,
        boundary: NormalizedSourceStamp,
        consultHistory: Boolean = true
    ): TelegramEnergyPoint? {
        val session = state.tripPowerSessionId ?: state.tripStartEnergyPoint?.powerSessionId
            ?: state.powerSession?.id ?: snapshot?.powerSessionId ?: state.powerEnergyPoint?.powerSessionId
            ?: return null
        val current = snapshot?.takeIf { it.powerSessionId == session && it.sourceBootId == boundary.bootId }
        val previous = state.powerEnergyPoint?.takeIf {
            it.powerSessionId == session && it.sourceBootId == boundary.bootId
        }
        val point = TelegramEnergyPoint.fromSnapshot(current?.atBoundary(boundary.bootId, boundary.elapsedMs))
            ?: previous?.takeIf { it.sourceElapsedMs == boundary.elapsedMs }
            ?: if (consultHistory) {
                val through = maxOf(boundary.elapsedMs, current?.sourceElapsedMs ?: 0L, previous?.sourceElapsedMs ?: 0L)
                TelegramEnergyPoint.fromSnapshot(retainedEnergyAtBoundary(session, boundary.bootId, boundary.elapsedMs, through))
            } else null
        return point?.copy(observedAt = java.time.Instant.ofEpochMilli(boundary.wallMs).toString())
    }

    private fun observeEnergySnapshot(
        snapshot: EnergySnapshot?,
        allowInactive: Boolean
    ): TelegramEnergyPoint? {
        val point = TelegramEnergyPoint.fromSnapshot(snapshot) ?: return null
        val activeLegSession = state.tripPowerSessionId
            ?: state.tripStartEnergyPoint?.powerSessionId
            ?: state.powerEnergyPoint?.powerSessionId
        val belongsToActiveLeg = state.tripId != null && activeLegSession == point.powerSessionId
        if (snapshot?.active == false && state.tripId != null && activeLegSession != null && !belongsToActiveLeg) {
            return null
        }
        if (!allowInactive && snapshot?.active != true && !belongsToActiveLeg) return null

        val previous = state.powerEnergyPoint
        if (previous != null && previous.powerSessionId != point.powerSessionId && state.tripId == null) {
            clearPowerSessionTotals()
            clearPendingPowerOffLocation()
        }
        if (previous != null && previous.powerSessionId == point.powerSessionId) {
            if (previous.snapshotId == point.snapshotId) return previous
            if (previous.sourceBootId == point.sourceBootId && point.sourceElapsedMs <= previous.sourceElapsedMs) {
                return null
            }
        }

        state = if (previous != null && previous.powerSessionId != point.powerSessionId && state.tripId != null) {
            state.copy(
                powerEnergyPoint = point,
                tripStartEnergyPoint = null,
                tripEndEnergyPoint = null,
                tripEndPowerSession = null,
                tripEndEnergyBoundary = null
            )
        } else {
            state.copy(powerEnergyPoint = point)
        }
        return point
    }

    private fun TelegramEnergyPoint?.compatibleWithActiveLeg(): TelegramEnergyPoint? {
        val point = this ?: return null
        val expectedSession = state.tripStartEnergyPoint?.powerSessionId
            ?: state.tripPowerSessionId
                ?: state.powerSession?.id
                ?: state.powerEnergyPoint?.takeIf { it.sourceBootId == point.sourceBootId }?.powerSessionId
            ?: return null
        return point.takeIf { it.powerSessionId == expectedSession }
    }

    private fun clearPowerSessionTotals() {
        state = state.copy(
            powerSession = null,
            awaitingInitialTripGear = false,
            bootStartSoc = null,
            bootEndSoc = null,
            bootTotalDistanceKm = 0.0,
            bootTotalDistanceComplete = true,
            bootTotalEnergyKwh = 0.0,
            bootTotalEnergyComplete = true,
            tripEnergyContinuous = true,
            bootTotalDurationMs = 0L,
            tripSummaryCreatedInPowerSession = false,
            bootTotalStartedAtMs = null,
            bootTotalEndedAtMs = null,
            lastTripEnergyCounterKwh = null,
            powerEnergyPoint = null,
            tripStartEnergyPoint = null,
            tripEndEnergyPoint = null,
            tripEndPowerSession = null,
            tripEndEnergyBoundary = null
        )
    }

    private fun addIfEnabled(
        events: MutableList<TelegramDetectedEvent>,
        config: TelegramEventConfig,
        type: TelegramEventType,
        dedupeKey: String,
        variables: Map<String, String>,
        textSuffix: String? = null,
        locationOnly: Boolean = false,
        waitsForSummaryKey: String? = null,
        occurredAtMs: Long? = null,
        sourceIdentity: String? = null,
        chargingEtaDiagnosticDetail: String? = null,
        omitCurrent: Boolean = false,
        tripEnergyEvidence: JSONObject? = null
    ) {
        if (type in config.enabledEvents) {
            val fullTripSummary = type == TelegramEventType.TRIP_SUMMARY && !locationOnly
            val firstSummary = fullTripSummary && !state.tripSummaryCreatedInPowerSession
            val firstProgress = type == TelegramEventType.CHARGING_PROGRESS && !state.chargingProgressCreatedInSession
            val hideCurrent = fullTripSummary && (omitCurrent || firstSummary)
            events += TelegramDetectedEvent(
                type = type,
                dedupeKey = dedupeKey,
                variables = variables,
                textSuffix = textSuffix,
                omitCurrent = hideCurrent || firstProgress,
                locationOnly = locationOnly,
                waitsForSummaryKey = waitsForSummaryKey,
                occurredAtMs = occurredAtMs,
                sourceIdentityHash = sourceIdentity?.let(::diagnosticSha256),
                chargingEtaDiagnosticDetail = chargingEtaDiagnosticDetail,
                tripEnergyEvidence = tripEnergyEvidence?.put("report_ref", diagnosticSha256(dedupeKey))
                    ?.put("detector_wall_ms", state.detectorTiming.evaluatedWallMs)
                    ?.put("trigger_wall_ms", occurredAtMs ?: JSONObject.NULL)
                        ?.put("partial", variables["total_partial"] == "true" ||
                            (!hideCurrent && variables["trip_partial"] == "true"))
                    ?.put("blocks", when {
                        firstSummary -> "total_only_first"
                        hideCurrent -> "total_only_no_new_leg"
                        else -> "current_and_total"
                    })
            )
            if (firstProgress) state = state.copy(chargingProgressCreatedInSession = true)
            if (fullTripSummary) state = state.copy(tripSummaryCreatedInPowerSession = true,
                detectorTiming = state.detectorTiming.copy(reportedPowerSessionId =
                    state.powerSession?.id ?: state.tripPowerSessionId ?: state.powerEnergyPoint?.powerSessionId
                        ?: state.detectorTiming.reportedPowerSessionId))
        }
    }

    private fun persistedResult(
        events: List<TelegramDetectedEvent>,
        nowMs: Long,
        force: Boolean,
        config: TelegramEventConfig,
        locationEligibilityReason: String? = null
    ): TelegramEventResult {
        val persist = force || events.isNotEmpty()
        if (persist) state = state.copy(lastPersistedAtMs = nowMs)
        return TelegramEventResult(
            state = state,
            events = events,
            shouldPersist = persist,
            nextWakeAtMs = nextDetectorDeadlineAtMs(),
            locationEligibilityReason = locationEligibilityReason
        )
    }

    fun nextDetectorDeadlineAtMs(): Long? = state.detectorTiming.let { timing ->
        timing.pending.values.minOfOrNull { timing.evaluatedWallMs + (it.elapsedMs - timing.evaluatedElapsedMs).coerceAtLeast(0L) }
    }

    private fun Map<String, NormalizedObservation>.number(key: String): Double? = get(key)?.value?.number
    private fun Map<String, NormalizedObservation>.text(key: String): String? = get(key)?.value?.text
    private fun Map<String, NormalizedObservation>.bool(key: String): Boolean? = get(key)?.value?.bool

    companion object {
        private const val PARK = "P"
        private const val CONFIRMATION_MS = 1_000L
        private const val CABLE_DISCONNECT_CONFIRM_MS = 3_000L
        private const val FULL_SOC_THRESHOLD = 99.5
        private const val CHARGING_POWER_THRESHOLD_KW = 0.5
        private const val CHARGING_LOW_POWER_CONFIRM_MS = 60_000L
        private const val MAX_ETA_POWER_SAMPLE_GAP_MS = 5_000L
        private const val BMS_CHARGING = "charging"
        private const val BMS_FINISHED = "finished"
        private const val LOW_VOLTAGE_CONFIRM_MS = 60_000L
        private const val LOW_VOLTAGE_HYSTERESIS = 0.3
        private const val STATE_HEARTBEAT_MS = 30_000L
        private const val ODOMETER_KEY = "statistic_1014_1246765072_5"
        private const val MIN_TRIP_SOC_DELTA_PERCENT = 1.0
        private const val MIN_TRIP_DISTANCE_KM = 0.1
        private const val MIN_TRIP_ENERGY_KWH = 0.1
        private const val TRIP_ENERGY_RESET_TOLERANCE_KWH = 0.1
    }

    private fun updateChargingEtaHistory(
        input: TelegramOrderedPollInput,
        observations: List<NormalizedObservation>,
        currentBootId: String,
        cycleElapsedMs: Long,
        chargeType: ChargingType,
        batteryChargePower: Double?,
        confirmedActive: Boolean,
        evidenceActive: Boolean,
        paused: Boolean
    ): String? {
        val sessionId = state.chargingSessionId
        if (sessionId == null) {
            val hadHistory = chargingEtaSession != null
            if (hadHistory) clearChargingEtaHistory()
            return if (hadHistory) "inactive" else null
        }
        if (!paused && !evidenceActive) {
            val hadHistory = chargingEtaSession != null
            clearChargingEtaHistory()
            return if (hadHistory) "inactive" else null
        }
        val session = ChargingEtaSessionId(currentBootId, sessionId)
        val previousSession = chargingEtaSession
        val previousType = chargingEtaType
        val wasPaused = chargingEtaPaused
        var transitionReason = when {
            previousSession == null -> "session_started"
            previousSession.bootId != session.bootId -> "boot_changed"
            previousSession.sessionId != session.sessionId -> "session_changed"
            previousType != chargeType -> "type_changed"
            paused && !wasPaused -> "paused"
            !paused && wasPaused -> "resumed"
            else -> null
        }
        if (chargingEtaSession != session || chargingEtaType != chargeType) {
            resetChargingEtaHistory(session, chargeType)
        }
        if (paused) {
            if (!chargingEtaPaused) resetChargingEtaHistory(session, chargeType)
            chargingEtaPaused = true
            return transitionReason
        }
        if (chargingEtaPaused) {
            if (evidenceActive && confirmedActive) resetChargingEtaHistory(session, chargeType)
            else chargingEtaLastPowerElapsedMs = null
        }
        chargingEtaPaused = false

        if (!confirmedActive) return transitionReason

        if (input.hasCurrentBoot("battery_charge_power_kw")) {
            input.latestAcceptedStamp("battery_charge_power_kw")?.let { stamp ->
                val previousPowerElapsedMs = chargingEtaLastPowerElapsedMs
                val continuous = input.hasContinuousSource("battery_charge_power_kw")
                if (!continuous && previousPowerElapsedMs != null && stamp.elapsedMs - previousPowerElapsedMs > MAX_ETA_POWER_SAMPLE_GAP_MS) {
                    chargingEtaCalculator.invalidatePower(session)
                    transitionReason = transitionReason ?: "gap"
                }
                if (chargingEtaCalculator.addPowerSample(session, stamp.elapsedMs, batteryChargePower, continuous)) {
                    chargingEtaLastPowerElapsedMs = stamp.elapsedMs
                }
            }
        }

        if (input.hasCurrentBoot("charging_time_remaining")) {
            val timeObservation = observations.firstOrNull { it.field.fieldKey == "charging_time_remaining" }
            val minuteKey = input.sourceKeys("charging_time_remaining").getOrNull(1)
            val minuteStamp = minuteKey?.let { input.inputs[it]?.stamp }
            if (minuteStamp?.bootId == currentBootId) {
                val parts = if (timeObservation?.quality == NormalizedQuality.OK) {
                    timeObservation.value.text?.split(':')
                } else {
                    null
                }
                chargingEtaCalculator.observeOem(
                    session = session,
                    evaluatedElapsedMs = cycleElapsedMs,
                    minuteSourceElapsedMs = minuteStamp.elapsedMs,
                    cycleSourceElapsedMs = cycleElapsedMs,
                    sourceWallMs = minuteStamp.wallMs,
                    hours = parts?.getOrNull(0)?.toIntOrNull() ?: -1,
                    minutes = parts?.getOrNull(1)?.toIntOrNull() ?: -1,
                    continuous = input.hasContinuousSource("charging_time_remaining")
                )
            }
        }
        return transitionReason
    }

    private fun chargingEtaPresentation(
        input: TelegramOrderedPollInput,
        currentBootId: String,
        cycleElapsedMs: Long,
        soc: Double?,
        remainingEnergy: Double?,
        batteryChargePower: Double?,
        previousRemainingEnergy: Double?,
        previousRemainingEnergyStamp: NormalizedSourceStamp?,
        chargeType: ChargingType,
        selection: ChargingEtaSelection,
        active: Boolean,
        paused: Boolean
    ): ChargingEtaPresentation {
        val session = chargingEtaSession
        val socStamp = input.sourceStamp("soc")
            ?.takeIf { it.bootId == currentBootId && it.elapsedMs <= cycleElapsedMs && input.hasCurrentBoot("soc") }
        val currentEnergyStamp = input.sourceStamp("battery_remaining_energy_kwh", freshOnly = false)
            ?.takeIf { it.bootId == currentBootId && input.hasCurrentBoot("battery_remaining_energy_kwh") }
        val useCurrentEnergy = currentEnergyStamp != null && socStamp != null &&
            currentEnergyStamp.elapsedMs <= socStamp.elapsedMs
        val energyStamp = if (useCurrentEnergy) currentEnergyStamp else previousRemainingEnergyStamp
            ?.takeIf {
                it.bootId == currentBootId && socStamp != null && it.elapsedMs <= socStamp.elapsedMs
            }
        val energy = if (useCurrentEnergy) remainingEnergy else previousRemainingEnergy
        val result = if (session != null && socStamp != null && chargingEtaType == chargeType) {
            chargingEtaCalculator.estimate(
                ChargingEtaInput(
                    session = session,
                    // Check power, remaining energy, and OEM freshness at the SOC event.
                    nowElapsedMs = socStamp.elapsedMs,
                    measuredAtElapsedMs = socStamp.elapsedMs,
                    measuredAtWallMs = socStamp.wallMs,
                    socPct = soc,
                    remainingEnergyKwh = energy,
                    remainingEnergySourceElapsedMs = energyStamp?.elapsedMs,
                    chargeType = chargeType,
                    selection = selection,
                    chargingActive = active,
                    paused = paused,
                    remainingEnergyContinuous = input.hasContinuousSource("battery_remaining_energy_kwh") &&
                        energyStamp?.sourceEpoch != null && energyStamp.generatorId == currentEnergyStamp?.generatorId
                )
            )
        } else {
            null
        }
        return ChargingEtaPresentation(chargeType, selection, result)
    }

    private fun resetChargingEtaHistory(session: ChargingEtaSessionId, chargeType: ChargingType) {
        chargingEtaCalculator = ChargingEtaCalculator()
        chargingEtaCalculator.beginSession(session)
        chargingEtaSession = session
        chargingEtaType = chargeType
        chargingEtaPaused = false
        chargingEtaLastPowerElapsedMs = null
    }

    private fun clearChargingEtaHistory() {
        commandEta = null
        chargingEtaCalculator = ChargingEtaCalculator()
        chargingEtaSession = null
        chargingEtaType = null
        chargingEtaPaused = false
        chargingEtaLastPowerElapsedMs = null
    }

    private fun chargingEtaStateDiagnosticDetail(
        reason: String,
        chargeType: ChargingType,
        selection: ChargingEtaSelection,
        soc: Double?,
        powerKw: Double?
    ): String = buildString {
        append("eta_source=none eta_selection=").append(selection.name.lowercase())
        append(" eta_type=").append(chargeType.name.lowercase())
        append(" eta_reason=").append(reason)
        append(" soc_pct=").append(formatNumber(soc))
        append(" instant_power_kw=").append(formatNumber(powerKw))
        append(" eta_seconds=unknown eta_minutes=unknown eta_profile=")
        append(if (chargeType == ChargingType.DC) DcChargingProfile.FROZEN_VERSION else "none")
    }

    private fun etaSelection(type: ChargingType, config: TelegramEventConfig): ChargingEtaSelection =
        if (type == ChargingType.DC) config.dcEtaSelection else config.acEtaSelection

    private data class ChargingEtaPresentation(
        val chargeType: ChargingType,
        val selection: ChargingEtaSelection,
        val result: ChargingEtaResult?
    ) {
        fun diagnosticDetail(soc: Double?, powerKw: Double?): String = buildString {
            append("eta_source=").append(result?.source?.name?.lowercase() ?: "none")
            append(" eta_selection=").append(selection.name.lowercase())
            append(" eta_type=").append(chargeType.name.lowercase())
            append(" eta_reason=").append(
                result?.unavailableReason?.name?.lowercase()
                    ?: result?.fallbackReason?.name?.lowercase()
                    ?: if (result?.available == true) "available" else "missing_source_stamp"
            )
            append(" soc_pct=").append(formatNumber(soc))
            append(" instant_power_kw=").append(formatNumber(powerKw))
            append(" window_power_kw=").append(formatNumber(result?.calculationPowerKw))
            append(" eta_seconds=").append(result?.seconds?.let { String.format(Locale.US, "%.1f", it) } ?: "unknown")
            append(" eta_minutes=").append(result?.roundedUpMinutes ?: "unknown")
            append(" eta_profile=").append(result?.profileVersion ?: "none")
            append(" eta_measured_at_ms=").append(result?.measuredAtWallMs ?: "unknown")
            append(" eta_oem_source_at_ms=").append(result?.sourceObservedAtWallMs ?: "unknown")
        }
    }

    private data class ChargingEvidence(
        val active: Boolean?,
        val source: ChargingEvidenceSource
    )

    private enum class ChargingEvidenceSource(val key: String) {
        BMS_CHARGING("bms_charging"),
        BMS_FINISHED("bms_finished"),
        PRIMARY_POWER("primary_power"),
        PRIMARY_LOW_POWER("primary_low_power"),
        PRIMARY_DISCONNECTED("primary_disconnected"),
        UNKNOWN("unknown")
    }
}

private fun JSONObject.putNullable(key: String, value: Any?) {
    if (value == null) put(key, JSONObject.NULL) else put(key, value)
}

private fun JSONObject.optStringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key)

private fun JSONObject.optLongOrNull(key: String): Long? =
    if (!has(key) || isNull(key)) null else optLong(key)

private fun JSONObject.optIntOrNull(key: String): Int? =
    if (!has(key) || isNull(key)) null else optInt(key)

private fun JSONObject.optDoubleOrNull(key: String): Double? =
    if (!has(key) || isNull(key)) null else optDouble(key)

private fun JSONObject.optBooleanOrNull(key: String): Boolean? =
    if (!has(key) || isNull(key)) null else optBoolean(key)

private fun formatNumber(value: Double?): String {
    if (value == null || !value.isFinite()) return "n/a"
    val rounded = (value * 100.0).roundToInt() / 100.0
    return if (rounded % 1.0 == 0.0) rounded.toInt().toString() else rounded.toString()
}

private fun nonNegativeDelta(end: Double?, start: Double?): Double? {
    if (end == null || start == null || !end.isFinite() || !start.isFinite() || end < 0.0 || start < 0.0) return null
    return (end - start).takeIf { it >= 0.0 }
}

private fun nonNegativeMagnitude(end: Double?, start: Double?): Double? {
    if (end == null || start == null || !end.isFinite() || !start.isFinite()) return null
    return abs(end - start)
}

private fun meetsThreshold(value: Double, threshold: Double): Boolean =
    value + THRESHOLD_EPSILON >= threshold

private fun exceedsThreshold(value: Double, threshold: Double): Boolean =
    value - threshold > THRESHOLD_EPSILON

private const val THRESHOLD_EPSILON = 1e-9

private fun formatDuration(durationMs: Long): String {
    val totalMinutes = (durationMs.coerceAtLeast(0L) / 60_000L)
    return "%d:%02d".format(totalMinutes / 60L, totalMinutes % 60L)
}

private fun formatChargeDuration(durationMs: Long, language: TelegramTemplateLanguage): String {
    val totalMinutes = durationMs.coerceAtLeast(0L) / 60_000L
    val hours = totalMinutes / 60L
    val minutes = totalMinutes % 60L
    return when (language) {
        TelegramTemplateLanguage.UK -> buildString {
            if (hours > 0L) append("${hours}год")
            if (hours > 0L && minutes > 0L) append(' ')
            if (minutes > 0L || hours == 0L) append("${minutes}хв")
        }
        TelegramTemplateLanguage.EN -> buildString {
            if (hours > 0L) append("${hours}h")
            if (hours > 0L && minutes > 0L) append(' ')
            if (minutes > 0L || hours == 0L) append("${minutes}m")
        }
    }
}

private fun formatEtaDuration(totalMinutes: Long?, language: TelegramTemplateLanguage): String {
    if (totalMinutes == null || totalMinutes <= 0L) return "—"
    val days = totalMinutes / 1_440L
    val hours = totalMinutes % 1_440L / 60L
    val minutes = totalMinutes % 60L
    return when (language) {
        TelegramTemplateLanguage.UK -> listOfNotNull(
            days.takeIf { it > 0L }?.let { "${it}д" },
            hours.takeIf { it > 0L }?.let { "${it}год" },
            minutes.takeIf { it > 0L }?.let { "${it}хв" }
        ).joinToString(" ").ifEmpty { "1хв" }
        TelegramTemplateLanguage.EN -> listOfNotNull(
            days.takeIf { it > 0L }?.let { "${it}d" },
            hours.takeIf { it > 0L }?.let { "${it}h" },
            minutes.takeIf { it > 0L }?.let { "${it}m" }
        ).joinToString(" ").ifEmpty { "1m" }
    }
}

private fun formatEtaFullTime(timeMs: Long?): String = timeMs?.let {
    java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(java.util.Date(it))
} ?: "—"

private fun formatChargeDurationHhmm(durationMs: Long): String {
    val totalMinutes = durationMs.coerceAtLeast(0L) / 60_000L
    return "%02d:%02d".format(totalMinutes / 60L, totalMinutes % 60L)
}

private fun formatLocalTime(timeMs: Long?): String {
    return timeMs?.let {
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(it))
    } ?: "n/a"
}

private fun formatTime(timeMs: Long): String {
    return java.text.SimpleDateFormat("dd.MM.yyyy HH:mm", java.util.Locale.getDefault()).format(java.util.Date(timeMs))
}

private fun TripSession.reportEnergyMetrics() = TelegramEnergyMetrics(
    dischargedKwh, regeneratedKwh, netKwh, energyPartial == true,
    compressorKwh = compressorKwh.takeIf { energyPartial == false },
    coveredMs = energyCoveredMs, uncoveredMs = energyUncoveredMs
)

internal fun completedCommandTripReport(session: TripSession,
    language: TelegramTemplateLanguage): JSONObject {
    val start = TripTime.instant(session.startedAt)?.toEpochMilli()
    val end = session.endedAt?.let { TripTime.instant(it)?.toEpochMilli() }
    val coverage = session.counterCoverage
    val distance = session.distanceKm.takeIf { coverage?.odometerStartKnown == true &&
        coverage.odometerEndKnown != false && "odometer_end_missing" !in session.quality && "odometer_reset" !in session.quality }
    val metrics = session.reportEnergyMetrics()
    val startSoc = session.startSoc.takeIf { coverage?.socStartKnown == true }
    val endSoc = session.endSoc.takeIf { coverage?.socEndKnown != false && "soc_end_missing" !in session.quality }
    val duration = session.durationMs ?: if (start != null && end != null) (end - start).coerceAtLeast(0) else 0
    return JSONObject().put("variables", JSONObject(tripSummaryVariables(distance, session.netKwh, duration,
        distance, session.netKwh, duration, startSoc, endSoc, startSoc, endSoc,
        start, end, start, end, metrics, metrics, language, end ?: start ?: 0,
        distanceBoundsKnown = coverage?.odometerEndKnown == true)))
        .put("completed", true).put("omit_current", true)
}

private fun tripSummaryVariables(
    distance: Double?,
    energy: Double?,
    durationMs: Long,
    totalDistance: Double?,
    totalEnergy: Double?,
    totalDurationMs: Long,
    tripStartSoc: Double?,
    tripEndSoc: Double?,
    totalStartSoc: Double?,
    totalEndSoc: Double?,
    tripStartAtMs: Long?,
    tripEndAtMs: Long?,
    totalStartAtMs: Long?,
    totalEndAtMs: Long?,
    tripEnergyMetrics: TelegramEnergyMetrics,
    totalEnergyMetrics: TelegramEnergyMetrics,
    language: TelegramTemplateLanguage,
    nowMs: Long,
    distanceBoundsKnown: Boolean = true
): Map<String, String> = mapOf(
    "trip_partial" to tripEnergyMetrics.incomplete.toString(),
    "total_partial" to totalEnergyMetrics.incomplete.toString(),
    // Built-in presentation only. Keep the exact-only placeholders in custom templates unchanged.
    "trip_partial_warning" to tripEnergyMetrics.showPartialWarning.toString(),
    "total_partial_warning" to totalEnergyMetrics.showPartialWarning.toString(),
    "trip_partial_average" to tripEnergyMetrics.partialAverage(distance.takeIf { distanceBoundsKnown }),
    "total_partial_average" to totalEnergyMetrics.partialAverage(totalDistance.takeIf { distanceBoundsKnown }),
    "trip_distance_km" to formatNumber(distance),
    "trip_energy_kwh" to formatNumber(energy),
    "trip_avg_kwh_per_100km" to formatConsumption(energy.takeUnless { tripEnergyMetrics.incomplete }, distance),
    "trip_duration" to formatDuration(durationMs),
    "trip_start_time" to formatLocalTime(tripStartAtMs),
    "trip_end_time" to formatLocalTime(tripEndAtMs),
    "total_start_time" to formatLocalTime(totalStartAtMs),
    "total_end_time" to formatLocalTime(totalEndAtMs),
    "soc_start" to formatNumber(tripStartSoc),
    "soc_end" to formatNumber(tripEndSoc),
    "total_soc_start" to formatNumber(totalStartSoc),
    "total_soc_end" to formatNumber(totalEndSoc),
    "total_distance_km" to formatNumber(totalDistance),
    "total_energy_kwh" to formatNumber(totalEnergy),
    "total_avg_kwh_per_100km" to formatConsumption(totalEnergy.takeUnless { totalEnergyMetrics.incomplete }, totalDistance),
    "total_duration" to formatDuration(totalDurationMs),
    "trip_discharged_kwh" to formatNumber(tripEnergyMetrics.dischargedKwh),
    "trip_driving_kwh" to formatNumber(tripEnergyMetrics.drivingKwh),
    "trip_compressor_kwh" to formatNumber(tripEnergyMetrics.confirmedCompressorKwh),
    "trip_regenerated_kwh" to formatNumber(tripEnergyMetrics.regeneratedKwh),
    "trip_net_kwh" to formatNumber(tripEnergyMetrics.netKwh),
    "trip_net_kwh_per_100km" to formatConsumption(tripEnergyMetrics.netKwh.takeUnless { tripEnergyMetrics.incomplete }, distance),
    "total_discharged_kwh" to formatNumber(totalEnergyMetrics.dischargedKwh),
    "total_driving_kwh" to formatNumber(totalEnergyMetrics.drivingKwh),
    "total_compressor_kwh" to formatNumber(totalEnergyMetrics.confirmedCompressorKwh),
    "total_regenerated_kwh" to formatNumber(totalEnergyMetrics.regeneratedKwh),
    "total_net_kwh" to formatNumber(totalEnergyMetrics.netKwh),
    "total_net_kwh_per_100km" to formatConsumption(totalEnergyMetrics.netKwh.takeUnless { totalEnergyMetrics.incomplete }, totalDistance),
    "time" to formatTime(nowMs)
)

private fun formatConsumption(energy: Double?, distance: Double?): String =
    if (distance == 0.0) "-" else formatNumber(TripMetrics.averageConsumptionKwhPer100Km(energy, distance))

private data class TelegramEnergyMetrics(
    val dischargedKwh: Double? = null,
    val regeneratedKwh: Double? = null,
    val netKwh: Double? = null,
    val partial: Boolean = false,
    val unavailableReason: String? = null,
    val coveredMs: Long? = null,
    val uncoveredMs: Long? = null,
    val compressorKwh: Double? = null
) {
    val incomplete get() = partial || unavailableReason != null || netKwh == null
    val confirmedCompressorKwh get() = compressorKwh?.takeIf {
        it.isFinite() && it >= 0.0 && dischargedKwh != null && !incomplete && uncoveredMs == 0L && (coveredMs ?: 0L) > 0L
    }
    val drivingKwh get() = confirmedCompressorKwh?.let { requireNotNull(dischargedKwh) - it }

    val showPartialWarning: Boolean get() {
        if (!incomplete) return false
        if (unavailableReason != null || netKwh == null || coveredMs == null || coveredMs <= 0L) return true
        // A partial flag without a measurable gap cannot establish a reliable percentage.
        if (uncoveredMs == null || uncoveredMs <= 0L) return true
        // covered / (covered + missing) >= 98% iff missing <= covered / 49.
        // Integer division avoids rounding a value just below the threshold up to 98%.
        return uncoveredMs > coveredMs / 49L
    }

    fun partialAverage(completeKm: Double?): String {
        if (!partial || unavailableReason != null || (coveredMs ?: 0L) <= 0L) return ""
        return TripMetrics.averageConsumptionKwhPer100Km(netKwh, completeKm)?.let(::formatNumber).orEmpty()
    }
}

private fun energyTotalMetrics(
    point: TelegramEnergyPoint?,
    expectedPowerSessionId: String?,
    session: TelegramPowerSession?
): TelegramEnergyMetrics {
    point ?: return TelegramEnergyMetrics()
    if (expectedPowerSessionId != null && point.powerSessionId != expectedPowerSessionId) {
        return TelegramEnergyMetrics()
    }
    val discharged = point.dischargedKwh ?: return TelegramEnergyMetrics()
    val regenerated = point.regeneratedKwh ?: return TelegramEnergyMetrics()
    // Old queued checkpoints may label an unaccounted interval as complete.
    // Only compare monotonic boundaries of the same power session and boot.
    val start = session?.takeIf { it.id == point.powerSessionId }?.boundary
    val elapsed = start?.takeIf { it.bootId == point.sourceBootId }?.let { point.sourceElapsedMs - it.elapsedMs }
    val gap = reportGapMs(point.energyCoveredMs, point.energyUncoveredMs, point.energyExcludedMs, elapsed)
    return TelegramEnergyMetrics(
        dischargedKwh = discharged,
        regeneratedKwh = regenerated,
        netKwh = discharged - regenerated,
        partial = point.energyPartial || point.energyUncoveredMs > 0L || (gap ?: 0L) > 0L,
        compressorKwh = point.compressor?.takeIf { it.gaps == 0L && elapsed != null }?.kwh,
        coveredMs = point.energyCoveredMs,
        uncoveredMs = gap
    )
}

// A recorded gap and a shortfall inferred from timestamps can describe the same missing interval.
private fun reportGapMs(covered: Long, uncovered: Long, excluded: Long, elapsed: Long?): Long? {
    if (elapsed == null) return uncovered
    if (excluded < 0L || excluded > elapsed || covered > elapsed - excluded) return null
    return maxOf(uncovered, elapsed - excluded - covered)
}

private fun energyLegMetrics(
    start: TelegramEnergyPoint?,
    end: TelegramEnergyPoint?
): TelegramEnergyMetrics {
    fun unavailable(reason: String) = TelegramEnergyMetrics(unavailableReason = reason)
    if (start == null) return unavailable(if (end == null) "both_checkpoints_missing" else "start_checkpoint_missing")
    if (end == null) return unavailable("end_checkpoint_missing")
    if (start.powerSessionId != end.powerSessionId) return unavailable("power_session_changed")
    if (start.sourceBootId != end.sourceBootId) return unavailable("boot_changed")
    val elapsedDelta = end.sourceElapsedMs - start.sourceElapsedMs
    if (elapsedDelta <= 0L) return unavailable("invalid_boundary_order")
    val coveredDelta = end.energyCoveredMs - start.energyCoveredMs
    val uncoveredDelta = end.energyUncoveredMs - start.energyUncoveredMs
    if (coveredDelta < 0L || uncoveredDelta < 0L) return unavailable("coverage_counter_decreased")
    if (coveredDelta == 0L) return unavailable("no_covered_energy_in_leg")
    val startDischarge = start.baselineDischargedKwh() ?: return unavailable("start_energy_unavailable")
    val startRegen = start.baselineRegeneratedKwh() ?: return unavailable("start_energy_unavailable")
    val endDischarge = end.baselineDischargedKwh() ?: return unavailable("end_energy_unavailable")
    val endRegen = end.baselineRegeneratedKwh() ?: return unavailable("end_energy_unavailable")
    val discharged = nonNegativeEnergyDelta(endDischarge, startDischarge)
        ?: return unavailable("discharge_counter_decreased")
    val regenerated = nonNegativeEnergyDelta(endRegen, startRegen)
        ?: return unavailable("regen_counter_decreased")
    val gap = reportGapMs(coveredDelta, uncoveredDelta, end.energyExcludedMs - start.energyExcludedMs, elapsedDelta)
    return TelegramEnergyMetrics(
        dischargedKwh = discharged,
        regeneratedKwh = regenerated,
        netKwh = discharged - regenerated,
        partial = coveredDelta != elapsedDelta || uncoveredDelta != 0L,
        compressorKwh = if (start.compressor != null && start.compressor.gaps == end.compressor?.gaps)
            nonNegativeEnergyDelta(end.compressor.kwh, start.compressor.kwh) else null,
        coveredMs = coveredDelta,
        uncoveredMs = gap
    )
}

internal fun pendingTripEnergyEvidence(state: TelegramEventState): JSONObject? =
    if (state.tripId == null) null else tripEnergyEvidence(
        state, energyLegMetrics(state.tripStartEnergyPoint, state.tripEndEnergyPoint), state.powerEnergyPoint,
        energyTotalMetrics(state.powerEnergyPoint, state.tripPowerSessionId, state.powerSession), "pending"
    )

private fun JSONObject.withCounterEvidence(startSoc: Double?, endSoc: Double?, distance: Double?,
    counters: TelegramTripDistance?, quality: String? = null): JSONObject = apply {
    put("total_soc_start_known", startSoc != null)
    put("total_soc_end_known", endSoc != null)
    put("total_soc_start_missing_reason", when {
        startSoc != null -> JSONObject.NULL
        quality?.contains("soc_start_missing") == true -> "soc_start_missing"
        counters?.boundary == null -> "start_boundary_unconfirmed"
        else -> "start_soc_unconfirmed"
    })
    put("total_soc_end_missing_reason", when {
        endSoc != null -> JSONObject.NULL
        quality?.contains("soc_end_missing") == true -> "soc_end_missing"
        else -> "end_soc_unconfirmed"
    })
    put("total_distance_known", distance != null)
    put("total_distance_missing_reason", when {
        distance != null -> JSONObject.NULL
        counters?.error != null -> counters.error
        quality?.contains("odometer_reset") == true -> "odometer_reset"
        quality?.contains("odometer_start_missing") == true || counters?.startComplete == false -> "odometer_start_missing"
        quality?.contains("odometer_end_missing") == true || counters?.endUsable == false -> "odometer_end_missing"
        else -> "coverage_unconfirmed"
    })
}

private fun tripEnergyEvidence(
    state: TelegramEventState,
    metrics: TelegramEnergyMetrics,
    total: TelegramEnergyPoint?,
    totalMetrics: TelegramEnergyMetrics,
    trigger: String
): JSONObject {
    fun boundary(stamp: NormalizedSourceStamp?): JSONObject? = stamp?.let {
        JSONObject().put("wall_ms", it.wallMs).put("elapsed_ms", it.elapsedMs)
            .put("boot_ref", diagnosticSha256(it.bootId))
    }
    fun point(value: TelegramEnergyPoint?): JSONObject? = value?.let {
        it.toJson().apply {
            remove("snapshot_id"); remove("power_session_id"); remove("source_boot_id")
            put("snapshot_ref", diagnosticSha256(it.snapshotId))
            put("session_ref", diagnosticSha256(it.powerSessionId))
            put("boot_ref", diagnosticSha256(it.sourceBootId))
            put("observed_at", TripTime.instant(it.observedAt)?.toString() ?: JSONObject.NULL)
            put("integration_reason", it.integrationReason?.takeIf { reason ->
                reason == "covered_boundary" || reason == "started_mid_power_session" ||
                    com.bydcollector.collector.data.energy.EnergyIntegrationReason.entries.any { value ->
                        value.name.equals(reason, ignoreCase = true)
                    }
            } ?: JSONObject.NULL)
        }
    }
    val session = total?.powerSessionId ?: state.tripPowerSessionId ?: state.powerSession?.id
        ?: state.tripId
    return JSONObject().put("trigger", trigger)
        .put("session_ref", session?.let(::diagnosticSha256) ?: JSONObject.NULL)
        .put("start_boundary", boundary(state.tripDistance.boundary) ?: JSONObject.NULL)
        .put("end_boundary", boundary(state.tripEndEnergyBoundary) ?: JSONObject.NULL)
        .put("start_checkpoint", point(state.tripStartEnergyPoint) ?: JSONObject.NULL)
        .put("end_checkpoint", point(state.tripEndEnergyPoint) ?: JSONObject.NULL)
        .put("total_checkpoint", point(total) ?: JSONObject.NULL)
        .put("latest_checkpoint", point(state.powerEnergyPoint) ?: JSONObject.NULL)
        .put("leg_discharge_kwh", metrics.dischargedKwh ?: JSONObject.NULL)
        .put("leg_regen_kwh", metrics.regeneratedKwh ?: JSONObject.NULL)
        .put("leg_net_kwh", metrics.netKwh ?: JSONObject.NULL)
        .put("leg_partial", metrics.incomplete)
        .put("total_partial", totalMetrics.incomplete)
        .put("partial", metrics.incomplete || totalMetrics.incomplete)
        .put("na_reason", when {
            state.tripId == null -> "no_new_leg"
            trigger == "pending" && state.tripEndEnergyBoundary == null -> "awaiting_leg_end"
            else -> metrics.unavailableReason ?: JSONObject.NULL
        })
        .put("total_discharge_kwh", totalMetrics.dischargedKwh ?: JSONObject.NULL)
        .put("total_regen_kwh", totalMetrics.regeneratedKwh ?: JSONObject.NULL)
        .put("total_net_kwh", totalMetrics.netKwh ?: JSONObject.NULL)
        .put("total_na_reason", when {
            totalMetrics.dischargedKwh != null -> JSONObject.NULL
            total == null -> "total_checkpoint_missing"
            total.dischargedKwh == null -> "no_covered_energy_in_total"
            else -> "total_checkpoint_ineligible"
        })
}

private fun nonNegativeEnergyDelta(end: Double?, start: Double?): Double? {
    if (end == null || start == null || !end.isFinite() || !start.isFinite()) return null
    val delta = end - start
    return when {
        delta >= 0.0 -> delta
        delta >= -ENERGY_COUNTER_EPSILON_KWH -> 0.0
        else -> null
    }
}

private const val ENERGY_COUNTER_EPSILON_KWH = 1e-9

private fun validSoc(value: Double?): Double? =
    value?.takeIf { it.isFinite() && it in 0.0..100.0 }

private fun isActualLocation(location: TelegramLocationSnapshot): Boolean {
    return location.latitude.isFinite() && location.longitude.isFinite() &&
        location.latitude in -90.0..90.0 && location.longitude in -180.0..180.0 &&
        location.ageSeconds >= 0L
}

private fun formatLocation(
    location: TelegramLocationSnapshot,
    navigatorMask: Int
): String {
    return selectedLocationLinks(location, navigatorMask).takeIf { it.isNotEmpty() }
        ?.joinToString(separator = "\n", prefix = "\n")
        .orEmpty()
}

private fun formatLocationOnly(
    location: TelegramLocationSnapshot,
    navigatorMask: Int
): String = selectedLocationLinks(location, navigatorMask).joinToString("\n")

private fun selectedLocationLinks(
    location: TelegramLocationSnapshot,
    navigatorMask: Int
): List<String> {
    val mask = TelegramNavigatorMask.sanitize(navigatorMask)
    return buildList {
        if (mask and TelegramNavigatorMask.GOOGLE != 0 && location.googleUrl.isNotBlank()) {
            add("Google: ${location.googleUrl}")
        }
        if (mask and TelegramNavigatorMask.WAZE != 0 && location.wazeUrl.isNotBlank()) {
            add("Waze: ${location.wazeUrl}")
        }
        if (mask and TelegramNavigatorMask.APPLE != 0 && location.appleUrl.isNotBlank()) {
            add("Apple: ${location.appleUrl}")
        }
        if (mask and TelegramNavigatorMask.OSM != 0 && location.osmUrl.isNotBlank()) {
            add("OSM: ${location.osmUrl}")
        }
    }
}
