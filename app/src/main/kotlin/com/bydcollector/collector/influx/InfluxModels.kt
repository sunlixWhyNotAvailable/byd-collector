package com.bydcollector.collector.influx

import com.bydcollector.collector.ha.HaEndpointProfile

enum class InfluxFailureKind {
    TRANSPORT,
    AUTHENTICATION,
    DATA,
    PROTOCOL,
    OTHER
}

/** Metadata-only causal evidence; never include payloads, credentials, or response bodies. */
data class InfluxDiagnosticEvent(
    val type: String,
    val details: Map<String, String> = emptyMap()
)

typealias InfluxDiagnosticSink = (InfluxDiagnosticEvent) -> Unit

data class InfluxRequestContext(
    val requestId: String,
    val mode: String,
    val profile: HaEndpointProfile? = null,
    val source: String
)

data class InfluxActionResult(
    val ok: Boolean,
    val category: String,
    val message: String,
    val httpStatus: Int? = null,
    val failureKind: InfluxFailureKind? = null,
    val transportWaitGeneration: String? = null
) {
    val retryable: Boolean get() = !ok && failureKind != InfluxFailureKind.AUTHENTICATION &&
        failureKind != InfluxFailureKind.PROTOCOL && failureKind != InfluxFailureKind.DATA &&
        httpStatus !in setOf(400, 401, 403, 422) &&
        category !in setOf("influx_disabled", "influx_endpoint_invalid", "influx_database_missing", "influx_export_exception", "influx_point_too_large")

    companion object {
        fun ok(message: String = "ok") = InfluxActionResult(true, "ok", message)
        fun fail(
            category: String,
            message: String,
            httpStatus: Int? = null,
            failureKind: InfluxFailureKind? = null,
            transportWaitGeneration: String? = null
        ) = InfluxActionResult(false, category, message, httpStatus, failureKind, transportWaitGeneration)
    }
}

data class InfluxPendingHistoryRow(
    val id: Long,
    val fieldKey: String,
    val category: String,
    val valueType: String,
    val valueText: String?,
    val valueNumber: Double?,
    val valueBool: Boolean?,
    val quality: String,
    val unit: String?,
    val sourcePollId: Long?,
    val sourceKeys: String,
    val observedAt: String,
    val changedAt: String,
    val qualityDetail: String? = null,
    val nanoOffset: Long = 0L
)

data class InfluxExportStateSnapshot(
    val status: String,
    val mode: String?,
    val pendingRows: Long,
    val oldestPendingAt: String?,
    val nextRetryAt: String?,
    val lastSuccessAt: String?,
    val lastErrorAt: String?,
    val lastError: String?,
    val exportedRowsTotal: Long,
    val transportWaitGeneration: String? = null
)

data class InfluxPendingSummary(
    val rows: Long,
    val oldestObservedAt: String?,
    val complete: Boolean = true
)

data class InfluxCursor(
    val fieldKey: String,
    val lastExportedHistoryId: Long
)

interface InfluxExportStore : com.bydcollector.collector.data.normalized.BatteryFrameCatalog {
    fun ensureInfluxCursors(fieldKeys: Set<String>)
    fun pendingInfluxSummary(fieldKeys: Set<String>): InfluxPendingSummary
    fun pendingInfluxRows(fieldKeys: Set<String>, limit: Int): List<InfluxPendingHistoryRow>
    fun confirmInfluxPart(rows: List<InfluxPendingHistoryRow>, acknowledgedAt: String)
    fun updateInfluxCursorSuccess(fieldKey: String, historyId: Long, exportedAt: String)
    fun skipInfluxRow(fieldKey: String, historyId: Long, reason: String, skippedAt: String)
    fun updateInfluxCursorError(fieldKey: String, error: String, errorAt: String)
    fun influxExportState(): InfluxExportStateSnapshot
    fun updateInfluxExportState(
        status: String,
        mode: String?,
        pendingRows: Long,
        oldestPendingAt: String?,
        nextRetryAt: String?,
        lastSuccessAt: String?,
        lastErrorAt: String?,
        lastError: String?,
        exportedRowsDelta: Long,
        transportWaitGeneration: String? = null
    )
    fun recordInfluxEvent(
        eventType: String,
        message: String?,
        batchCount: Int?,
        fromHistoryId: Long?,
        toHistoryId: Long?
    )
}
