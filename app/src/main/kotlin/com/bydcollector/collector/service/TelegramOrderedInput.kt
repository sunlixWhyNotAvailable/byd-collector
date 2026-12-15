package com.bydcollector.collector.service

import com.bydcollector.collector.data.local.PollReading
import com.bydcollector.collector.data.input.BusinessContinuityState
import com.bydcollector.collector.data.input.BusinessInputContinuity
import com.bydcollector.collector.data.input.BusinessInputReducer
import com.bydcollector.collector.data.direct.DirectFidRegistry
import com.bydcollector.collector.data.direct.DirectValueDecoders
import com.bydcollector.collector.data.normalized.NormalizedFieldCatalog
import com.bydcollector.collector.data.normalized.NormalizedSourceInput
import com.bydcollector.collector.data.normalized.NormalizedSourceKind
import com.bydcollector.collector.data.normalized.NormalizedSourceOrder
import com.bydcollector.collector.data.normalized.NormalizedSourceOrdering
import com.bydcollector.collector.data.normalized.NormalizedSourceStamp
import com.bydcollector.collector.data.normalized.compatibleContributor
import com.bydcollector.collector.data.normalized.normalizedSourceInputForPollReading
import com.bydcollector.collector.data.normalized.normalizedSourceMatchesSeed
import com.bydcollector.collector.diagnostics.diagnosticSha256
import org.json.JSONArray
import org.json.JSONObject

data class TelegramRawSourceCursor(
    val rawValue: String?,
    val descValue: String?,
    val stamp: NormalizedSourceStamp,
    val valid: Boolean = true,
    val continuityBarrier: NormalizedSourceStamp? = null,
    val continuitySeedIdentity: String? = null,
    val continuitySeedRecordSequence: Long? = null,
    val lostGeneration: String? = null,
    val lostStream: Int? = null
) {
    internal fun appLoss(): BusinessInputContinuity? {
        val barrier = continuityBarrier ?: return null
        if (lostGeneration == null || lostStream == null) return null
        return BusinessInputContinuity(BusinessContinuityState.LOST, barrier, null, null, null,
            false, "app_observed_source_loss", helperGeneration = lostGeneration, stream = lostStream)
            .takeIf { BusinessInputReducer.isAppObservedSourceLoss(it) }
    }

    fun toInput(rawKey: String) = NormalizedSourceInput(
        reading = if (valid) PollReading(rawKey, rawValue, descValue) else PollReading(rawKey, null, null),
        stamp = stamp,
        sourcePollId = null
    )

    fun toJson(rawKey: String) = JSONObject().apply {
        put("key", rawKey)
        putNullable("raw", rawValue)
        putNullable("desc", descValue)
        put("kind", stamp.kind.storageValue)
        put("identity", stamp.identity)
        put("boot", stamp.bootId)
        putNullable("generator", stamp.generatorId)
        putNullable("sequence", stamp.sequence)
        put("wall_ms", stamp.wallMs)
        put("elapsed_ms", stamp.elapsedMs)
        putNullable("source_epoch", stamp.sourceEpoch)
        put("valid", valid)
        continuityBarrier?.let { put("continuity_barrier", it.toJson()) }
        putNullable("continuity_seed_identity", continuitySeedIdentity)
        putNullable("continuity_seed_record_sequence", continuitySeedRecordSequence)
        putNullable("lost_generation", lostGeneration)
        putNullable("lost_stream", lostStream)
    }

    companion object {
        fun fromJson(json: JSONObject): Pair<String, TelegramRawSourceCursor>? = runCatching {
            val key = json.optString("key").takeIf { it in TELEGRAM_RAW_SOURCE_KEYS } ?: return null
            val kind = NormalizedSourceKind.entries.first { it.storageValue == json.optString("kind") }
            val identity = json.optString("identity").takeIf(String::isNotBlank) ?: return null
            val boot = json.optString("boot").takeIf(String::isNotBlank) ?: return null
            val wall = json.optLong("wall_ms", -1L).takeIf { it >= 0L } ?: return null
            val elapsed = json.optLong("elapsed_ms", -1L).takeIf { it >= 0L } ?: return null
            key to TelegramRawSourceCursor(
                rawValue = json.optStringOrNull("raw"),
                descValue = json.optStringOrNull("desc"),
                stamp = NormalizedSourceStamp(
                    kind = kind,
                    identity = identity,
                    bootId = boot,
                    generatorId = json.optStringOrNull("generator"),
                    sequence = json.optLongOrNull("sequence"),
                    wallMs = wall,
                    elapsedMs = elapsed,
                    sourceEpoch = json.optLongOrNull("source_epoch")
                ),
                valid = if (json.has("valid")) json.optBoolean("valid") else true,
                continuityBarrier = json.optJSONObject("continuity_barrier")?.let(::stampFromJson),
                continuitySeedIdentity = json.optStringOrNull("continuity_seed_identity"),
                continuitySeedRecordSequence = json.optLongOrNull("continuity_seed_record_sequence"),
                lostGeneration = json.optStringOrNull("lost_generation"),
                lostStream = json.optLongOrNull("lost_stream")?.toInt()
            )
        }.getOrNull()

        internal fun stampFromJson(json: JSONObject): NormalizedSourceStamp? = runCatching {
            val kind = NormalizedSourceKind.entries.first { it.storageValue == json.optString("kind") }
            val identity = json.optString("identity").takeIf(String::isNotBlank) ?: return null
            val boot = json.optString("boot").takeIf(String::isNotBlank) ?: return null
            val wall = json.optLong("wall_ms", -1L).takeIf { it >= 0L } ?: return null
            val elapsed = json.optLong("elapsed_ms", -1L).takeIf { it >= 0L } ?: return null
            NormalizedSourceStamp(kind, identity, boot, json.optStringOrNull("generator"),
                json.optLongOrNull("sequence"), wall, elapsed, json.optLongOrNull("source_epoch"))
        }.getOrNull()
    }
}

