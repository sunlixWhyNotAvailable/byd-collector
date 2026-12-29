package com.bydcollector.collector.data.energy

import org.json.JSONObject

object EnergyStateCodec {
    fun encodeState(state: EnergyRuntimeState): String = JSONObject().apply {
        put("schema_version", state.schemaVersion)
        put("calculation_revision", state.calculationRevision)
        put("power_state", state.powerState.name)
        putNullable("power_session_id", state.powerSessionId)
        putNullable("started_at", state.startedAt)
        put("active", state.active)
        putNullable("last_source_identity", state.lastSourceIdentity)
        putNullable("last_source_boot_id", state.lastSourceBootId)
        putNullable("last_source_elapsed_ms", state.lastSourceElapsedMs)
        putNullable("last_business_generation", state.lastBusinessGeneration)
        putNullable("last_business_input_id", state.lastBusinessInputId)
        putNullable("last_evaluation_boot_id", state.lastEvaluationBootId)
        putNullable("last_evaluation_elapsed_ms", state.lastEvaluationElapsedMs)
        putNullable("anchor", state.anchor?.let(::encodeAnchor))
        put("totals", encodeTotals(state.totals))
        put("integration_quality", state.integrationQuality.name)
        put("reason", state.reason)
        putNullable("current_snapshot", state.currentSnapshot?.let(::encodeSnapshotObject))
        put("recovery_state", state.recoveryState.name)
    }.toString()

    fun decodeState(value: String): EnergyRuntimeState {
        val json = JSONObject(value)
        require(json.getInt("schema_version") == EnergyRuntimeState.CURRENT_SCHEMA_VERSION) {
            "Unsupported energy state schema"
        }
        return EnergyRuntimeState(
            schemaVersion = json.getInt("schema_version"),
            calculationRevision = if (json.has("calculation_revision")) json.getInt("calculation_revision") else EnergyCalculationRevision.LEGACY,
            powerState = enumValueOf(json.getString("power_state")),
            powerSessionId = json.stringOrNull("power_session_id"),
            startedAt = json.stringOrNull("started_at"),
            active = json.getBoolean("active"),
            lastSourceIdentity = json.stringOrNull("last_source_identity"),
            lastSourceBootId = json.stringOrNull("last_source_boot_id"),
            lastSourceElapsedMs = json.longOrNull("last_source_elapsed_ms"),
            lastBusinessGeneration = json.stringOrNull("last_business_generation"),
            lastBusinessInputId = json.longOrNull("last_business_input_id"),
            lastEvaluationBootId = json.stringOrNull("last_evaluation_boot_id")
                ?: json.stringOrNull("last_source_boot_id"),
            lastEvaluationElapsedMs = json.longOrNull("last_evaluation_elapsed_ms")
                ?: json.longOrNull("last_source_elapsed_ms"),
            anchor = json.objectOrNull("anchor")?.let(::decodeAnchor),
            totals = decodeTotals(json.getJSONObject("totals")),
            integrationQuality = enumValueOf(json.getString("integration_quality")),
            reason = json.getString("reason"),
            currentSnapshot = json.objectOrNull("current_snapshot")?.let(::decodeSnapshotObject),
            recoveryState = if (json.has("recovery_state")) {
                enumValueOf(json.getString("recovery_state"))
            } else {
                EnergyRecoveryState.NONE
            }
        )
    }

    fun encodeProjection(projection: EnergyPendingProjection): String = JSONObject().apply {
        put("schema_version", EnergyRuntimeState.CURRENT_SCHEMA_VERSION)
        put("snapshot", encodeSnapshotObject(projection.snapshot))
    }.toString()

    fun decodeProjection(value: String): EnergyPendingProjection {
        val json = JSONObject(value)
        require(json.getInt("schema_version") == EnergyRuntimeState.CURRENT_SCHEMA_VERSION) {
            "Unsupported energy projection schema"
        }
        val snapshot = decodeSnapshotObject(json.getJSONObject("snapshot"))
        require(snapshot.snapshotId == "energy:${snapshot.sourceIdentity}") {
            "Energy projection identity mismatch"
        }
        return EnergyPendingProjection(snapshot)
    }

    private fun encodeAnchor(anchor: EnergyAnchor) = JSONObject()
        .put("boot_id", anchor.bootId)
        .put("elapsed_ms", anchor.elapsedMs)
        .put("power_kw", anchor.powerKw)

    private fun decodeAnchor(json: JSONObject) = EnergyAnchor(
        bootId = json.getString("boot_id"),
        elapsedMs = json.getLong("elapsed_ms"),
        powerKw = json.finiteDouble("power_kw")
    )

    private fun encodeTotals(totals: EnergyTotals) = JSONObject()
        .put("discharged_kwh", totals.dischargedKwh)
        .put("regenerated_kwh", totals.regeneratedKwh)
        .put("covered_ms", totals.coveredMs)
        .put("uncovered_ms", totals.uncoveredMs)
        .apply { if (totals.excludedMs > 0) put("excluded_ms", totals.excludedMs) }
        .put("partial", totals.partial)

