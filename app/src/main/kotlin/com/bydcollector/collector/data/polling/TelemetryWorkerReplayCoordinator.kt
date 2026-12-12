package com.bydcollector.collector.data.polling

import com.bydcollector.collector.data.direct.DirectAutoserviceField
import com.bydcollector.collector.data.direct.DirectAutoserviceSnapshot
import com.bydcollector.collector.data.direct.DirectBatchDiagnostics
import com.bydcollector.collector.data.direct.DirectFidEntry
import com.bydcollector.collector.data.direct.DirectFidRegistry
import com.bydcollector.collector.data.direct.DirectValueDecoders
import com.bydcollector.collector.data.direct.PendingTelemetryWorkerSamples
import com.bydcollector.collector.data.direct.TelemetryWorkerAckResult
import com.bydcollector.collector.data.direct.TelemetryWorkerSample
import com.bydcollector.collector.data.local.CatalogParameter
import com.bydcollector.collector.data.local.PersistedPollInput
import com.bydcollector.collector.data.local.WorkerPollImportResult
import com.bydcollector.collector.data.polling.PollOrigin
import com.bydcollector.collector.data.polling.PollSampleSource
import com.bydcollector.collector.direct.CollectorHelperProtocol
import com.bydcollector.collector.direct.TelemetryWorkerSampleIdentity
import com.bydcollector.collector.util.diagnosticDetail
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

interface WorkerPollStorage {
    fun getActiveCatalogParameters(): List<CatalogParameter>

    fun insertWorkerPoll(
        sessionId: Long,
        identity: TelemetryWorkerSampleIdentity,
        input: PersistedPollInput,
        parameters: List<CatalogParameter>
    ): WorkerPollImportResult

    fun recordEvent(category: String, message: String, detail: String?)
}

data class WorkerReplayBatchResult(
    val needsReplay: Boolean,
    val cycleResult: PollCycleResult?
)

private class WorkerSampleFormatException(message: String) : IllegalArgumentException(message)

internal object TelemetryWorkerSampleMapper {
    fun snapshot(sample: TelemetryWorkerSample, entries: List<DirectFidEntry>): DirectAutoserviceSnapshot {
        val sparse = sample.recordVersion in SPARSE_RECORD_VERSION..4
        if (sample.recordVersion !in LEGACY_RECORD_VERSIONS && !sparse) {
            throw WorkerSampleFormatException("unsupported worker record version: ${sample.recordVersion}")
        }
        if (!sparse && sample.values.size != entries.size) throw WorkerSampleFormatException(
            "worker field count mismatch: expected=${entries.size} actual=${sample.values.size}")
        if (sparse && sample.values.isEmpty()) throw WorkerSampleFormatException("sparse worker sample has no attempted fields")
        val indices = sample.values.map { it.fieldIndex }
        if (indices.distinct().size != indices.size || indices.any { it !in entries.indices } ||
            indices.zipWithNext().any { (previous, next) -> previous >= next }
        ) throw WorkerSampleFormatException("worker field indices are invalid or out of source order")
        val fields = sample.values.map { value ->
            val index = value.fieldIndex
            val entry = entries[index]
            if (!(value.tx == entry.tx && value.dev == entry.dev && value.fid == entry.fid)) {
                throw WorkerSampleFormatException("worker field mismatch at index=$index")
            }
            value.callbackSource?.let { source ->
                if (value.status != CollectorHelperProtocol.STATUS_OK || value.raw == null ||
                    !source.matches(entry.tx, entry.dev, entry.fid, value.raw)
                ) throw WorkerSampleFormatException("worker callback source mismatch at index=$index")
            }
            DirectAutoserviceField(
                entry = entry,
                status = value.status,
                raw = value.raw,
                decoded = value.raw?.let { DirectValueDecoders.decode(entry, it) },
                error = value.error,
                callbackSource = value.callbackSource,
                getLineage = value.getLineage
            )
        }
        return DirectAutoserviceSnapshot(
            fields = fields,
            batchDiagnostics = DirectBatchDiagnostics(
                mode = modeName(sample.batchMode),
                nativeAvailable = sample.nativeAvailable,
                nativeGroupCount = 0,
                fallbackGroupCount = 0,
                fallbackReadCount = 0,
                groupFailureCount = sample.groupFailureCount,
                helperElapsedMs = sample.pollElapsedMs,
                returnedCount = sample.values.size,
                error = sample.error
            )
        )
    }