data class TelegramSourceOrderStats(
    val accepted: Int = 0,
    val seeded: Int = 0,
    val repeated: Int = 0,
    val older: Int = 0,
    val incomparable: Int = 0,
    val conflictingEqual: Int = 0,
    val invalid: Int = 0,
    val sourceRefs: Set<String> = emptySet(),
    val keyRefs: Set<String> = emptySet(),
    val rejectionReasons: Map<String, Int> = emptyMap()
) {
    val rejected: Int get() = repeated + older + incomparable + conflictingEqual + invalid
}

internal data class TelegramOrderedPollInput(
    val cursors: Map<String, TelegramRawSourceCursor>,
    val inputs: Map<String, NormalizedSourceInput>,
    val acceptedSourceKeys: Set<String>,
    val freshSourceKeys: Set<String>,
    val stats: TelegramSourceOrderStats,
    private val currentBootId: String?
) {
    fun sourceKeys(fieldKey: String): List<String> =
        TELEGRAM_FIELDS_BY_KEY[fieldKey]?.sourceKeys.orEmpty()

    fun hasFresh(fieldKey: String): Boolean = sourceKeys(fieldKey).any { it in freshSourceKeys && cursors[it]?.valid == true }

    fun hasAccepted(fieldKey: String): Boolean = sourceKeys(fieldKey).any {
        it in acceptedSourceKeys && cursors[it]?.valid == true
    }

    fun hasValid(fieldKey: String, bootId: String?): Boolean = sourceKeys(fieldKey).let { keys ->
        keys.isNotEmpty() && keys.all { cursors[it]?.let { c -> c.valid && c.stamp.bootId == bootId } == true } &&
            (keys.size == 1 || hasCompatibleSources(fieldKey))
    }

    fun hasFreshSource(fieldKey: String): Boolean = hasFresh(fieldKey)

    fun hasCompatibleSources(fieldKey: String): Boolean {
        val keys = sourceKeys(fieldKey)
        val stamps = keys.mapNotNull { key -> inputs[key]?.takeIf { cursors[key]?.valid == true }?.stamp }
        return stamps.isNotEmpty() && stamps.size == keys.size && stamps.all { it.compatibleContributor(stamps.first()) }
    }

    fun hasCurrentBoot(fieldKey: String): Boolean {
        val bootId = currentBootId ?: return false
        return hasValid(fieldKey, bootId)
    }

    /** Validity includes the persisted loss barriers handled by merge; age alone is not a loss. */
    fun hasContinuousSource(fieldKey: String): Boolean = hasCurrentBoot(fieldKey) &&
        sourceKeys(fieldKey).all { key -> inputs[key]?.stamp?.let {
            it.sourceEpoch != null && it.generatorId != null
        } == true }

    fun sourceStamp(fieldKey: String, freshOnly: Boolean = true): NormalizedSourceStamp? {
        val keys = sourceKeys(fieldKey).filter { cursors[it]?.valid == true && (!freshOnly || it in freshSourceKeys) }
        if (keys.isEmpty()) return null
        if (sourceKeys(fieldKey).size > 1 && !hasCompatibleSources(fieldKey)) return null
        return newest(keys.mapNotNull { inputs[it]?.stamp })
    }

    fun latestAcceptedStamp(fieldKey: String): NormalizedSourceStamp? {
        val keys = sourceKeys(fieldKey).filter { it in acceptedSourceKeys }
        if (keys.isEmpty() || (sourceKeys(fieldKey).size > 1 && !hasCompatibleSources(fieldKey))) return null
        return newest(keys.mapNotNull { inputs[it]?.stamp })
    }

    fun latestStamp(vararg fieldKeys: String): NormalizedSourceStamp? =
        newest(fieldKeys.flatMap(::sourceKeys).distinct().filter { cursors[it]?.valid == true }.mapNotNull { inputs[it]?.stamp })

    fun latestFreshStamp(vararg fieldKeys: String): NormalizedSourceStamp? =
        newest(fieldKeys.flatMap(::sourceKeys).distinct().filter { it in freshSourceKeys && cursors[it]?.valid == true }
            .mapNotNull { inputs[it]?.stamp })

    private fun newest(stamps: List<NormalizedSourceStamp>): NormalizedSourceStamp? =
        stamps.reduceOrNull { current, candidate ->
            when (NormalizedSourceOrdering.compare(candidate, current, currentBootId)) {
                NormalizedSourceOrder.NEWER -> candidate
                NormalizedSourceOrder.INCOMPARABLE -> if (candidate.wallMs > current.wallMs) candidate else current
                else -> current
            }
        }
}

