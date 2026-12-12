package com.bydcollector.collector.data.normalized

import com.bydcollector.collector.data.local.PollReading

enum class NormalizedCategory(val mqttKey: String, val staleAfterMs: Long) {
    BATTERY("battery", 30_000L),
    MOTION("motion", 5_000L),
    BODY("body", 30_000L),
    CLIMATE("climate", 30_000L),
    SAFETY("safety", 30_000L),
    COLLECTOR("collector", 60_000L),
    LOCATION("location", 10_000L)
}

enum class NormalizedValueType {
    NUMBER,
    BOOLEAN,
    TEXT
}

enum class NormalizedQuality {
    OK,
    STALE,
    MISSING,
    INVALID,
    UNSUPPORTED;

    val storageCode: Int
        get() = when (this) {
            OK -> 0
            STALE -> 1
            MISSING -> 2
            INVALID -> 3
            UNSUPPORTED -> 4
        }

    companion object {
        fun fromStorageCode(code: Int): NormalizedQuality = when (code) {
            0 -> OK
            1 -> STALE
            2 -> MISSING
            3 -> INVALID
            4 -> UNSUPPORTED
            else -> error("Unknown normalized quality code: $code")
        }
    }
}

data class NormalizedValue(
    val type: NormalizedValueType,
    val text: String? = null,
    val number: Double? = null,
    val bool: Boolean? = null
) {
    fun semanticKey(): String {
        return when (type) {
            NormalizedValueType.NUMBER -> number?.toString() ?: "null"
            NormalizedValueType.BOOLEAN -> bool?.toString() ?: "null"
            NormalizedValueType.TEXT -> text ?: "null"
        }
    }
}

data class NormalizedFieldDefinition(
    val fieldKey: String,
    val category: NormalizedCategory,
    val valueType: NormalizedValueType,
    val unit: String?,
    val displayName: String,
    val deviceClass: String?,
    val stateClass: String?,
    val entityPlatform: String,
    val sourceKeys: List<String>,
    val normalizerId: String,
    val mqttDefaultEnabled: Boolean = true
)

data class NormalizedObservation(
    val field: NormalizedFieldDefinition,
    val value: NormalizedValue,
    val quality: NormalizedQuality,
    val sourcePollId: Long?,
    val sourceKey: String?,
    val observedAt: String,
    val reason: String? = null,
    // Transient UI freshness metadata; no storage/export schema change.
    val sourceStamp: NormalizedSourceStamp? = null,
    // Retained only across the BUSINESS handoff. Never exported as an HA field.
    val acquisitionBoot: String? = null,
    val acquisitionElapsedMs: Long? = null
) {
    fun semanticKey(): String {
        return listOf(
            field.fieldKey,
            quality.name,
            value.type.name,
            value.semanticKey()
        ).joinToString("|")
    }
}

enum class NormalizedSourceKind(val storageValue: String) {
    POLL("poll"),
    CALLBACK("callback")
}

data class NormalizedSourceStamp(
    val kind: NormalizedSourceKind,
    val identity: String,
    val bootId: String,
    val generatorId: String?,
    val sequence: Long?,
    val wallMs: Long,
    val elapsedMs: Long,
    /** Helper-owned source epoch; APP delivery epochs remain in legacy source fields. */
    val sourceEpoch: Long? = null,
    /** Transient dependency revisions for a derived observation; original acquisition clocks stay intact. */
    val contributors: Map<String, NormalizedSourceStamp> = emptyMap()
)

data class NormalizedSourceInput(
    val reading: PollReading,
    val stamp: NormalizedSourceStamp,
    val sourcePollId: Long?
)

enum class NormalizedSourceOrder {
    NEWER,
    EQUAL,
    OLDER,
    INCOMPARABLE
}

object NormalizedSourceOrdering {
    fun compare(
        incoming: NormalizedSourceStamp,
        previous: NormalizedSourceStamp,
        currentBootId: String? = null
    ): NormalizedSourceOrder {
        if (incoming.identity == previous.identity) return NormalizedSourceOrder.EQUAL
        if (incoming.bootId == previous.bootId) {
            if (incoming.contributors.isNotEmpty() && previous.contributors.isNotEmpty()) {
                if (incoming.contributors.keys != previous.contributors.keys) return NormalizedSourceOrder.INCOMPARABLE
                var advanced = false
                for ((key, source) in incoming.contributors) {
                    when (compare(source, previous.contributors.getValue(key), currentBootId)) {
                        // Never accept a derived value that rolls back one of its dependencies.
                        NormalizedSourceOrder.OLDER -> return NormalizedSourceOrder.OLDER
                        NormalizedSourceOrder.INCOMPARABLE -> return NormalizedSourceOrder.INCOMPARABLE
                        NormalizedSourceOrder.NEWER -> advanced = true
                        NormalizedSourceOrder.EQUAL -> Unit
                    }
                }
                return if (advanced) NormalizedSourceOrder.NEWER else NormalizedSourceOrder.EQUAL
            }
            compareLong(incoming.elapsedMs, previous.elapsedMs)?.let { return it }
            if (incoming.generatorId != null && incoming.generatorId == previous.generatorId &&
                incoming.sequence != null && previous.sequence != null
            ) {
                compareLong(incoming.sequence, previous.sequence)?.let { return it }
            }
            compareLong(incoming.wallMs, previous.wallMs)?.let { return it }
            return NormalizedSourceOrder.INCOMPARABLE
        }
        if (!currentBootId.isNullOrBlank()) {
            if (incoming.bootId == currentBootId) return NormalizedSourceOrder.NEWER
            if (previous.bootId == currentBootId) return NormalizedSourceOrder.OLDER
        }
        return compareLong(incoming.wallMs, previous.wallMs)
            ?: NormalizedSourceOrder.INCOMPARABLE
    }

    private fun compareLong(incoming: Long, previous: Long): NormalizedSourceOrder? = when {
        incoming > previous -> NormalizedSourceOrder.NEWER
        incoming < previous -> NormalizedSourceOrder.OLDER
        else -> null
    }
}

data class SourceOrderedApplyResult(
    val appliedObservations: List<NormalizedObservation>,
    val summary: NormalizedWriteSummary,
    val acceptedSourceKeys: Set<String>,
    val latestAppliedSource: NormalizedSourceStamp? = null
)

data class CallbackNormalizationPageResult(
    val processedCount: Int,
    val appliedObservations: List<NormalizedObservation>,
    val summary: NormalizedWriteSummary,
    val hasMore: Boolean,
    val latestAppliedSource: NormalizedSourceStamp? = null,
    // Age of this already-loaded page, not an extra query for the global backlog head.
    val oldestPageReceivedWallMs: Long? = null
)