    private fun decodeTotals(json: JSONObject) = EnergyTotals(
        dischargedKwh = json.finiteDouble("discharged_kwh"),
        regeneratedKwh = json.finiteDouble("regenerated_kwh"),
        coveredMs = json.getLong("covered_ms"),
        uncoveredMs = json.getLong("uncovered_ms"),
        excludedMs = if (json.has("excluded_ms")) json.getLong("excluded_ms") else 0L,
        partial = json.getBoolean("partial")
    )

    private fun encodeSnapshotObject(snapshot: EnergySnapshot) = JSONObject().apply {
        put("calculation_revision", snapshot.calculationRevision)
        put("snapshot_id", snapshot.snapshotId)
        put("source_identity", snapshot.sourceIdentity)
        putNullable("power_session_id", snapshot.powerSessionId)
        putNullable("started_at", snapshot.startedAt)
        put("observed_at", snapshot.observedAt)
        put("source_boot_id", snapshot.sourceBootId)
        put("source_elapsed_ms", snapshot.sourceElapsedMs)
        putNullable("acquired_boot_id", snapshot.acquiredBootId)
        putNullable("acquired_elapsed_ms", snapshot.acquiredElapsedMs)
        snapshot.compressor?.let { put("compressor", it.toJson()) }
        putNullable("covered_interval", snapshot.coveredInterval?.let { interval ->
            JSONObject().put("started", interval.startedElapsedMs).put("start_kw", interval.startPowerKw)
                .put("end_kw", interval.endPowerKw).put("totals", encodeTotals(interval.totalsBefore))
                .put("compressor_before", interval.compressorBefore?.toJson())
                .put("held", interval.held)
        })
        put("active", snapshot.active)
        putNullable("discharged_kwh", snapshot.dischargedKwh)
        putNullable("regenerated_kwh", snapshot.regeneratedKwh)
        putNullable("net_kwh", snapshot.netKwh)
        put("energy_covered_ms", snapshot.energyCoveredMs)
        put("energy_uncovered_ms", snapshot.energyUncoveredMs)
        if (snapshot.energyExcludedMs > 0) put("energy_excluded_ms", snapshot.energyExcludedMs)
        put("energy_partial", snapshot.energyPartial)
        put("integration_quality", snapshot.integrationQuality.name)
        put("reason", snapshot.reason)
    }

    private fun decodeSnapshotObject(json: JSONObject) = EnergySnapshot(
        calculationRevision = if (json.has("calculation_revision")) json.getInt("calculation_revision") else EnergyCalculationRevision.LEGACY,
        snapshotId = json.getString("snapshot_id"),
        sourceIdentity = json.getString("source_identity"),
        powerSessionId = json.stringOrNull("power_session_id"),
        startedAt = json.stringOrNull("started_at"),
        observedAt = json.getString("observed_at"),
        sourceBootId = json.getString("source_boot_id"),
        sourceElapsedMs = json.getLong("source_elapsed_ms"),
        active = json.getBoolean("active"),
        dischargedKwh = json.finiteDoubleOrNull("discharged_kwh"),
        regeneratedKwh = json.finiteDoubleOrNull("regenerated_kwh"),
        netKwh = json.finiteDoubleOrNull("net_kwh"),
        energyCoveredMs = json.getLong("energy_covered_ms"),
        energyUncoveredMs = json.getLong("energy_uncovered_ms"),
        energyExcludedMs = if (json.has("energy_excluded_ms")) json.getLong("energy_excluded_ms") else 0L,
        energyPartial = json.getBoolean("energy_partial"),
        integrationQuality = enumValueOf(json.getString("integration_quality")),
        reason = json.getString("reason"),
        acquiredBootId = json.stringOrNull("acquired_boot_id"),
        acquiredElapsedMs = json.longOrNull("acquired_elapsed_ms"),
        compressor = json.optJSONArray("compressor")?.let(CompressorEnergy::fromJson),
        coveredInterval = json.objectOrNull("covered_interval")?.let {
            EnergyCoveredInterval(it.getLong("started"), it.finiteDouble("start_kw"), it.finiteDouble("end_kw"),
                decodeTotals(it.getJSONObject("totals")), if (it.has("held")) it.getBoolean("held") else false,
                it.optJSONArray("compressor_before")?.let(CompressorEnergy::fromJson))
        }
    )

    private fun JSONObject.putNullable(key: String, value: Any?) {
        put(key, value ?: JSONObject.NULL)
    }

    private fun JSONObject.stringOrNull(key: String): String? =
        if (isNull(key)) null else getString(key)

    private fun JSONObject.longOrNull(key: String): Long? =
        if (isNull(key)) null else getLong(key)

    private fun JSONObject.objectOrNull(key: String): JSONObject? =
        if (isNull(key)) null else getJSONObject(key)

    private fun JSONObject.finiteDouble(key: String): Double =
        getDouble(key).also { require(it.isFinite()) { "Non-finite energy value: $key" } }

    private fun JSONObject.finiteDoubleOrNull(key: String): Double? =
        if (isNull(key)) null else finiteDouble(key)
}