internal object TelegramOrderedInput {
    val rawSourceKeys: Set<String> = TELEGRAM_RAW_SOURCE_KEYS

    fun merge(
        previous: Map<String, TelegramRawSourceCursor>,
        readings: List<PollReading>,
        pollStamp: NormalizedSourceStamp,
        pollId: Long,
        currentBootId: String?,
        continuityUpdates: Map<String, BusinessInputContinuity> = emptyMap()
    ): TelegramOrderedPollInput {
        val cursors = previous.filterKeys { it in rawSourceKeys }.toMutableMap()
        val accepted = linkedSetOf<String>()
        val fresh = linkedSetOf<String>()
        var seeded = 0
        var repeated = 0
        var older = 0
        var incomparable = 0
        var conflicting = 0
        var invalid = 0
        val sourceRefs = linkedSetOf<String>()
        val keyRefs = linkedSetOf<String>()
        val rejectionReasons = linkedMapOf<String, Int>()
        fun rejected(reason: String) {
            invalid += 1
            rejectionReasons[reason] = (rejectionReasons[reason] ?: 0) + 1
        }

        readings.asSequence()
            .filter { it.rawKey in rawSourceKeys }
            .forEach { reading ->
                val incoming = normalizedSourceInputForPollReading(reading, pollStamp, pollId)
                if (incoming == null) {
                    rejected(if (reading.getLineage?.supersededByCallback == true)
                        "get_superseded_by_callback" else "source_conversion_rejected")
                    keyRefs += diagnosticSha256(reading.rawKey)
                    sourceRefs += diagnosticSha256(reading.callbackSource?.let {
                        "callback:${it.bootId}:${it.helperGeneration}:${it.stream}:${it.epoch}:${it.eventSequence}"
                    } ?: pollStamp.identity)
                    return@forEach
                }
                val key = reading.rawKey
                val previousCursor = cursors[key]
                val entry = DirectFidRegistry.entries.firstOrNull { it.key == key }
                val bits = incoming.reading.rawInt
                val validValue = entry != null && bits != null && DirectValueDecoders.decode(entry, bits) != null
                val barrier = previousCursor?.continuityBarrier
                val loss = previousCursor?.appLoss()
                val replacement = loss != null && incoming.stamp.bootId == currentBootId &&
                    BusinessInputReducer.mayReplaceLostHelper(loss, incoming.stamp)
                val approvedSeed = continuityUpdates[key]?.let { update ->
                    update.state == BusinessContinuityState.AVAILABLE && update.seedValid &&
                        (barrier == null || NormalizedSourceOrdering.compare(update.stamp, barrier, currentBootId)
                            in setOf(NormalizedSourceOrder.NEWER, NormalizedSourceOrder.EQUAL)) &&
                        normalizedSourceMatchesSeed(incoming.stamp, update.seedKind, update.seedIdentity,
                            update.seedRecordSequence, update.stamp)
                } == true
                val matchingStoredSeed = previousCursor?.let {
                    barrier != null && (normalizedSourceMatchesSeed(incoming.stamp, "get", it.continuitySeedIdentity,
                        it.continuitySeedRecordSequence, barrier) || normalizedSourceMatchesSeed(incoming.stamp,
                        "callback", it.continuitySeedIdentity, it.continuitySeedRecordSequence, barrier))
                } == true
                val qualifiedAfterBreak = barrier != null && loss == null && incoming.stamp.bootId == barrier.bootId &&
                    incoming.stamp.sourceEpoch != null &&
                    NormalizedSourceOrdering.compare(incoming.stamp, barrier, currentBootId) == NormalizedSourceOrder.NEWER
                val canUsePendingSeed = loss == null && previousCursor?.valid != true && barrier != null &&
                    (approvedSeed || matchingStoredSeed) &&
                    // A retained pre-loss value is not the loss event. Only a newer value/loss blocks its seed.
                    (previousCursor.stamp.identity == barrier.identity ||
                        NormalizedSourceOrdering.compare(incoming.stamp, previousCursor.stamp, currentBootId)
                            in setOf(NormalizedSourceOrder.NEWER, NormalizedSourceOrder.EQUAL))
                if (!validValue) {
                    if (previousCursor?.valid == false && barrier != null && !qualifiedAfterBreak && !canUsePendingSeed) {
                        rejected("invalid_value_behind_continuity")
                        sourceRefs += diagnosticSha256(incoming.stamp.identity)
                        keyRefs += diagnosticSha256(key)
                        return@forEach
                    }
                    val order = previousCursor?.let {
                        NormalizedSourceOrdering.compare(incoming.stamp, it.stamp, currentBootId)
                    }
                    if (previousCursor == null || order == NormalizedSourceOrder.NEWER || order == NormalizedSourceOrder.EQUAL) {
                        cursors[key] = TelegramRawSourceCursor(
                            rawValue = null,
                            descValue = null,
                            stamp = incoming.stamp,
                            valid = false,
                            continuityBarrier = barrier,
                            continuitySeedIdentity = previousCursor?.continuitySeedIdentity,
                            continuitySeedRecordSequence = previousCursor?.continuitySeedRecordSequence,
                            lostGeneration = previousCursor?.lostGeneration, lostStream = previousCursor?.lostStream
                        )
                        accepted += key
                    } else if (order == NormalizedSourceOrder.OLDER) {
                        older += 1
                    } else {
                        incomparable += 1
                    }
                    rejected("raw_value_invalid")
                    sourceRefs += diagnosticSha256(incoming.stamp.identity)
                    keyRefs += diagnosticSha256(key)
                    return@forEach
                }
                if (previousCursor == null) {
                    cursors[key] = TelegramRawSourceCursor(
                        incoming.reading.rawValue, incoming.reading.descValue, incoming.stamp
                    )
                    accepted += key
                    seeded += 1
                    return@forEach
                }
                if (!previousCursor.valid && barrier != null) {
                    if (!qualifiedAfterBreak && !canUsePendingSeed) {
                        // The initial GET and its confirmation may be on different pages.
                        // Keep the candidate invisible even across a process restart.
                        if (replacement && (previousCursor.stamp.identity == barrier.identity ||
                            NormalizedSourceOrdering.compare(incoming.stamp, previousCursor.stamp, currentBootId) ==
                                NormalizedSourceOrder.NEWER)) {
                            cursors[key] = previousCursor.copy(rawValue = incoming.reading.rawValue,
                                descValue = incoming.reading.descValue, stamp = incoming.stamp)
                            return@forEach
                        }
                        rejected("valid_value_behind_continuity")
                        sourceRefs += diagnosticSha256(incoming.stamp.identity)
                        keyRefs += diagnosticSha256(key)
                        return@forEach
                    }
                    if (canUsePendingSeed) {
                        cursors[key] = TelegramRawSourceCursor(
                            incoming.reading.rawValue, incoming.reading.descValue, incoming.stamp
                        )
                        accepted += key
                        fresh += key
                        return@forEach
                    }
                }
                when (NormalizedSourceOrdering.compare(incoming.stamp, previousCursor.stamp, currentBootId)) {
                    NormalizedSourceOrder.NEWER -> {
                        cursors[key] = TelegramRawSourceCursor(
                            incoming.reading.rawValue, incoming.reading.descValue, incoming.stamp
                        )
                        accepted += key
                        fresh += key
                    }
                    NormalizedSourceOrder.EQUAL -> {
                        if (incoming.reading.rawValue == previousCursor.rawValue &&
                            incoming.reading.descValue == previousCursor.descValue
                        ) {
                            repeated += 1
                        } else {
                            conflicting += 1
                        }
                        sourceRefs += diagnosticSha256(incoming.stamp.identity)
                        keyRefs += diagnosticSha256(key)
                    }
                    NormalizedSourceOrder.OLDER -> {
                        older += 1
                        sourceRefs += diagnosticSha256(incoming.stamp.identity)
                        keyRefs += diagnosticSha256(key)
                    }
                    NormalizedSourceOrder.INCOMPARABLE -> {
                        incomparable += 1
                        sourceRefs += diagnosticSha256(incoming.stamp.identity)
                        keyRefs += diagnosticSha256(key)
                    }
                }
            }

        continuityUpdates.filterKeys { it in rawSourceKeys }.forEach { (key, update) ->
            val cursor = cursors[key]
            val appLoss = BusinessInputReducer.isAppObservedSourceLoss(update)
            if (appLoss &&
                !BusinessInputReducer.appObservedSourceLossTargetsCurrentSource(update, null, cursor?.toInput(key))) return@forEach
            val heldLoss = cursor?.appLoss()
            val replacementSeed = heldLoss != null && update.stamp.bootId == currentBootId &&
                BusinessInputReducer.shouldAcceptCurrentSeedAfterAppObservedSourceLoss(heldLoss, update, cursor.toInput(key))
            cursor?.continuityBarrier?.let { barrier ->
                if (heldLoss != null && update.state == BusinessContinuityState.AVAILABLE &&
                    update.stamp.bootId == barrier.bootId && !replacementSeed) return@forEach
                val supersedesAppObservation = heldLoss != null && update.state == BusinessContinuityState.LOST &&
                    BusinessInputReducer.mayReplaceLostHelper(heldLoss, update.stamp)
                if (!replacementSeed && !supersedesAppObservation && NormalizedSourceOrdering.compare(update.stamp, barrier, currentBootId)
                    !in setOf(NormalizedSourceOrder.NEWER, NormalizedSourceOrder.EQUAL)) return@forEach
            }
            if (update.state == BusinessContinuityState.LOST || !update.seedValid) {
                if (cursor == null) {
                    cursors[key] = TelegramRawSourceCursor(null, null, update.stamp, valid = false,
                        continuityBarrier = update.stamp, lostGeneration = update.helperGeneration.takeIf { appLoss },
                        lostStream = update.stream.takeIf { appLoss })
                } else {
                    when (NormalizedSourceOrdering.compare(update.stamp, cursor.stamp, currentBootId)) {
                        NormalizedSourceOrder.NEWER,
                        NormalizedSourceOrder.EQUAL -> cursors[key] = cursor.copy(
                            valid = false,
                            continuityBarrier = update.stamp,
                            continuitySeedIdentity = null,
                            continuitySeedRecordSequence = null,
                            lostGeneration = update.helperGeneration.takeIf { appLoss },
                            lostStream = update.stream.takeIf { appLoss }
                        )
                        NormalizedSourceOrder.OLDER,
                        NormalizedSourceOrder.INCOMPARABLE -> Unit
                    }
                }
                return@forEach
            }
            val isSeed = cursor != null && normalizedSourceMatchesSeed(
                cursor.stamp, update.seedKind, update.seedIdentity, update.seedRecordSequence, update.stamp
            ) && cursor.rawValue?.toIntOrNull()?.let { raw ->
                DirectFidRegistry.entries.firstOrNull { it.key == key }?.let { DirectValueDecoders.decode(it, raw) }
            } != null
            if (isSeed) {
                cursors[key] = cursor!!.copy(valid = true, continuityBarrier = null,
                    continuitySeedIdentity = null, continuitySeedRecordSequence = null,
                    lostGeneration = null, lostStream = null)
                if (!cursor.valid) {
                    accepted += key
                    fresh += key
                }
                return@forEach
            }
            if (cursor == null) {
                cursors[key] = TelegramRawSourceCursor(null, null, update.stamp, valid = false,
                    continuityBarrier = update.stamp, continuitySeedIdentity = update.seedIdentity,
                    continuitySeedRecordSequence = update.seedRecordSequence)
                return@forEach
            }
            when (NormalizedSourceOrdering.compare(update.stamp, cursor.stamp, currentBootId)) {
                NormalizedSourceOrder.NEWER,
                NormalizedSourceOrder.EQUAL -> cursors[key] = cursor.copy(
                    valid = false,
                    continuityBarrier = update.stamp,
                    continuitySeedIdentity = update.seedIdentity,
                    continuitySeedRecordSequence = update.seedRecordSequence,
                    lostGeneration = null, lostStream = null
                )
                NormalizedSourceOrder.OLDER,
                NormalizedSourceOrder.INCOMPARABLE -> Unit
            }
        }
        val inputs = cursors.mapValues { (key, cursor) -> cursor.toInput(key) }
        return TelegramOrderedPollInput(
            cursors = cursors,
            inputs = inputs,
            acceptedSourceKeys = accepted,
            freshSourceKeys = fresh,
            stats = TelegramSourceOrderStats(
                accepted = fresh.size,
                seeded = seeded,
                repeated = repeated,
                older = older,
                incomparable = incomparable,
                conflictingEqual = conflicting,
                invalid = invalid,
                sourceRefs = sourceRefs,
                keyRefs = keyRefs,
                rejectionReasons = rejectionReasons
            ),
            currentBootId = currentBootId
        )
    }

