package com.bydcollector.collector.data.input

import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.normalized.NormalizedCategory
import com.bydcollector.collector.data.normalized.compatibleContributor
import com.bydcollector.collector.data.normalized.NormalizedFieldCatalog
import com.bydcollector.collector.data.normalized.NormalizedObservation
import com.bydcollector.collector.data.normalized.NormalizedSourceInput
import com.bydcollector.collector.data.normalized.NormalizedSourceKind
import com.bydcollector.collector.data.normalized.NormalizedSourceOrder
import com.bydcollector.collector.data.normalized.NormalizedSourceOrdering
import com.bydcollector.collector.data.normalized.NormalizedSourceStamp
import com.bydcollector.collector.data.normalized.normalizedSourceMatchesSeed
import com.bydcollector.collector.data.normalized.VehicleStateNormalizer
import com.bydcollector.collector.data.polling.PollSampleSource
import java.time.Instant

/** Retained values keep acquisition clocks; evaluation never refreshes a source. */
object BusinessInputProjection {
    val energyKeys = setOf(
        "charging_charge_battery_volt", "charging_charge_current", "bodywork_power_level",
        "charging_1009_876609586_5", "charging_1009_89128973_5",
        "charging_1009_876609560_5"
    )
    val energyBoundaryKeys = NormalizedFieldCatalog.gearAutoMode.sourceKeys.toSet()

    fun needsEnergyCheckpoint(kind: BusinessInputKind, changedEnergy: Boolean, updatedKeys: Set<String>, active: Boolean) =
        active || kind == BusinessInputKind.TIMER || changedEnergy ||
            updatedKeys.any { it in energyKeys || it in energyBoundaryKeys }
    private val freshnessByKey = NormalizedFieldCatalog.fields
        .flatMap { field -> field.sourceKeys.map { it to field.category.staleAfterMs } }
        .groupBy({ it.first }, { it.second }).mapValues { (_, ages) -> ages.min() }

    fun source(ref: BusinessInputRef): PollSampleSource = PollSampleSource(
        ref.sourceIdentity,
        checkNotNull(ref.bootId) { "Business input ${ref.id} has no acquisition boot ID" },
        checkNotNull(ref.acquiredElapsedMs) { "Business input ${ref.id} has no acquisition elapsed time" },
        ref.generation, ref.sequence
    )

    fun timestamp(ref: BusinessInputRef): String = Instant.ofEpochMilli(
        checkNotNull(ref.acquiredWallMs) { "Business input ${ref.id} has no acquisition wall time" }
    ).toString()

    fun incoming(delta: BusinessInputDelta, previous: Map<String, NormalizedSourceInput> = emptyMap()): Map<String, NormalizedSourceInput> {
        // A failed sparse GET invalidates only its recorded attempted fields. Only a
        // transport failure without any attempted keys is truly unscoped.
        if (delta.ref.kind != BusinessInputKind.GET || delta.ref.ok || delta.ref.readingKeys.isNotEmpty()) {
            // The shared journal also carries Telegram-only fields; its delta stays intact for Telegram.
            return delta.sourceInputs.filterKeys { it in BusinessInputCheckpointKeys.ALL }
        }
        val source = source(delta.ref)
        val stamp = NormalizedSourceStamp(NormalizedSourceKind.POLL, source.identity,
            source.bootId, source.generatorId, source.sequence, checkNotNull(delta.ref.acquiredWallMs),
            source.capturedElapsedMs)
        // Invalidate held values, without inventing participation for never-observed optional sources.
        return previous.keys.associateWith { key ->
            NormalizedSourceInput(PollReading(key, null, null), stamp, delta.ref.pollId)
        }
    }

    fun freshInputs(
        inputs: Map<String, NormalizedSourceInput>, bootId: String, evaluatedElapsedMs: Long,
        continuity: Map<String, BusinessInputContinuity> = emptyMap()
    ): Map<String, NormalizedSourceInput> = inputs.mapValues { (key, input) ->
        val age = evaluatedElapsedMs - input.stamp.elapsedMs
        val ttl = freshnessByKey[key] ?: NormalizedCategory.BODY.staleAfterMs
        val sourceState = continuity[key]
        val afterContinuityFrontier = sourceState != null && sourceAfter(input.stamp, sourceState.stamp, bootId)
        val explicitValid = continuousSince(input, sourceState, bootId, evaluatedElapsedMs) != null
        val explicitlyLost = sourceState?.state == BusinessContinuityState.LOST && sourceState.stamp.bootId == bootId &&
            !afterContinuityFrontier
        if (input.stamp.bootId == bootId && !explicitlyLost && (explicitValid || sourceState == null && age in 0..ttl)) input
        else input.copy(reading = PollReading(key, null, null))
    }

    /** Source-time start of the currently proven value, never a refreshed acquisition clock. */
    fun continuousSources(inputs: Map<String, NormalizedSourceInput>, continuity: Map<String, BusinessInputContinuity>,
        bootId: String, evaluatedElapsedMs: Long): Map<String, Long> = inputs.mapNotNull { (key, input) ->
        continuousSince(input, continuity[key], bootId, evaluatedElapsedMs)?.let { key to it }
    }.toMap()

    private fun continuousSince(input: NormalizedSourceInput, state: BusinessInputContinuity?,
        bootId: String, evaluatedElapsedMs: Long): Long? {
        if (state == null || state.stamp.bootId != bootId || input.stamp.bootId != bootId ||
            input.stamp.elapsedMs > evaluatedElapsedMs || state.stamp.elapsedMs > evaluatedElapsedMs ||
            input.reading.rawValue == null && input.reading.descValue == null) return null
        // An APP observation timestamps detection, not the end of a stream. Only the
        // reducer's verified replacement proof can reopen this particular loss.
        if (BusinessInputReducer.isAppObservedSourceLoss(state)) return null
        val after = sourceAfter(input.stamp, state.stamp, bootId) &&
            (state.state != BusinessContinuityState.AVAILABLE || input.stamp.compatibleContributor(state.stamp))
        val valid = state.state == BusinessContinuityState.AVAILABLE && state.seedValid &&
            (normalizedSourceMatchesSeed(input.stamp, state.seedKind, state.seedIdentity, state.seedRecordSequence, state.stamp) || after) ||
            state.state == BusinessContinuityState.LOST && after
        return if (valid) maxOf(input.stamp.elapsedMs, state.stamp.elapsedMs) else null
    }

    private fun sourceAfter(input: NormalizedSourceStamp, boundary: NormalizedSourceStamp, bootId: String): Boolean {
        if (input.bootId != bootId || boundary.bootId != bootId) return false
        if (input.kind == NormalizedSourceKind.CALLBACK) {
            return input.sourceEpoch != null &&
                NormalizedSourceOrdering.compare(input, boundary, bootId) == NormalizedSourceOrder.NEWER
        }
        // A GET after a known break only reopens a source when helper lineage was persisted.
        return input.sourceEpoch != null &&
            NormalizedSourceOrdering.compare(input, boundary, bootId) == NormalizedSourceOrder.NEWER
    }

    fun observations(
        normalizer: VehicleStateNormalizer, inputs: Map<String, NormalizedSourceInput>
    ): List<NormalizedObservation> = normalizer.normalizeSparse(inputs, inputs.keys)
}
