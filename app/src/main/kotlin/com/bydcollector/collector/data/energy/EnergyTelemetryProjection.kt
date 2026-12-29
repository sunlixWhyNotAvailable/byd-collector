package com.bydcollector.collector.data.energy

import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.normalized.NormalizedFieldCatalog
import com.bydcollector.collector.data.normalized.NormalizedObservation
import com.bydcollector.collector.data.normalized.NormalizedQuality
import com.bydcollector.collector.data.normalized.NormalizedValue
import com.bydcollector.collector.data.normalized.NormalizedValueType
import com.bydcollector.collector.data.polling.PollSampleSource
import com.bydcollector.collector.data.input.*
import com.bydcollector.collector.data.normalized.NormalizedSourceInput
import com.bydcollector.collector.data.normalized.compatibleContributor

object EnergyTelemetryProjection {
    /** Proof concerns the state before this journal event, not two valid endpoints. */
    fun intervalContinuity(previous: Map<String, NormalizedSourceInput>,
        continuity: Map<String, BusinessInputContinuity>, delta: BusinessInputDelta,
        acceptedInputs: Map<String, NormalizedSourceInput> = delta.sourceInputs,
        acceptedContinuity: Map<String, BusinessInputContinuity> = delta.continuityUpdates): EnergyIntervalContinuity? {
        // Optional charging evidence can veto a sample; its absence cannot invalidate the required sources.
        val keys = REQUIRED_KEYS
        val callbackModel = keys.any { it in continuity || previous[it]?.stamp?.sourceEpoch != null ||
            acceptedInputs[it]?.stamp?.sourceEpoch != null || it in acceptedContinuity }
        fun matchesTimer(key: String, proof: BusinessInputSourceProof) = continuity[key]?.let {
            it.helperGeneration == proof.helperGeneration && it.stream == proof.stream && it.sourceEpoch == proof.sourceEpoch
        } == true
        if (delta.ref.kind == BusinessInputKind.TIMER &&
            (callbackModel || delta.timerProof != null || delta.ref.errorCategory != null)) {
            val proof = delta.timerProof ?: return EnergyIntervalContinuity(null)
            if (proof.bootId != delta.ref.bootId || proof.frontierElapsedMs != delta.ref.acquiredElapsedMs ||
                keys.any { !matchesTimer(it, proof) })
                return EnergyIntervalContinuity(null)
        }
        // Only old scalar recordings retain the existing bounded (2s) fallback. A new failed
        // metadata read never turns into that fallback or an unbounded held-value proof.
        if (!callbackModel) return null
        val unproven = EnergyIntervalContinuity(null)
        val boot = delta.ref.bootId ?: return unproven
        val elapsed = delta.ref.acquiredElapsedMs ?: return unproven
        val proven = BusinessInputProjection.continuousSources(previous, continuity, boot, elapsed)
        if (keys.any { it !in proven }) return unproven
        fun continuous(key: String): Boolean {
            val old = previous.getValue(key).stamp
            if (!old.compatibleContributor(previous.getValue("bodywork_power_level").stamp)) return false
            val next = acceptedInputs[key]?.stamp ?: acceptedContinuity[key]?.stamp ?: return true
            if (old.bootId != next.bootId || old.generatorId != next.generatorId ||
                old.sourceEpoch == null || old.sourceEpoch != next.sourceEpoch) return false
            val loss = acceptedContinuity[key]?.takeIf { it.state == BusinessContinuityState.LOST }
            // APP-observed death and registration failures do not establish when the source stopped.
            return loss == null || delta.callbackEvent != null || loss.reason in EXACT_LOSS_REASONS
        }
        if (!keys.all(::continuous)) return unproven
        val compressor = BusinessInputCheckpointKeys.COMPRESSOR
        val compressorSince = proven[compressor]?.takeIf {
            continuous(compressor) && (delta.timerProof?.let { matchesTimer(compressor, it) } != false)
        }
        val plug = previous.getValue("charging_1009_876609586_5").reading.rawValue?.toIntOrNull()
        val gearKey = "gearbox_1011_555745336_5"
        val parked = previous[gearKey]?.reading?.rawValue == "1" && gearKey in proven
        val attachedInPark = plug != null && plug in 2..5 && parked
        val since = keys.maxOf { proven.getValue(it) }
        return EnergyIntervalContinuity(if (attachedInPark) maxOf(since, proven.getValue(gearKey)) else since,
            previousPlugConfirmed = attachedInPark, compressorValidSinceMs = compressorSince)
    }

    internal val REQUIRED_KEYS = setOf("charging_charge_battery_volt", "charging_charge_current",
        "bodywork_power_level", "charging_1009_876609586_5")
    private val EXACT_LOSS_REASONS = setOf("explicit_stop", "capture_ineligible", "consumer_rejected")

    fun receipt(source: PollSampleSource, observedAt: String, readings: List<PollReading>,
                observations: List<NormalizedObservation>, continuity: EnergyIntervalContinuity? = null): EnergyReceipt {
        val usable = observations.filter { it.quality == NormalizedQuality.OK }.associateBy { it.field.fieldKey }
        val power = readings.firstOrNull { it.rawKey == "bodywork_power_level" }
            ?.descValue?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        val connected = usable["charge_gun_connected_raw"]?.value?.bool
        // 876609586 distinguishes disconnected (1) from AC/DC/VTOL (2..5).
        // 614465584 is VTOV status, not a boolean VTOL signal. Retain its raw
        // telemetry but never use a nonzero code as proof of a connected load.
        val charging = usable["charging_battery_device_state"]?.value?.text == "charging"
        val charger = usable["charger_connected_raw"]?.value?.bool == true
        val external = connected == true && (charger || charging)
        // A positive charger/BMS indication conflicting with a disconnected
        // plug makes coverage unknown, not a confirmed charging exclusion.
        val disconnected = connected?.not()?.takeUnless { it && (charger || charging) }
        val voltage = usable["hv_battery_voltage_v"]
        val current = usable["charge_current_a"]
        val compatible = voltage?.sourceStamp?.let { v -> current?.sourceStamp?.let(v::compatibleContributor) } != false
        return EnergyReceipt(source.identity, observedAt, EnergyInput(
            source.bootId, source.capturedElapsedMs,
            voltage?.value?.number?.takeIf { compatible },
            current?.value?.number?.takeIf { compatible },
            power?.let { it > 0 }, disconnected, external, continuity,
            usable["ac_compressor_power_kw"]?.value?.number
        ))
    }

    fun observations(snapshot: EnergySnapshot): List<NormalizedObservation> {
        val values = listOf(snapshot.dischargedKwh, snapshot.regeneratedKwh, snapshot.netKwh)
        return NormalizedFieldCatalog.energyFields.zip(values).map { (field, value) ->
            NormalizedObservation(
                field = field,
                value = NormalizedValue(NormalizedValueType.NUMBER, number = value),
                quality = if (value == null) NormalizedQuality.MISSING else NormalizedQuality.OK,
                sourcePollId = null, // Main may have been archived since this durable projection was staged.
                sourceKey = snapshot.sourceIdentity,
                observedAt = snapshot.observedAt,
                reason = when {
                    value == null -> "unavailable"
                    snapshot.energyPartial -> "partial"
                    else -> "complete"
                }
            )
        }
    }
}