    fun decodeCursors(value: JSONArray?): Map<String, TelegramRawSourceCursor> {
        if (value == null) return emptyMap()
        return buildMap {
            for (index in 0 until minOf(value.length(), rawSourceKeys.size)) {
                val entry = value.optJSONObject(index) ?: continue
                TelegramRawSourceCursor.fromJson(entry)?.let { (key, cursor) -> put(key, cursor) }
            }
        }
    }

    fun encodeCursors(value: Map<String, TelegramRawSourceCursor>): JSONArray = JSONArray().apply {
        value.toSortedMap().forEach { (key, cursor) ->
            if (key in rawSourceKeys) put(cursor.toJson(key))
        }
    }
}

private val TELEGRAM_EVENT_FIELD_KEYS = setOf(
    "gear_auto_mode_raw",
    "odometer_km",
    "cumulative_energy_kwh",
    "soc",
    "trip_energy_kwh",
    "charge_gun_connected_raw",
    "charging_gun_type",
    "charging_type",
    "charging_time_remaining",
    "charging_battery_device_state",
    "battery_charge_power_kw",
    "battery_remaining_energy_kwh",
    "remaining_range_km",
    NormalizedFieldCatalog.auxVoltage.fieldKey,
    NormalizedFieldCatalog.auxSupplyVoltage.fieldKey
)

private val TELEGRAM_FIELDS_BY_KEY = NormalizedFieldCatalog.fields
    .filter { it.fieldKey in TELEGRAM_EVENT_FIELD_KEYS }
    .associateBy { it.fieldKey }

private val TELEGRAM_RAW_SOURCE_KEYS = TELEGRAM_FIELDS_BY_KEY.values.flatMap { it.sourceKeys }.toSet()

private fun JSONObject.putNullable(key: String, value: Any?) {
    if (value == null) put(key, JSONObject.NULL) else put(key, value)
}

private fun JSONObject.optStringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else optString(key)

private fun JSONObject.optLongOrNull(key: String): Long? =
    if (!has(key) || isNull(key)) null else optLong(key)

internal fun NormalizedSourceStamp.toJson() = JSONObject().apply {
    put("kind", kind.storageValue)
    put("identity", identity)
    put("boot", bootId)
    putNullable("generator", generatorId)
    putNullable("sequence", sequence)
    put("wall_ms", wallMs)
    put("elapsed_ms", elapsedMs)
    putNullable("source_epoch", sourceEpoch)
}
