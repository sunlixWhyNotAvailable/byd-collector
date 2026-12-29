package com.bydcollector.collector.service

import com.bydcollector.collector.data.energy.CompressorEnergy
import com.bydcollector.collector.data.energy.EnergySnapshot
import org.json.JSONObject

/** A persisted projection of the shared energy checkpoint; it never integrates samples. */
data class TelegramEnergyPoint(
    val powerSessionId: String,
    val snapshotId: String,
    val sourceBootId: String,
    val sourceElapsedMs: Long,
    val observedAt: String,
    val dischargedKwh: Double?,
    val regeneratedKwh: Double?,
    val energyCoveredMs: Long,
    val energyUncoveredMs: Long,
    val energyPartial: Boolean,
    val integrationReason: String? = null,
    val qualifiedAnchor: Boolean = false,
    val energyExcludedMs: Long = 0L,
    val compressor: CompressorEnergy? = null
) {
    init {
        require(powerSessionId.isNotBlank())
        require(snapshotId.isNotBlank())
        require(sourceBootId.isNotBlank())
        require(sourceElapsedMs >= 0L)
        require(observedAt.isNotBlank())
        require((dischargedKwh == null) == (regeneratedKwh == null))
        require(listOfNotNull(dischargedKwh, regeneratedKwh).all { it.isFinite() && it >= 0.0 })
        require(energyCoveredMs >= 0L)
        require(energyUncoveredMs >= 0L)
        require(energyExcludedMs >= 0L)
    }

    fun baselineDischargedKwh(): Double? = dischargedKwh ?: knownZero()

    fun baselineRegeneratedKwh(): Double? = regeneratedKwh ?: knownZero()

    fun toJson(): JSONObject = JSONObject().apply {
        put("power_session_id", powerSessionId)
        put("snapshot_id", snapshotId)
        put("source_boot_id", sourceBootId)
        put("source_elapsed_ms", sourceElapsedMs)
        put("observed_at", observedAt)
        put("discharged_kwh", dischargedKwh ?: JSONObject.NULL)
        compressor?.let { put("compressor", it.toJson()) }
        put("regenerated_kwh", regeneratedKwh ?: JSONObject.NULL)
        put("energy_covered_ms", energyCoveredMs)
        put("energy_uncovered_ms", energyUncoveredMs)
        if (energyExcludedMs > 0) put("energy_excluded_ms", energyExcludedMs)
        put("energy_partial", energyPartial)
        put("integration_reason", integrationReason ?: JSONObject.NULL)
        put("qualified_anchor", qualifiedAnchor)
    }

    private fun knownZero(): Double? = 0.0.takeIf { energyCoveredMs == 0L && (!energyPartial || qualifiedAnchor) }

    companion object {
        fun fromSnapshot(snapshot: EnergySnapshot?): TelegramEnergyPoint? {
            snapshot ?: return null
            val powerSessionId = snapshot.powerSessionId?.takeIf(String::isNotBlank) ?: return null
            return runCatching {
                TelegramEnergyPoint(
                    powerSessionId = powerSessionId,
                    snapshotId = snapshot.snapshotId,
                    sourceBootId = snapshot.sourceBootId,
                    sourceElapsedMs = snapshot.sourceElapsedMs,
                    observedAt = snapshot.observedAt,
                    dischargedKwh = snapshot.dischargedKwh,
                    compressor = snapshot.compressor,
                    regeneratedKwh = snapshot.regeneratedKwh,
                    energyCoveredMs = snapshot.energyCoveredMs,
                    energyUncoveredMs = snapshot.energyUncoveredMs,
                    energyExcludedMs = snapshot.energyExcludedMs,
                    energyPartial = snapshot.energyPartial,
                    integrationReason = snapshot.reason,
                    qualifiedAnchor = snapshot.reason == "covered_boundary" ||
                        snapshot.integrationQuality == com.bydcollector.collector.data.energy.EnergyIntegrationQuality.ANCHOR_ONLY
                )
            }.getOrNull()
        }

        fun fromJsonOrNull(json: JSONObject?): TelegramEnergyPoint? {
            json ?: return null
            return runCatching {
                TelegramEnergyPoint(
                    powerSessionId = json.getString("power_session_id"),
                    snapshotId = json.getString("snapshot_id"),
                    sourceBootId = json.getString("source_boot_id"),
                    sourceElapsedMs = json.getLong("source_elapsed_ms"),
                    observedAt = json.getString("observed_at"),
                    dischargedKwh = json.finiteDoubleOrNull("discharged_kwh"),
                    compressor = json.optJSONArray("compressor")?.let(CompressorEnergy::fromJson),
                    regeneratedKwh = json.finiteDoubleOrNull("regenerated_kwh"),
                    energyCoveredMs = json.getLong("energy_covered_ms"),
                    energyUncoveredMs = json.getLong("energy_uncovered_ms"),
                    energyExcludedMs = if (json.has("energy_excluded_ms")) json.getLong("energy_excluded_ms") else 0L,
                    energyPartial = json.getBoolean("energy_partial"),
                    integrationReason = json.optString("integration_reason").takeIf(String::isNotBlank),
                    qualifiedAnchor = json.optBoolean("qualified_anchor")
                )
            }.getOrNull()
        }

        private fun JSONObject.finiteDoubleOrNull(key: String): Double? =
            if (isNull(key)) null else getDouble(key).takeIf(Double::isFinite)
                ?: error("Non-finite Telegram energy value: $key")
    }
}