    private fun modeName(mode: Int): String = when (mode) {
        CollectorHelperProtocol.MODE_NATIVE -> "native"
        CollectorHelperProtocol.MODE_NATIVE_WITH_FALLBACK -> "native_with_fallback"
        CollectorHelperProtocol.MODE_SCALAR_FALLBACK -> "scalar_fallback"
        else -> "rejected"
    }

    private const val SPARSE_RECORD_VERSION = 3
    private val LEGACY_RECORD_VERSIONS = 1..2
}

//replays durable helper samples before live polling so older observations cannot replace newer state
class TelemetryWorkerReplayCoordinator(
    private val store: WorkerPollStorage,
    private val ensureHelper: () -> String?,
    private val pendingSamples: (Int) -> PendingTelemetryWorkerSamples,
    private val acknowledgeSample: (TelemetryWorkerSampleIdentity, Long) -> TelemetryWorkerAckResult,
    private val mirrorBeforeAck: ((TelemetryWorkerSampleIdentity, PersistedPollInput, PollSampleSource, List<CatalogParameter>) -> Unit)? = null,
    private val successfulPollObserver: SuccessfulPollObserver? = null,
    private val replayEntriesForCatalog: (String) -> List<DirectFidEntry>? =
        DirectFidRegistry::workerReplayEntriesForCatalog,
    private val acknowledgedAtMs: () -> Long = { System.currentTimeMillis() },
    private val monotonicNanos: () -> Long = { System.nanoTime() },
    private val isActive: () -> Boolean = { true }
) {
    private var lastFailureKey: String? = null
    private var lastFailureLoggedAtNanos = 0L
    private var repeatedFailureCount = 0L

    /** After a successful helper fence, only an explicit empty reply proves the finite tail drained. */
    fun drainFencedTail(sessionId: Long, beforeBatch: () -> Unit = {}) {
        while (true) {
            beforeBatch()
            val result = replayNextBatch(sessionId)
            if (!result.needsReplay && result.cycleResult == null) return
            check(result.cycleResult?.ok == true && !result.cycleResult.deferred) {
                "Main archive replay did not drain: ${result.cycleResult?.category ?: "pending"}"
            }
            // The 256 KiB reply bound can produce a short nonempty page. It is not end-of-tail.
        }
    }

    fun replayNextBatch(sessionId: Long): WorkerReplayBatchResult {
        var batchCount = 0
        var importAttempts = 0L
        var importedPolls = 0L
        var insertedPolls = 0L
        var duplicatePolls = 0L
        var ackAttempts = 0L
        var successfulAcks = 0L
        var failedAcks = 0L
        var firstIdentity: TelemetryWorkerSampleIdentity? = null
        var lastIdentity: TelemetryWorkerSampleIdentity? = null
        var lastPollId: Long? = null
        var lastTimestamp: String? = null
        var lastElapsedMs = 0L
        try {
            checkActive()
            ensureHelper()?.let { error ->
                return failure("worker_helper_unavailable", error, needsReplay = true)
            }
            val pending = pendingSamples(CollectorHelperProtocol.MAX_PENDING_WORKER_SAMPLES)
            checkActive()
            if (!pending.ok) {
                if (isDeferredStatus(pending.status)) {
                    return deferred()
                }
                val unavailable = pending.status == CollectorHelperProtocol.STATUS_SPOOL_UNAVAILABLE
                return failure(
                    category = if (unavailable) "worker_spool_unavailable" else "worker_spool_read_error",
                    message = "status=${pending.status}" + pending.error?.let { " $it" }.orEmpty(),
                    needsReplay = !unavailable
                )
            }
            if (pending.samples.isEmpty()) {
                clearFailureAggregation()
                return WorkerReplayBatchResult(needsReplay = false, cycleResult = null)
            }
            batchCount = pending.samples.size
            firstIdentity = pending.samples.first().identity
            val parametersByKey = store.getActiveCatalogParameters().associateBy { it.key }
            for (sample in pending.samples) {
                checkActive()
                lastIdentity = sample.identity
                val source = PollSampleSource(
                    "helper:${sample.identity}",
                    sample.identity.bootId,
                    sample.capturedElapsedMs,
                    sample.identity.helperGeneration,
                    sample.identity.pollSequence
                )
                val entries = replayEntriesForCatalog(sample.catalogVersion)
                val input = try {
                    if (entries == null) throw WorkerSampleFormatException("unsupported worker catalog: ${sample.catalogVersion}")
                    persistedInput(sample, entries, source)
                } catch (error: WorkerSampleFormatException) {
                    quarantinedInput(sample, error.message.orEmpty(), source)
                }
                // Count the fields this helper actually requested, not newly added APP fields.
                val parameters = if (input.errorCategory == "worker_sample_quarantined") {
                    emptyList()
                } else {
                    val recordEntries = requireNotNull(entries)
                    sample.values.map { value ->
                        val entry = recordEntries.getOrNull(value.fieldIndex)
                            ?: throw WorkerSampleFormatException("worker field index out of range: ${value.fieldIndex}")
                        requireNotNull(parametersByKey[entry.key]) { "missing replay parameter: ${entry.key}" }
                    }
                }
                importAttempts += 1L
                val imported = store.insertWorkerPoll(sessionId, sample.identity, input, parameters)
                mirrorBeforeAck?.invoke(sample.identity, input, source, parameters)
                importedPolls += 1L
                if (imported.inserted) insertedPolls += 1L else duplicatePolls += 1L
                lastPollId = imported.pollId
                lastTimestamp = input.timestamp
                lastElapsedMs = sample.pollElapsedMs

                if (input.readings.isNotEmpty()) {
                    successfulPollObserver?.onSourcePoll(
                        sessionId,
                        imported.pollId,
                        input.timestamp,
                        input.readings,
                        PollOrigin.REPLAY,
                        source
                    )
                } else {
                    successfulPollObserver?.onSourceFailure(
                        sessionId,
                        imported.pollId,
                        input.timestamp,
                        PollOrigin.REPLAY,
                        source
                    )
                }
                ackAttempts += 1L
                val ack = try {
                    acknowledgeSample(sample.identity, acknowledgedAtMs())
                } catch (error: Throwable) {
                    if (error !is InterruptedException && !Thread.currentThread().isInterrupted) failedAcks += 1L
                    throw error
                }
                checkActive()
                if (!ack.ok) {
                    if (isDeferredStatus(ack.status)) {
                        return deferred(
                            pollId = lastPollId,
                            timestamp = lastTimestamp,
                            elapsedMs = lastElapsedMs,
                            insertedPolls = insertedPolls
                        )
                    }
                    failedAcks += 1L
                    return failure(
                        category = "worker_spool_ack_error",
                        message = "identity=${sample.identity} status=${ack.status}" + ack.error?.let { " $it" }.orEmpty(),
                        needsReplay = true,
                        pollId = lastPollId,
                        timestamp = lastTimestamp,
                        elapsedMs = lastElapsedMs,
                        insertedPolls = insertedPolls,
                        diagnosticDetail = replayEvidence(
                            batchCount,
                            importAttempts,
                            importedPolls,
                            insertedPolls,
                            duplicatePolls,
                            ackAttempts,
                            successfulAcks,
                            failedAcks,
                            firstIdentity,
                            lastIdentity
                        )
                    )
                }
                successfulAcks += 1L
            }

            runCatching {
                store.recordEvent(
                    "worker_spool_replayed",
                    "Replayed helper telemetry samples into app storage",
                    replayEvidence(
                        batchCount,
                        importAttempts,
                        importedPolls,
                        insertedPolls,
                        duplicatePolls,
                        ackAttempts,
                        successfulAcks,
                        failedAcks,
                        firstIdentity,
                        lastIdentity
                    )
                )
            }

            clearFailureAggregation()
            return WorkerReplayBatchResult(
                needsReplay = pending.samples.size == CollectorHelperProtocol.MAX_PENDING_WORKER_SAMPLES,
                cycleResult = PollCycleResult(
                    pollId = lastPollId,
                    ok = true,
                    category = null,
                    elapsedMs = lastElapsedMs,
                    requestCount = 0,
                    timestamp = lastTimestamp,
                    pollRowsPersisted = insertedPolls,
                    valueRowsPersisted = insertedPolls
                )
            )
        } catch (error: Throwable) {
            if (error is InterruptedException) throw error
            if (!isActive() || Thread.currentThread().isInterrupted) {
                throw InterruptedException("Worker replay interrupted").apply { initCause(error) }
            }
            return failure(
                category = "worker_replay_error",
                message = "${error::class.java.simpleName}: ${error.message ?: "no message"}",
                needsReplay = true,
                pollId = lastPollId,
                timestamp = lastTimestamp,
                elapsedMs = lastElapsedMs,
                insertedPolls = insertedPolls,
                diagnosticDetail = replayEvidence(
                    batchCount,
                    importAttempts,
                    importedPolls,
                    insertedPolls,
                    duplicatePolls,
                    ackAttempts,
                    successfulAcks,
                    failedAcks,
                    firstIdentity,
                    lastIdentity
                ) + "\n" + error.diagnosticDetail("worker replay")
            )
        }
    }

    private fun persistedInput(
        sample: TelemetryWorkerSample,
        entries: List<DirectFidEntry>,
        source: PollSampleSource
    ): PersistedPollInput {
        val snapshot = TelemetryWorkerSampleMapper.snapshot(sample, entries)
        val warning = listOfNotNull(
            snapshot.errorSummary().takeIf { it.isNotBlank() },
            sample.error?.takeIf { it.isNotBlank() },
            sample.batchStatus.takeIf { it != CollectorHelperProtocol.STATUS_OK }?.let { "batch_status=$it" },
            sample.groupFailureCount.takeIf { it > 0 }?.let { "group_failures=$it" }
        ).joinToString("; ").ifBlank { null }
        val ok = snapshot.readings.isNotEmpty()
        val category = when {
            !ok -> "autoservice_snapshot_empty"
            warning != null -> "autoservice_partial_failure"
            else -> null
        }
        val message = warning ?: if (ok) null else "worker sample returned no usable readings"
        return PersistedPollInput(
            timestamp = Instant.ofEpochMilli(sample.capturedWallMs).toString(),
            ok = ok,
            elapsedMs = sample.pollElapsedMs,
            requestCount = 1,
            errors = category?.let { "$it: $message" },
            errorCategory = category,
            errorMessage = message,
            rawResponseBody = null,
            readings = snapshot.attemptedReadings,
            source = source,
            origin = PollOrigin.REPLAY
        )
    }

    // Only explicit shape/catalogue rejection is terminal. Preserve the entire raw
    // payload in Main before notifying a source gap and acknowledging the shell file.
    private fun quarantinedInput(
        sample: TelemetryWorkerSample,
        reason: String,
        source: PollSampleSource
    ): PersistedPollInput {
        val payload = JSONObject().apply {
            put("identity", JSONObject().put("boot_id", sample.identity.bootId)
                .put("helper_generation", sample.identity.helperGeneration).put("poll_sequence", sample.identity.pollSequence))
            put("catalog_version", sample.catalogVersion)
            put("record_version", sample.recordVersion)
            put("captured_wall_ms", sample.capturedWallMs); put("captured_elapsed_ms", sample.capturedElapsedMs)
            put("poll_elapsed_ms", sample.pollElapsedMs); put("batch_status", sample.batchStatus)
            put("batch_mode", sample.batchMode); put("native_available", sample.nativeAvailable)
            put("group_failure_count", sample.groupFailureCount); put("error", sample.error ?: JSONObject.NULL)
            put("values", JSONArray().apply { sample.values.forEach { field ->
                put(JSONObject().put("field_index", field.fieldIndex).put("tx", field.tx)
                    .put("dev", field.dev).put("fid", field.fid).put("status", field.status)
                    .put("raw", field.raw ?: JSONObject.NULL).put("error", field.error ?: JSONObject.NULL)
                    .apply {
                        field.callbackSource?.let { source ->
                            put("callback_source", JSONObject()
                                .put("boot_id", source.bootId)
                                .put("helper_generation", source.helperGeneration)
                                .put("stream", source.stream)
                                .put("epoch", source.epoch)
                                .put("event_sequence", source.eventSequence)
                                .put("device", source.device)
                                .put("fid", source.fid)
                                .put("native_type", source.nativeType)
                                .put("raw_bits", source.rawBits)
                                .put("received_wall_ms", source.receivedWallMs)
                                .put("received_elapsed_ms", source.receivedElapsedMs)
                                .put("source_wall_ms", source.sourceWallMs ?: JSONObject.NULL)
                                .put("quality", source.quality))
                        }
                    })
            } })
        }
        return PersistedPollInput(timestamp = Instant.ofEpochMilli(sample.capturedWallMs).toString(),
            ok = false, elapsedMs = sample.pollElapsedMs, requestCount = 1,
            errors = "worker_sample_quarantined: $reason", errorCategory = "worker_sample_quarantined",
            errorMessage = reason, rawResponseBody = payload.toString(), readings = emptyList(),
            source = source, origin = PollOrigin.REPLAY)
    }

    private fun checkActive() {
        if (!isActive() || Thread.currentThread().isInterrupted) throw InterruptedException("Worker replay stopped")
    }

    private fun failure(
        category: String,
        message: String,
        needsReplay: Boolean,
        pollId: Long? = null,
        timestamp: String? = null,
        elapsedMs: Long = 0L,
        insertedPolls: Long = 0L,
        diagnosticDetail: String? = null
    ): WorkerReplayBatchResult {
        checkActive()
        val key = "$category:$message"
        val nowNanos = monotonicNanos()
        val sameFailure = key == lastFailureKey
        repeatedFailureCount = if (sameFailure) repeatedFailureCount + 1L else 1L
        val recurrenceDue = sameFailure &&
            nowNanos - lastFailureLoggedAtNanos >= FAILURE_RECURRENCE_NANOS
        if (!sameFailure || recurrenceDue) {
            val detail = listOf(
                diagnosticDetail ?: replayEvidence(0, 0L, 0L, 0L, 0L, 0L, 0L, 0L, null, null),
                "repeated_failures=$repeatedFailureCount",
                "error=${bounded(message)}"
            ).joinToString(" ")
            runCatching { store.recordEvent(category, "Telemetry worker replay failed", detail) }
            lastFailureKey = key
            lastFailureLoggedAtNanos = nowNanos
            repeatedFailureCount = 0L
        }
        return WorkerReplayBatchResult(
            needsReplay = needsReplay,
            cycleResult = PollCycleResult(
                pollId = pollId,
                ok = false,
                category = category,
                elapsedMs = elapsedMs,
                requestCount = 0,
                timestamp = timestamp,
                errorMessage = message,
                pollRowsPersisted = insertedPolls,
                valueRowsPersisted = insertedPolls
            )
        )
    }

    private fun deferred(
        pollId: Long? = null,
        timestamp: String? = null,
        elapsedMs: Long = 0L,
        insertedPolls: Long = 0L
    ): WorkerReplayBatchResult {
        clearFailureAggregation()
        return WorkerReplayBatchResult(
            needsReplay = true,
            cycleResult = PollCycleResult(
                pollId = pollId,
                ok = true,
                category = null,
                elapsedMs = elapsedMs,
                requestCount = 0,
                timestamp = timestamp,
                pollRowsPersisted = insertedPolls,
                valueRowsPersisted = insertedPolls,
                deferred = true
            )
        )
    }

    private fun isDeferredStatus(status: Int): Boolean =
        status == CollectorHelperProtocol.STATUS_REPLAY_PENDING ||
            status == CollectorHelperProtocol.STATUS_STALE_TOKEN

    private fun clearFailureAggregation() {
        lastFailureKey = null
        lastFailureLoggedAtNanos = 0L
        repeatedFailureCount = 0L
    }

    private fun replayEvidence(
        batchCount: Int,
        importAttempts: Long,
        importedPolls: Long,
        insertedPolls: Long,
        duplicatePolls: Long,
        ackAttempts: Long,
        successfulAcks: Long,
        failedAcks: Long,
        firstIdentity: TelemetryWorkerSampleIdentity?,
        lastIdentity: TelemetryWorkerSampleIdentity?
    ): String =
        "batch=$batchCount import_attempted=$importAttempts imported=$importedPolls " +
            "inserted=$insertedPolls duplicates=$duplicatePolls ack_attempted=$ackAttempts " +
            "ack_succeeded=$successfulAcks ack_failed=$failedAcks " +
            "first=${identityDetail(firstIdentity)} last=${identityDetail(lastIdentity)}"

    private fun identityDetail(identity: TelemetryWorkerSampleIdentity?): String = when (identity) {
        null -> "none"
        else -> "${bounded(identity.bootId, IDENTITY_COMPONENT_LIMIT)}:" +
            "${bounded(identity.helperGeneration, IDENTITY_COMPONENT_LIMIT)}:${identity.pollSequence}"
    }

    private fun bounded(value: String, limit: Int = ERROR_DETAIL_LIMIT): String =
        if (value.length <= limit) value else value.take(limit) + "..."

    private companion object {
        const val FAILURE_RECURRENCE_NANOS = 30_000_000_000L
        const val IDENTITY_COMPONENT_LIMIT = 80
        const val ERROR_DETAIL_LIMIT = 320
    }
}

class TelemetryWorkerReplayPollCycleRunner(
    private val replay: TelemetryWorkerReplayCoordinator,
    private val live: PollCycleRunner? = null
) : PollCycleRunner {
    override fun pollOnce(sessionId: Long): PollCycleResult? {
        //claim and drain the gap spool before every live read; the app writer remains authoritative
        val result = replay.replayNextBatch(sessionId)
        result.cycleResult?.let { return it }
        return live?.pollOnce(sessionId)
    }
}
