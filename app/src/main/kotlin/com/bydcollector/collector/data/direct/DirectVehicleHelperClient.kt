package com.bydcollector.collector.data.direct

import android.os.DeadObjectException
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import com.bydcollector.collector.direct.CollectorHelperProtocol
import com.bydcollector.collector.direct.TelemetryWorkerSampleIdentity
import com.bydcollector.collector.direct.SecondarySpoolBinder
import com.bydcollector.collector.direct.SecondaryTelemetrySpool
import com.bydcollector.collector.direct.CallbackSpool
import com.bydcollector.collector.direct.CallbackSpoolBinder
import com.bydcollector.collector.direct.CallbackValueSource
import com.bydcollector.collector.direct.HelperBatchMetadataCodec
import com.bydcollector.collector.direct.HelperGetLineage
import com.bydcollector.collector.direct.TelemetryCallbackBatch
import com.bydcollector.collector.data.debug.DirectDebugParameterAsset
import com.bydcollector.collector.data.callback.CallbackDelivery
import com.bydcollector.collector.telegram.TelegramHelperAttemptKey
import com.bydcollector.collector.telegram.TelegramHelperOutcome
import com.bydcollector.collector.telegram.TelegramHelperProtocol
import com.bydcollector.collector.telegram.TelegramSendMessage
import com.bydcollector.collector.util.diagnosticDetail
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

//wraps the helper binder so autoservice calls stay behind one read-only app-facing interface
class DirectVehicleHelperClient(private val retiredCallbackReplay: Boolean = false) : DirectVehicleHelper {
    private fun callbackCredentials(stream: Int): DirectStreamCredentials? =
        if (retiredCallbackReplay) DirectStreamController.retiredCredentials(stream)
        else DirectStreamController.credentials(stream)
    private val lock = Any()
    private val kpiLock = Any()

    @Volatile
    private var cached: IBinder? = null

    private data class CallbackOwner(val binder: IBinder, val bootId: String, val generation: String)
    @Volatile private var callbackOwner: CallbackOwner? = null
    @Volatile private var callbackLossObserver: ((DirectCallbackSourceLoss) -> Unit)? = null

    // Observe the connection already used by reads; no extra Binder transaction.
    internal val connectionIdentity: Any? get() = cached

    private var kpiListenerBinder: Binder? = null
    private var kpiListener: ((DirectKpiInvalidation) -> Unit)? = null
    private var kpiSubscriptionId = 0L
    private var kpiBootId: String? = null
    private var kpiGeneration: String? = null
    private var kpiSubscribePending = false
    private var earlyKpiInvalidation: DirectKpiInvalidation? = null
    private var kpiHelperBinder: IBinder? = null
    private var kpiHelperDeath: IBinder.DeathRecipient? = null

    override fun isAlive(): Boolean = ownerMode() != null

    override fun ownerMode(): DirectHelperOwnerMode? = readOwnerMode(stopOnly = false)

    override fun ownerModeForStop(): DirectHelperOwnerMode? = readOwnerMode(stopOnly = true)

    fun submitTelegram(key: TelegramHelperAttemptKey, request: TelegramSendMessage): TelegramHelperOutcome {
        TelegramHelperProtocol.validateRequest(key, request)
        return transactTelegram(CollectorHelperProtocol.TX_TELEGRAM_SUBMIT, "submit") { data ->
            TelegramHelperProtocol.writeKey(data, key)
            TelegramHelperProtocol.writeRequest(data, request)
        }
    }

    fun queryTelegram(key: TelegramHelperAttemptKey): TelegramHelperOutcome =
        transactTelegram(CollectorHelperProtocol.TX_TELEGRAM_QUERY, "query") { data ->
            TelegramHelperProtocol.writeKey(data, key)
        }

    fun reconcileTelegram(key: TelegramHelperAttemptKey): TelegramHelperOutcome =
        transactTelegram(CollectorHelperProtocol.TX_TELEGRAM_RECONCILE, "reconcile") { data ->
            TelegramHelperProtocol.writeKey(data, key)
        }

    fun acknowledgeTelegram(key: TelegramHelperAttemptKey): TelegramHelperOutcome =
        transactTelegram(CollectorHelperProtocol.TX_TELEGRAM_ACK, "acknowledge") { data ->
            TelegramHelperProtocol.writeKey(data, key)
        }

    fun recoverTelegram(key: TelegramHelperAttemptKey): TelegramHelperOutcome =
        transactTelegram(CollectorHelperProtocol.TX_TELEGRAM_RECOVER, "recover") { data ->
            TelegramHelperProtocol.writeKey(data, key)
        }

    private fun readOwnerMode(stopOnly: Boolean): DirectHelperOwnerMode? = synchronized(lock) {
        val binder = ensureBinder() ?: return@synchronized null
        readOwnerMode(binder, stopOnly)
    }

    private fun readOwnerMode(binder: IBinder, stopOnly: Boolean, preserveFailure: Boolean = false): DirectHelperOwnerMode? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
            if (!binder.transact(CollectorHelperProtocol.TX_PING, data, reply, 0)) {
                cached = null
                check(!preserveFailure) { "old helper ping transact returned false" }
                return null
            }
            if (reply.dataAvail() < 12) {
                check(!preserveFailure) { "old helper ping reply truncated: ${reply.dataAvail()} bytes" }
                return null
            }
            val status = reply.readInt()
            val protocolVersion = reply.readInt()
            val ownerMode = reply.readInt()
            val owner = ownerFromPing(status, protocolVersion, ownerMode, stopOnly)
            check(!preserveFailure || owner != null) {
                "old helper ping rejected: status=$status protocol=$protocolVersion mode=$ownerMode"
            }
            return owner
        } catch (error: Exception) {
            cached = null
            if (preserveFailure) throw error
            return null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun read(entry: DirectFidEntry): DirectHelperReadResult {
        return transactScalar(CollectorHelperProtocol.TX_READ) { data ->
            data.writeInt(entry.tx)
            data.writeInt(entry.dev)
            data.writeInt(entry.fid)
        } ?: DirectHelperReadResult(status = STATUS_NO_BINDER, raw = null, error = "helper binder unavailable")
    }

    override fun subscribeKpi(onInvalidated: (DirectKpiInvalidation) -> Unit): DirectKpiSubscriptionResult {
        var early: DirectKpiInvalidation? = null
        val result = synchronized(kpiLock) {
            val binder = ensureBinder() ?: run {
                clearKpiClientState()
                return@synchronized kpiSubscriptionFailure(STATUS_NO_BINDER, "helper binder unavailable")
            }
            clearKpiClientState()
            val listenerBinder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code != CollectorHelperProtocol.KPI_TX_INVALIDATED) return super.onTransact(code, data, reply, flags)
                    data.enforceInterface(CollectorHelperProtocol.KPI_LISTENER_DESCRIPTOR)
                    val id = data.readLong()
                    val boot = requireNotNull(data.readString()) { "KPI invalidation boot id missing" }
                    val generation = requireNotNull(data.readString()) { "KPI invalidation generation missing" }
                    val sequence = data.readLong()
                    require(id > 0L && sequence >= 0L && data.dataAvail() == 0) { "invalid KPI invalidation" }
                    val invalidation = DirectKpiInvalidation(id, boot, generation, sequence)
                    val callback = synchronized(kpiLock) {
                        if (id == kpiSubscriptionId && boot == kpiBootId && generation == kpiGeneration) {
                            kpiListener
                        } else {
                            if (kpiSubscribePending) earlyKpiInvalidation = invalidation
                            null
                        }
                    }
                    callback?.invoke(invalidation)
                    reply?.writeInt(CollectorHelperProtocol.STATUS_OK)
                    return true
                }
            }
            kpiListenerBinder = listenerBinder
            kpiListener = onInvalidated
            kpiSubscriptionId = 0L
            kpiBootId = null
            kpiGeneration = null
            kpiSubscribePending = true
            earlyKpiInvalidation = null
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                val death = IBinder.DeathRecipient { onKpiHelperDeath(binder) }
                kpiHelperBinder = binder
                kpiHelperDeath = death
                binder.linkToDeath(death, 0)
                data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
                data.writeStrongBinder(listenerBinder)
                if (!binder.transact(CollectorHelperProtocol.TX_KPI_SUBSCRIBE, data, reply, 0)) {
                    cached = null
                    clearKpiClientState()
                    return@synchronized kpiSubscriptionFailure(STATUS_TRANSACT_FALSE, "KPI subscribe transact returned false")
                }
                val status = reply.readInt()
                if (status != CollectorHelperProtocol.STATUS_OK) {
                    val error = reply.readString()
                    clearKpiClientState()
                    return@synchronized kpiSubscriptionFailure(status, error ?: "KPI subscribe failed")
                }
                val id = reply.readLong()
                val boot = requireNotNull(reply.readString()) { "KPI subscription boot id missing" }
                val generation = requireNotNull(reply.readString()) { "KPI subscription generation missing" }
                val listenerStatus = reply.readInt()
                val listenerError = reply.readString()
                require(id > 0L && boot.isNotBlank() && generation.isNotBlank()) { "invalid KPI subscription identity" }
                require(reply.dataAvail() == 0) { "unexpected KPI subscription reply" }
                kpiSubscriptionId = id
                kpiBootId = boot
                kpiGeneration = generation
                kpiSubscribePending = false
                early = earlyKpiInvalidation?.takeIf {
                    it.subscriptionId == id && it.helperBootId == boot && it.helperGeneration == generation
                }
                earlyKpiInvalidation = null
                DirectKpiSubscriptionResult(status, id, boot, generation, listenerStatus, listenerError)
            } catch (error: DeadObjectException) {
                onKpiHelperDeath(binder)
                cached = null
                clearKpiClientState()
                kpiSubscriptionFailure(STATUS_DEAD_OBJECT, error.diagnosticDetail("KPI subscribe"))
            } catch (error: Exception) {
                cached = null
                clearKpiClientState()
                kpiSubscriptionFailure(STATUS_CLIENT_ERROR, error.diagnosticDetail("KPI subscribe"))
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        early?.let { invalidation -> synchronized(kpiLock) { kpiListener }?.invoke(invalidation) }
        return result
    }

    override fun drainKpi(subscriptionId: Long): DirectKpiMailboxSnapshot = synchronized(kpiLock) {
        if (subscriptionId <= 0L || subscriptionId != kpiSubscriptionId) {
            return@synchronized kpiSnapshotFailure(subscriptionId, CollectorHelperProtocol.STATUS_INVALID_KPI_SUBSCRIPTION,
                "KPI subscription is stale")
        }
        val binder = ensureBinder() ?: run {
            clearKpiClientState()
            return@synchronized kpiSnapshotFailure(subscriptionId, STATUS_NO_BINDER, "helper binder unavailable")
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
            data.writeLong(subscriptionId)
            if (!binder.transact(CollectorHelperProtocol.TX_KPI_DRAIN, data, reply, 0)) {
                cached = null
                clearKpiClientState()
                return@synchronized kpiSnapshotFailure(subscriptionId, STATUS_TRANSACT_FALSE,
                    "KPI drain transact returned false")
            }
            val status = reply.readInt()
            if (status != CollectorHelperProtocol.STATUS_OK) {
                val error = reply.readString()
                if (status == CollectorHelperProtocol.STATUS_INVALID_KPI_SUBSCRIPTION) clearKpiClientState()
                return@synchronized kpiSnapshotFailure(subscriptionId, status, error ?: "KPI drain failed")
            }
            val id = reply.readLong()
            val boot = requireNotNull(reply.readString()) { "KPI snapshot boot id missing" }
            val generation = requireNotNull(reply.readString()) { "KPI snapshot generation missing" }
            val sequence = reply.readLong()
            val listenerStatus = reply.readInt()
            val listenerError = reply.readString()
            val count = reply.readInt()
            require(id == subscriptionId && boot == kpiBootId && generation == kpiGeneration) {
                "KPI snapshot identity mismatch"
            }
            require(sequence >= 0L && count in 0..CollectorHelperProtocol.MAX_KPI_VALUES) {
                "invalid KPI snapshot header"
            }
            require(reply.dataSize() <= MAX_KPI_REPLY_BYTES) { "oversize KPI snapshot reply" }
            val values = List(count) {
                val tx = reply.readInt()
                val dev = reply.readInt()
                val fid = reply.readInt()
                val valueStatus = reply.readInt()
                val nativeType = reply.readInt()
                val hasRaw = reply.readInt()
                require(hasRaw == 0 || hasRaw == 1) { "invalid KPI raw marker" }
                val raw = if (hasRaw == 1) reply.readInt() else null
                val bytes = reply.createByteArray()
                require(bytes == null || bytes.size <= CollectorHelperProtocol.MAX_KPI_RAW_BYTES) {
                    "oversize KPI raw payload"
                }
                val wall = reply.readLong()
                val elapsed = reply.readLong()
                val valueSequence = reply.readLong()
                val sourceKind = reply.readInt()
                val sourceEpoch = reply.readLong()
                val sourceRecordSequence = reply.readLong()
                val quality = reply.readString()
                val sourceIdentity = reply.readString()
                val startWall = reply.readLong().takeIf { it >= 0L }
                val startElapsed = reply.readLong().takeIf { it >= 0L }
                val lossReason = reply.readString()
                val diagnostic = reply.readString()
                require(wall >= 0L && elapsed >= 0L && valueSequence in 0L..sequence &&
                    sourceKind in CollectorHelperProtocol.KPI_SOURCE_CALLBACK..CollectorHelperProtocol.KPI_SOURCE_LOST &&
                    sourceEpoch >= 0L && sourceRecordSequence > 0L &&
                    (quality == null || quality.length <= CollectorHelperProtocol.MAX_KPI_QUALITY_CHARS) &&
                    (sourceIdentity == null || sourceIdentity.length <= CollectorHelperProtocol.MAX_KPI_IDENTITY_CHARS) &&
                    (lossReason == null || lossReason.length <= CollectorHelperProtocol.MAX_KPI_REASON_CHARS) &&
                    (diagnostic == null || diagnostic.length <= CollectorHelperProtocol.MAX_KPI_DIAGNOSTIC_CHARS) &&
                    ((startWall == null) == (startElapsed == null)) &&
                    (sourceIdentity == null) == (startWall == null && startElapsed == null) &&
                    (startWall == null || startElapsed != null && startElapsed <= elapsed) &&
                    (sourceKind != CollectorHelperProtocol.KPI_SOURCE_GET ||
                        (sourceIdentity != null && valueStatus == CollectorHelperProtocol.STATUS_OK)) &&
                    (sourceKind != CollectorHelperProtocol.KPI_SOURCE_CALLBACK ||
                        (sourceIdentity == null && valueStatus == CollectorHelperProtocol.STATUS_OK)) &&
                    (sourceKind != CollectorHelperProtocol.KPI_SOURCE_LOST ||
                        (valueStatus != CollectorHelperProtocol.STATUS_OK && !lossReason.isNullOrBlank()))
                ) {
                    "invalid KPI source metadata"
                }
                DirectKpiRawValue(tx, dev, fid, valueStatus, nativeType, raw, bytes, wall, elapsed,
                    valueSequence, sourceKind, sourceEpoch, sourceRecordSequence, quality,
                    sourceIdentity, startWall, startElapsed, lossReason, diagnostic)
            }
            require(reply.dataAvail() == 0) { "unexpected KPI snapshot data" }
            DirectKpiMailboxSnapshot(status, id, boot, generation, sequence, listenerStatus, listenerError, values)
        } catch (error: DeadObjectException) {
            onKpiHelperDeath(binder)
            cached = null
            clearKpiClientState()
            kpiSnapshotFailure(subscriptionId, STATUS_DEAD_OBJECT, error.diagnosticDetail("KPI drain"))
        } catch (error: Exception) {
            cached = null
            clearKpiClientState()
            kpiSnapshotFailure(subscriptionId, STATUS_CLIENT_ERROR, error.diagnosticDetail("KPI drain"))
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    override fun unsubscribeKpi(subscriptionId: Long): DirectKpiActionResult = synchronized(kpiLock) {
        if (subscriptionId <= 0L || subscriptionId != kpiSubscriptionId) {
            return@synchronized DirectKpiActionResult(CollectorHelperProtocol.STATUS_INVALID_KPI_SUBSCRIPTION,
                "KPI subscription is stale")
        }
        val binder = ensureBinder()
        if (binder == null) {
            clearKpiClientState()
            return@synchronized DirectKpiActionResult(STATUS_NO_BINDER, "helper binder unavailable")
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
            data.writeLong(subscriptionId)
            if (!binder.transact(CollectorHelperProtocol.TX_KPI_UNSUBSCRIBE, data, reply, 0)) {
                cached = null
                clearKpiClientState()
                return@synchronized DirectKpiActionResult(STATUS_TRANSACT_FALSE, "KPI unsubscribe transact returned false")
            }
            val result = DirectKpiActionResult(reply.readInt(), reply.readString())
            clearKpiClientState()
            result
        } catch (error: DeadObjectException) {
            onKpiHelperDeath(binder)
            cached = null
            clearKpiClientState()
            DirectKpiActionResult(STATUS_DEAD_OBJECT, error.diagnosticDetail("KPI unsubscribe"))
        } catch (error: Exception) {
            cached = null
            clearKpiClientState()
            DirectKpiActionResult(STATUS_CLIENT_ERROR, error.diagnosticDetail("KPI unsubscribe"))
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun onKpiHelperDeath(binder: IBinder) {
        val (callback, invalidation) = synchronized(kpiLock) {
            if (kpiHelperBinder !== binder) return
            val callback = kpiListener
            val invalidation = if (kpiSubscriptionId > 0L) DirectKpiInvalidation(
                subscriptionId = kpiSubscriptionId,
                helperBootId = kpiBootId.orEmpty(),
                helperGeneration = kpiGeneration.orEmpty(),
                sequence = null,
                sourceLost = true,
                reason = "helper_binder_died",
                diagnostic = "IBinder.DeathRecipient confirmed helper Binder death",
                observedWallMs = System.currentTimeMillis().coerceAtLeast(0L),
                observedElapsedMs = SystemClock.elapsedRealtime().coerceAtLeast(0L)
            ) else null
            if (cached === binder) cached = null
            clearKpiClientState()
            callback to invalidation
        }
        // Wake the existing drain lane; it sees the invalid subscription and reconnects.
        // No getter, Binder transaction or user callback runs under the state lock.
        if (invalidation != null) callback?.invoke(invalidation)
    }

    private fun clearKpiClientState() {
        kpiHelperDeath?.let { death -> runCatching { kpiHelperBinder?.unlinkToDeath(death, 0) } }
        kpiHelperBinder = null
        kpiHelperDeath = null
        kpiListenerBinder = null
        kpiListener = null
        kpiSubscriptionId = 0L
        kpiBootId = null
        kpiGeneration = null
        kpiSubscribePending = false
        earlyKpiInvalidation = null
    }

    override fun readBatch(entries: List<DirectFidEntry>): DirectHelperBatchResult = readBatchInternal(entries, false)

    fun readKpiBatch(entries: List<DirectFidEntry>): DirectHelperBatchResult = readBatchInternal(entries, true)

    private fun readBatchInternal(entries: List<DirectFidEntry>, kpi: Boolean): DirectHelperBatchResult {
        if (entries.isEmpty() || entries.size > CollectorHelperProtocol.MAX_BATCH_SIZE) {
            return batchFailure(entries.size, STATUS_CLIENT_ERROR, "invalid batch size: ${entries.size}")
        }
        return synchronized(lock) {
            val owner = if (kpi) null else DirectStreamController.credentials(CollectorHelperProtocol.STREAM_MAIN)
            if (!kpi && owner == null) return@synchronized batchFailure(entries.size,
                CollectorHelperProtocol.STATUS_STALE_TOKEN, "Main stream is not claimed")
            val binder = ensureBinder()
                ?: return@synchronized batchFailure(entries.size, STATUS_NO_BINDER, "helper binder unavailable")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
                if (!kpi) {
                    data.writeLong(requireNotNull(owner).controllerToken)
                    data.writeLong(owner.epoch)
                }
                data.writeInt(entries.size)
                entries.forEach { entry ->
                    data.writeInt(entry.tx)
                    data.writeInt(entry.dev)
                    data.writeInt(entry.fid)
                }
                if (!binder.transact(if (kpi) CollectorHelperProtocol.TX_KPI_READ_BATCH else CollectorHelperProtocol.TX_READ_BATCH,
                        data, reply, 0)) {
                    cached = null
                    return@synchronized batchFailure(entries.size, STATUS_TRANSACT_FALSE, "batch transact returned false")
                }
                val batchStatus = reply.readInt()
                val mode = modeName(reply.readInt())
                val nativeAvailable = reply.readInt() == 1
                val nativeGroupCount = reply.readInt()
                val fallbackGroupCount = reply.readInt()
                val fallbackReadCount = reply.readInt()
                val groupFailureCount = reply.readInt()
                val helperElapsedMs = reply.readLong()
                val returnedCount = reply.readInt()
                val batchError = reply.readString()
                val noWorkMarker = reply.readInt()
                require(noWorkMarker == 0 || noWorkMarker == 1) { "invalid no-work marker" }
                val nextDueDelayMs = reply.readLong()
                val indexBytes = reply.createByteArray() ?: error("missing batch result indices")
                val errorBytes = reply.createByteArray() ?: error("missing batch error details")
                val errorsTruncatedMarker = reply.readInt()
                require(errorsTruncatedMarker == 0 || errorsTruncatedMarker == 1) { "invalid error truncation marker" }
                require(indexBytes.size <= returnedCount * 3) { "oversize batch result indices" }
                require(errorBytes.size <= HelperBatchMetadataCodec.MAX_ERROR_DETAIL_BYTES) { "oversize batch errors" }
                require(nextDueDelayMs >= 0 && (batchError?.length ?: 0) <= 512) { "invalid batch diagnostics" }
                require(returnedCount in 0..entries.size) {
                    "batch reply count out of range: expected at most=${entries.size} actual=$returnedCount"
                }
                val noWork = noWorkMarker == 1
                require(!noWork || (batchStatus == CollectorHelperProtocol.STATUS_OK && returnedCount == 0 &&
                    nextDueDelayMs > 0L)) { "invalid empty no-work reply" }
                require(noWork || batchStatus != CollectorHelperProtocol.STATUS_OK || returnedCount > 0) {
                    "successful empty batch missing no-work state"
                }
                val requestedIndices = HelperBatchMetadataCodec.decodeIndices(indexBytes, returnedCount, entries.size).toList()
                val fieldErrors = HelperBatchMetadataCodec.decodeErrors(errorBytes, returnedCount)
                val results = List(returnedCount) {
                    val status = reply.readInt()
                    val hasRaw = reply.readInt()
                    require(hasRaw == 0 || hasRaw == 1) { "invalid raw marker: $hasRaw" }
                    val raw = if (hasRaw == 1) reply.readInt() else null
                    val error = fieldErrors[it] ?: batchError.takeIf { status != 0 && mode == "rejected" }
                    val callbackSource = CallbackValueSource.readNullable(reply, true)
                    val lineage = HelperGetLineage.readNullable(reply)?.let {
                        DirectGetLineage(
                            it.helperBootId, it.helperGeneration, it.stream, it.sourceEpoch, it.readIdentity,
                            it.recordSequence, it.startedWallMs, it.startedElapsedMs, it.completedWallMs,
                            it.completedElapsedMs, it.callbackWatermarkStart, it.callbackWatermarkEnd,
                            it.supersededByCallback
                        )
                    }
                    DirectHelperReadResult(status, raw, error, callbackSource = callbackSource, getLineage = lineage)
                }
                require(reply.dataAvail() == 0) { "unexpected batch reply payload" }
                DirectHelperBatchResult(
                    results = results,
                    requestedIndices = requestedIndices,
                    noWork = noWork,
                    nextDueDelayMs = nextDueDelayMs,
                    diagnostics = DirectBatchDiagnostics(
                        mode = mode,
                        nativeAvailable = nativeAvailable,
                        nativeGroupCount = nativeGroupCount,
                        fallbackGroupCount = fallbackGroupCount,
                        fallbackReadCount = fallbackReadCount,
                        groupFailureCount = groupFailureCount,
                        helperElapsedMs = helperElapsedMs,
                        returnedCount = returnedCount,
                        error = batchError ?: if (batchStatus == 0) null else "batch_status=$batchStatus",
                        status = batchStatus,
                        errorDetailsTruncated = errorsTruncatedMarker == 1
                    )
                )
            } catch (error: DeadObjectException) {
                cached = null
                batchFailure(entries.size, STATUS_DEAD_OBJECT, error.message ?: "dead binder")
            } catch (error: Exception) {
                batchFailure(entries.size, STATUS_CLIENT_ERROR, "${error::class.java.simpleName}: ${error.message ?: "no message"}")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    override fun readSecondaryBatch(entries: List<DirectFidEntry>): DirectHelperBatchResult =
        readSecondaryBatch(entries, DirectDebugParameterAsset.SOURCE_VERSION)

    override fun readSecondaryBatch(entries: List<DirectFidEntry>, catalogVersion: String): DirectHelperBatchResult {
        val expectedCatalogCount = DirectDebugParameterAsset.parameterCountForCatalog(catalogVersion)
            ?: return batchFailure(entries.size, STATUS_CLIENT_ERROR, "unsupported secondary catalog: $catalogVersion")
        if (entries.size != expectedCatalogCount) {
            return batchFailure(entries.size, STATUS_CLIENT_ERROR, "secondary requires complete ordered catalog $catalogVersion")
        }
        val owner = DirectStreamController.credentials(CollectorHelperProtocol.STREAM_SECONDARY)
            ?: return batchFailure(entries.size, CollectorHelperProtocol.STATUS_STALE_TOKEN, "Secondary stream is not claimed")
        return synchronized(lock) {
            val binder = ensureBinder() ?: return@synchronized batchFailure(entries.size, STATUS_NO_BINDER, "helper binder unavailable")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
                data.writeLong(owner.controllerToken)
                data.writeLong(owner.epoch)
                data.writeString(catalogVersion)
                if (!binder.transact(CollectorHelperProtocol.TX_SECONDARY_READ_BATCH, data, reply, 0)) {
                    cached = null
                    return@synchronized batchFailure(entries.size, STATUS_TRANSACT_FALSE, "secondary live transact returned false")
                }
                require(reply.dataSize() <= SecondarySpoolBinder.MAX_REPLY_BYTES) { "oversize secondary live reply" }
                val status = reply.readInt()
                val mode = modeName(reply.readInt())
                val native = reply.readInt() == 1
                val nativeGroups = reply.readInt()
                val fallbackGroups = reply.readInt()
                val fallbackReads = reply.readInt()
                val groupFailures = reply.readInt()
                val elapsed = reply.readLong()
                val count = reply.readInt()
                val batchError = reply.readString()
                val noWorkMarker = reply.readInt()
                require(noWorkMarker == 0 || noWorkMarker == 1) { "invalid secondary no-work marker" }
                val nextDueDelayMs = reply.readLong()
                val indexBytes = reply.createByteArray() ?: error("missing secondary result indices")
                val errorBytes = reply.createByteArray() ?: error("missing secondary error details")
                val errorsTruncatedMarker = reply.readInt()
                require(errorsTruncatedMarker == 0 || errorsTruncatedMarker == 1) { "invalid secondary error truncation marker" }
                val catalog = reply.readString()
                val statuses = reply.createIntArray() ?: error("missing secondary statuses")
                val presence = reply.createByteArray() ?: error("missing secondary presence")
                val raws = reply.createIntArray() ?: error("missing secondary raw values")
                val callbackCached = reply.createByteArray() ?: error("missing secondary callback presence")
                require(count in 0..entries.size && statuses.size == count && raws.size == count &&
                    presence.size == (count + 7) / 8 && callbackCached.size == (count + 7) / 8
                ) { "invalid secondary packed payload" }
                require(indexBytes.size <= count * 3) { "oversize secondary result indices" }
                require(errorBytes.size <= HelperBatchMetadataCodec.MAX_ERROR_DETAIL_BYTES) { "oversize secondary errors" }
                require(reply.dataAvail() == 0) { "unexpected secondary callback payload" }
                require(catalog == catalogVersion) { "secondary catalog mismatch: expected=$catalogVersion actual=$catalog" }
                require(elapsed >= 0 && nextDueDelayMs >= 0 && (batchError?.length ?: 0) <= 512 &&
                    listOf(nativeGroups, fallbackGroups, fallbackReads, groupFailures).all { it >= 0 }) {
                    "invalid secondary diagnostics"
                }
                val noWork = noWorkMarker == 1
                require(!noWork || (status == CollectorHelperProtocol.STATUS_OK && count == 0 && nextDueDelayMs > 0L)) {
                    "invalid empty secondary no-work reply"
                }
                require(noWork || status != CollectorHelperProtocol.STATUS_OK || count > 0) {
                    "successful empty secondary batch missing no-work state"
                }
                val requestedIndices = HelperBatchMetadataCodec.decodeIndices(indexBytes, count, entries.size).toList()
                val fieldErrors = HelperBatchMetadataCodec.decodeErrors(errorBytes, count)
                if (count == 0 && status != CollectorHelperProtocol.STATUS_OK) {
                    return@synchronized batchFailure(entries.size, status, batchError ?: "secondary live unavailable")
                }
                DirectHelperBatchResult(
                    results = List(count) { i ->
                        val raw = if ((presence[i / 8].toInt() and (1 shl (i % 8))) != 0) raws[i] else null
                        val cachedValue = (callbackCached[i / 8].toInt() and (1 shl (i % 8))) != 0
                        require(!cachedValue || raw != null) { "secondary callback cache marker without raw" }
                        DirectHelperReadResult(statuses[i], raw, fieldErrors[i], callbackCached = cachedValue)
                    },
                    requestedIndices = requestedIndices,
                    noWork = noWork,
                    nextDueDelayMs = nextDueDelayMs,
                    diagnostics = DirectBatchDiagnostics(mode, native, nativeGroups, fallbackGroups, fallbackReads,
                        groupFailures, elapsed, count, batchError, status, errorsTruncatedMarker == 1)
                )
            } catch (error: DeadObjectException) {
                cached = null
                batchFailure(entries.size, STATUS_DEAD_OBJECT, error.message ?: "dead binder")
            } catch (error: Exception) {
                batchFailure(entries.size, STATUS_CLIENT_ERROR, "${error::class.java.simpleName}: ${error.message ?: "no message"}")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun streamControl(
        action: Int, nonce: String, controllerToken: Long, stream: Int, epoch: Long, value: Int
    ): DirectStreamControlResult = synchronized(lock) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            val binder = ensureBinder(throwOnError = true)
                ?: return@synchronized DirectStreamControlResult(STATUS_NO_BINDER, error = "helper binder unavailable")
            require(nonce.isNotEmpty() && nonce.length <= 64) { "invalid controller nonce" }
            data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
            data.writeInt(action)
            data.writeString(nonce)
            data.writeLong(controllerToken)
            data.writeInt(stream)
            data.writeLong(epoch)
            data.writeInt(value)
            if (!binder.transact(CollectorHelperProtocol.TX_STREAM_CONTROL, data, reply, 0)) {
                cached = null
                return@synchronized DirectStreamControlResult(STATUS_TRANSACT_FALSE, error = "stream control transact returned false")
            }
            require(reply.dataSize() <= CollectorHelperProtocol.STREAM_CONTROL_MAX_REPLY_BYTES) { "oversize stream control reply" }
            val result = DirectStreamControlResult(reply.readInt(), reply.readLong(), reply.readLong(), reply.readLong(), reply.readLong(), reply.readLong(), reply.readString())
            require(reply.dataAvail() == 0 && result.controllerToken >= 0 && result.mainEpoch >= 0 && result.secondaryEpoch >= 0 && result.businessEpoch >= 0 &&
                result.leaseExpiresElapsedMs >= 0 && (result.error?.length ?: 0) <= CollectorHelperProtocol.STREAM_CONTROL_MAX_ERROR_CHARS
            ) { "invalid stream control reply" }
            result
        } catch (error: DeadObjectException) {
            cached = null
            DirectStreamControlResult(STATUS_DEAD_OBJECT, error = error.diagnosticDetail("stream control action=$action stream=$stream"), cause = error)
        } catch (error: Exception) {
            DirectStreamControlResult(STATUS_CLIENT_ERROR, error = error.diagnosticDetail("stream control action=$action stream=$stream"), cause = error)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun secondarySpoolStatus(): SecondarySpoolStatus = synchronized(lock) {
        val binder = ensureBinder() ?: return@synchronized SecondarySpoolStatus(STATUS_NO_BINDER, error = "helper binder unavailable")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
            if (!binder.transact(CollectorHelperProtocol.TX_SECONDARY_STATUS, data, reply, 0)) {
                cached = null
                return@synchronized SecondarySpoolStatus(STATUS_TRANSACT_FALSE, error = "secondary status transact returned false")
            }
            require(reply.dataSize() <= 4096) { "oversize secondary status" }
            val status = reply.readInt()
            val ready = reply.readInt()
            val busy = reply.readInt()
            val error = reply.readString()
            val catalogVersion = reply.readString()
            val catalogFieldCount = reply.readInt()
            val catalogProfile = reply.readString()
            val catalogDiagnostic = reply.readString()
            require(ready >= 0 && busy in 0..1 && reply.dataAvail() == 0 && (error?.length ?: 0) <= 512 &&
                (catalogVersion?.let { DirectDebugParameterAsset.parameterCountForCatalog(it) } == catalogFieldCount) &&
                (catalogProfile == "CANFD" || catalogProfile == "NON_CANFD" || catalogProfile == "UNKNOWN") &&
                (catalogDiagnostic?.length ?: 0) <= 512
            ) {
                "invalid secondary status"
            }
            SecondarySpoolStatus(status, ready, busy == 1, error,
                catalogVersion, catalogFieldCount, catalogProfile, catalogDiagnostic)
        } catch (error: DeadObjectException) {
            cached = null
            SecondarySpoolStatus(STATUS_DEAD_OBJECT, error = error.message ?: "dead binder")
        } catch (error: Exception) {
            SecondarySpoolStatus(STATUS_CLIENT_ERROR, error = "${error::class.java.simpleName}: ${error.message ?: "no message"}")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    /** Capture live helper identity before draining an old spool; spool records can belong to dead owners. */
    fun observeCallbackSource(stream: Int, retainedOwners: Set<Pair<String, String>> = emptySet(),
        onConfirmedDeath: (DirectCallbackSourceLoss) -> Unit) = synchronized(lock) {
        callbackLossObserver = onConfirmedDeath
        val binder = checkNotNull(ensureBinder()) { "helper binder unavailable" }
        if (callbackOwner?.binder !== binder) awaitCallbackBatch(stream, {}, onConfirmedDeath).close()
        checkNotNull(callbackOwner) { "callback registration has no source owner" }.let { owner ->
            retainedOwners.filter { it.first != owner.bootId || it.second != owner.generation }.forEach { previous ->
                onConfirmedDeath(DirectCallbackSourceLoss(previous.first, previous.second, "helper_replaced",
                    "Persisted source owner differs from the attached helper", System.currentTimeMillis(),
                    android.os.SystemClock.elapsedRealtime()))
            }
            owner.bootId to owner.generation
        }
    }

    /** One-shot batch wake; the atomic helper-side queue check also covers attach/reconnect. */
    fun awaitCallbackBatch(
        stream: Int,
        onReady: () -> Unit,
        onConfirmedDeath: (DirectCallbackSourceLoss) -> Unit = {}
    ): AutoCloseable = synchronized(lock) {
        callbackLossObserver = onConfirmedDeath
        val owner = checkNotNull(callbackCredentials(stream)) { "Callback stream is not claimed" }
        val binder = checkNotNull(ensureBinder()) { "helper binder unavailable" }
        val pending = java.util.concurrent.atomic.AtomicBoolean(true)
        fun wake() { pending.set(false); onReady() }
        val listener = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != CollectorHelperProtocol.CALLBACK_TX_READY) return super.onTransact(code, data, reply, flags)
                data.enforceInterface(CollectorHelperProtocol.CALLBACK_LISTENER_DESCRIPTOR)
                require(data.dataAvail() == 0) { "invalid callback wake" }
                wake()
                return true
            }
        }
        val dead = java.util.concurrent.atomic.AtomicBoolean(false)
        val death = IBinder.DeathRecipient {
            dead.set(true)
            reportCallbackSourceLoss(binder, "helper_binder_died", "Binder DeathRecipient notification")
            if (cached === binder) cached = null
            wake()
        }
        fun exchange(transaction: Int): Boolean {
            val data = Parcel.obtain(); val reply = Parcel.obtain()
            try {
                writeCallbackCredentials(data, owner.controllerToken, stream, owner.epoch)
                data.writeStrongBinder(listener)
                check(binder.transact(transaction, data, reply, 0)) { "callback wait transaction rejected" }
                val status = reply.readInt(); val error = reply.readString(); val ready = reply.readInt()
                val boot = reply.readString(); val generation = reply.readString()
                check(status == CollectorHelperProtocol.STATUS_OK) { error ?: "callback wait failed: $status" }
                require(ready in 0..1 && !boot.isNullOrBlank() && boot.length <= 256 &&
                    !generation.isNullOrBlank() && generation.length <= 256 && reply.dataAvail() == 0) {
                    "invalid callback wait reply"
                }
                val previous = callbackOwner
                if (previous != null && (previous.bootId != boot || previous.generation != generation)) {
                    reportCallbackSourceLoss(previous.binder, "helper_replaced", "Callback owner identity changed")
                }
                callbackOwner = CallbackOwner(binder, boot, generation)
                if (dead.get()) reportCallbackSourceLoss(binder, "helper_binder_died", "Binder died during callback wait registration")
                return ready == 1
            } finally { data.recycle(); reply.recycle() }
        }
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        val subscription = AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                runCatching { binder.unlinkToDeath(death, 0) }
                if (pending.getAndSet(false)) runCatching { exchange(CollectorHelperProtocol.TX_CALLBACK_CANCEL_WAIT) }
            }
        }
        try {
            binder.linkToDeath(death, 0)
            if (exchange(CollectorHelperProtocol.TX_CALLBACK_AWAIT)) wake()
            subscription
        } catch (error: Exception) {
            if (error is DeadObjectException) {
                reportCallbackSourceLoss(binder, "helper_binder_died", error.stackTraceToString())
            }
            subscription.close()
            throw error
        }
    }

    private fun reportCallbackSourceLoss(binder: IBinder, reason: String, diagnostic: String) {
        val owner = callbackOwner?.takeIf { it.binder === binder } ?: return
        val loss = DirectCallbackSourceLoss(owner.bootId, owner.generation, reason, diagnostic,
            System.currentTimeMillis().coerceAtLeast(0L), SystemClock.elapsedRealtime())
        try {
            callbackLossObserver?.invoke(loss)
        } catch (error: Exception) {
            Log.e("BydCollector", "Could not enqueue confirmed helper source loss: $reason", error)
        }
    }

    fun callbackSpoolStatus(stream: Int): CallbackSpoolStatus {
        val owner = callbackCredentials(stream)
            ?: return CallbackSpoolStatus(CollectorHelperProtocol.STATUS_STALE_TOKEN, error = "Callback stream is not claimed")
        val request = synchronized(callbackStatusRequests) {
            callbackStatusRequests[stream]?.takeUnless { it.task.isDone } ?: run {
                val task = FutureTask { readCallbackSpoolStatus(stream, owner) }
                CallbackStatusRequest(owner, task, System.nanoTime()).also { next ->
                    callbackStatusRequests[stream] = next
                    try {
                        callbackStatusExecutor.execute(task)
                    } catch (error: Exception) {
                        callbackStatusRequests.remove(stream)
                        return CallbackSpoolStatus(STATUS_CLIENT_ERROR, error = error.diagnosticDetail("callback status worker start"))
                    }
                }
            }
        }
        if (request.owner != owner) return CallbackSpoolStatus(CollectorHelperProtocol.STATUS_STALE_TOKEN,
            error = "Callback status request belongs to a previous stream owner; awaiting its termination")
        try {
            request.timeout?.let { return CallbackSpoolStatus(STATUS_CALLBACK_STATUS_TIMEOUT,
                error = it.diagnosticDetail("callback status stream=$stream; original request still in flight")) }
            val remaining = (TimeUnit.MILLISECONDS.toNanos(CALLBACK_STATUS_TIMEOUT_MS) -
                (System.nanoTime() - request.startedNanos)).coerceAtLeast(0L)
            val result = request.task.get(remaining, TimeUnit.NANOSECONDS)
            if (System.nanoTime() - request.startedNanos >= TimeUnit.MILLISECONDS.toNanos(CALLBACK_STATUS_TIMEOUT_MS))
                throw TimeoutException("Callback status reply arrived after its deadline")
            if (request.timeout != null) return CallbackSpoolStatus(STATUS_CALLBACK_STATUS_TIMEOUT,
                error = request.timeout!!.diagnosticDetail("callback status stream=$stream; expired reply discarded"))
            if (callbackCredentials(stream) != owner)
                return CallbackSpoolStatus(CollectorHelperProtocol.STATUS_STALE_TOKEN,
                    error = "Callback stream owner changed while reading status; reply discarded")
            return result
        } catch (error: TimeoutException) {
            // Binder is not interruptible: retain this slot instead of spawning replacement calls.
            request.timeout = error
            return CallbackSpoolStatus(STATUS_CALLBACK_STATUS_TIMEOUT,
                error = error.diagnosticDetail("callback status stream=$stream exceeded ${CALLBACK_STATUS_TIMEOUT_MS}ms"))
        } catch (error: ExecutionException) {
            return CallbackSpoolStatus(STATUS_CLIENT_ERROR,
                error = (error.cause ?: error).diagnosticDetail("callback status worker"))
        }
    }

    private fun readCallbackSpoolStatus(stream: Int, owner: DirectStreamCredentials): CallbackSpoolStatus = synchronized(lock) {
        val binder = ensureBinder()
            ?: return@synchronized CallbackSpoolStatus(STATUS_NO_BINDER, error = "helper binder unavailable")
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            writeCallbackCredentials(data, owner.controllerToken, stream, owner.epoch)
            if (!binder.transact(CollectorHelperProtocol.TX_CALLBACK_STATUS, data, reply, 0)) {
                cached = null
                return@synchronized CallbackSpoolStatus(STATUS_TRANSACT_FALSE, error = "callback status transact returned false")
            }
            require(reply.dataSize() <= 4096) { "oversize callback status" }
            val status = reply.readInt(); val footprint = reply.readLong(); val ready = reply.readInt(); val bad = reply.readInt()
            val lossMarker = reply.readInt()
            require(lossMarker in 0..1) { "invalid callback loss marker" }
            val loss = if (lossMarker == 1) CallbackLoss(reply.readLong(), reply.readLong(), reply.readLong(), reply.readString() ?: error("missing loss reason")) else null
            val error = reply.readString()
            val liveRetainedBytes = reply.readLong()
            val boot = reply.readString(); val generation = reply.readString()
            val sourceEpoch = reply.readLong(); val frontier = reply.readLong(); val pending = reply.readInt()
            require(footprint >= 0 && ready >= 0 && bad >= 0 && reply.dataAvail() == 0 &&
                liveRetainedBytes >= 0 &&
                (loss == null || (loss.count > 0 && loss.firstWallMs >= 0 && loss.lastWallMs >= loss.firstWallMs && loss.reason.length <= 128))
            ) { "invalid callback status reply" }
            require(pending in 0..1 && (status != CollectorHelperProtocol.STATUS_OK ||
                (!boot.isNullOrBlank() && !generation.isNullOrBlank() && sourceEpoch >= 0 && frontier >= 0)))
            CallbackSpoolStatus(status, footprint, ready, bad, loss, error, liveRetainedBytes,
                boot, generation, sourceEpoch, frontier, pending == 1)
        } catch (error: DeadObjectException) {
            reportCallbackSourceLoss(binder, "helper_binder_died", error.stackTraceToString())
            cached = null; CallbackSpoolStatus(STATUS_DEAD_OBJECT, error = error.diagnosticDetail("callback status"))
        } catch (error: Exception) {
            CallbackSpoolStatus(STATUS_CLIENT_ERROR, error = error.diagnosticDetail("callback status"))
        } finally { data.recycle(); reply.recycle() }
    }

    fun callbackSpoolPage(
        stream: Int,
        descriptor: CallbackSpool.Descriptor? = null,
        offset: Long = 0,
        limit: Int = CallbackSpool.MAX_SLICE_BYTES
    ): CallbackSpoolPage {
        fun failure(status: Int, error: String) = CallbackSpoolPage(status, error = error)
        if (!CollectorHelperProtocol.isCallbackStream(stream) ||
            offset < 0 || limit !in 1..CallbackSpool.MAX_SLICE_BYTES || (descriptor == null && offset != 0L) ||
            (descriptor != null && descriptor.stream != stream)) return failure(STATUS_CLIENT_ERROR, "invalid callback page request")
        return synchronized(lock) {
            val owner = callbackCredentials(stream)
                ?: return@synchronized failure(CollectorHelperProtocol.STATUS_STALE_TOKEN, "Callback stream is not claimed")
            val binder = ensureBinder() ?: return@synchronized failure(STATUS_NO_BINDER, "helper binder unavailable")
            val data = Parcel.obtain(); val reply = Parcel.obtain()
            try {
                writeCallbackCredentials(data, owner.controllerToken, stream, owner.epoch)
                CallbackSpoolBinder.writeDescriptor(data, descriptor); data.writeLong(offset); data.writeInt(limit)
                if (!binder.transact(CollectorHelperProtocol.TX_CALLBACK_PENDING_PAGE, data, reply, 0)) {
                    cached = null; return@synchronized failure(STATUS_TRANSACT_FALSE, "callback page transact returned false")
                }
                require(reply.dataSize() <= CallbackSpoolBinder.MAX_REPLY_BYTES) { "oversize callback page reply" }
                val status = reply.readInt(); val responseError = reply.readString()
                val selected = CallbackSpoolBinder.readDescriptor(reply); val returnedOffset = reply.readLong()
                val bytes = reply.createByteArray() ?: error("missing callback page bytes")
                require(bytes.size <= limit && reply.dataAvail() == 0) { "invalid callback page payload" }
                if (status == CollectorHelperProtocol.STATUS_OK) {
                    require(returnedOffset == offset) { "callback page offset mismatch" }
                    if (selected == null) require(descriptor == null && bytes.isEmpty()) { "callback batch disappeared" }
                    else {
                        require(selected.stream == stream && returnedOffset <= selected.length && bytes.size.toLong() <= selected.length - returnedOffset) {
                            "callback page exceeds batch"
                        }
                        if (descriptor != null) require(selected == descriptor) { "callback descriptor changed during paging" }
                    }
                }
                CallbackSpoolPage(status, selected, returnedOffset, bytes, responseError)
            } catch (error: DeadObjectException) {
                reportCallbackSourceLoss(binder, "helper_binder_died", error.stackTraceToString())
                cached = null; failure(STATUS_DEAD_OBJECT, error.message ?: "dead binder")
            } catch (error: Exception) {
                failure(STATUS_CLIENT_ERROR, "${error::class.java.simpleName}: ${error.message ?: "no message"}")
            } finally { data.recycle(); reply.recycle() }
        }
    }

    /** Downloads and validates one immutable batch. The caller ACKs only after its SQLite commit. */
    fun drainCallbackBatch(stream: Int): CallbackBatchDownload {
        var page = callbackSpoolPage(stream)
        if (!page.ok) return CallbackBatchDownload(page.status, error = page.error)
        val descriptor = page.descriptor ?: return CallbackBatchDownload(CollectorHelperProtocol.STATUS_OK)
        val payload = try {
            require(descriptor.length in 1..TelemetryCallbackBatch.MAX_BYTES.toLong()) { "invalid callback batch length" }
            val bytes = ByteArrayOutputStream(descriptor.length.toInt())
            var offset = 0L
            while (offset < descriptor.length) {
                if (offset != 0L) page = callbackSpoolPage(stream, descriptor, offset)
                require(page.ok && page.descriptor == descriptor && page.offset == offset && page.bytes.isNotEmpty()) {
                    page.error ?: "callback paging failed"
                }
                bytes.write(page.bytes)
                offset += page.bytes.size
            }
            bytes.toByteArray()
        } catch (error: Exception) {
            return CallbackBatchDownload(STATUS_CLIENT_ERROR, descriptor = descriptor,
                error = "${error::class.java.simpleName}: ${error.message ?: "no message"}")
        }
        return try {
            require(payload.size.toLong() == descriptor.length && TelemetryCallbackBatch.digest(payload) == descriptor.sha256) {
                "callback batch digest mismatch"
            }
            val batch = TelemetryCallbackBatch.decode(payload)
            require(batch.identity() == descriptor.identity && batch.stream == stream &&
                batch.bootId == descriptor.bootId && batch.helperGeneration == descriptor.helperGeneration &&
                batch.epoch == descriptor.epoch && batch.batchSequence == descriptor.batchSequence
            ) { "callback batch identity mismatch" }
            CallbackBatchDownload(CollectorHelperProtocol.STATUS_OK, descriptor, batch,
                if (descriptor.spoolOrder < 0) CallbackDelivery.LIVE else CallbackDelivery.REPLAY)
        } catch (error: Exception) {
            CallbackBatchDownload(STATUS_CLIENT_ERROR, descriptor = descriptor,
                error = "${error::class.java.simpleName}: ${error.message ?: "no message"}",
                permanentFormatError = true)
        }
    }

    /** Call only after the exact callback batch transaction has committed durably. */
    fun acknowledgeCallbackSpool(stream: Int, descriptor: CallbackSpool.Descriptor): CallbackSpoolActionResult = synchronized(lock) {
        callbackSpoolAction(CollectorHelperProtocol.TX_CALLBACK_ACK, stream, descriptor, null)
    }

    fun quarantineCallbackSpool(stream: Int, descriptor: CallbackSpool.Descriptor, reason: String): CallbackSpoolActionResult = synchronized(lock) {
        callbackSpoolAction(CollectorHelperProtocol.TX_CALLBACK_QUARANTINE, stream, descriptor, reason.take(512))
    }

    private fun callbackSpoolAction(
        transaction: Int, stream: Int, descriptor: CallbackSpool.Descriptor, reason: String?
    ): CallbackSpoolActionResult = synchronized(lock) {
        if (descriptor.stream != stream) return@synchronized CallbackSpoolActionResult(STATUS_CLIENT_ERROR, error = "callback stream mismatch")
        val owner = callbackCredentials(stream)
            ?: return@synchronized CallbackSpoolActionResult(CollectorHelperProtocol.STATUS_STALE_TOKEN, error = "Callback stream is not claimed")
        val binder = ensureBinder()
            ?: return@synchronized CallbackSpoolActionResult(STATUS_NO_BINDER, error = "helper binder unavailable")
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            writeCallbackCredentials(data, owner.controllerToken, stream, owner.epoch)
            CallbackSpoolBinder.writeDescriptor(data, descriptor)
            if (transaction == CollectorHelperProtocol.TX_CALLBACK_QUARANTINE) data.writeString(reason)
            if (!binder.transact(transaction, data, reply, 0)) {
                cached = null
                return@synchronized CallbackSpoolActionResult(STATUS_TRANSACT_FALSE, error = "callback action transact returned false")
            }
            val status = reply.readInt(); val affected = reply.readInt(); val error = reply.readString()
            require(affected in 0..1 && reply.dataAvail() == 0) { "invalid callback ACK reply" }
            CallbackSpoolActionResult(status, affected, error)
        } catch (error: DeadObjectException) {
            reportCallbackSourceLoss(binder, "helper_binder_died", error.stackTraceToString())
            cached = null; CallbackSpoolActionResult(STATUS_DEAD_OBJECT, error = error.message ?: "dead binder")
        } catch (error: Exception) {
            CallbackSpoolActionResult(STATUS_CLIENT_ERROR, error = "${error::class.java.simpleName}: ${error.message ?: "no message"}")
        } finally { data.recycle(); reply.recycle() }
    }

    private fun writeCallbackCredentials(data: Parcel, token: Long, stream: Int, epoch: Long) {
        data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
        data.writeLong(token); data.writeInt(stream); data.writeLong(epoch)
    }

    fun secondarySpoolPage(
        descriptor: SecondaryTelemetrySpool.Descriptor? = null,
        offset: Long = 0,
        limit: Int = SecondaryTelemetrySpool.MAX_SLICE_BYTES
    ): SecondarySpoolPage {
        fun failure(status: Int, error: String) = SecondarySpoolPage(status, null, 0, byteArrayOf(), error)
        if (offset < 0 || limit !in 1..SecondaryTelemetrySpool.MAX_SLICE_BYTES ||
            (descriptor == null && offset != 0L)
        ) return failure(STATUS_CLIENT_ERROR, "invalid secondary page request")
        return synchronized(lock) {
            val binder = ensureBinder() ?: return@synchronized failure(STATUS_NO_BINDER, "helper binder unavailable")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
                SecondarySpoolBinder.writeDescriptor(data, descriptor)
                data.writeLong(offset)
                data.writeInt(limit)
                if (!binder.transact(CollectorHelperProtocol.TX_SECONDARY_PENDING_PAGE, data, reply, 0)) {
                    cached = null
                    return@synchronized failure(STATUS_TRANSACT_FALSE, "secondary page transact returned false")
                }
                require(reply.dataSize() <= SecondarySpoolBinder.MAX_REPLY_BYTES) { "oversize secondary reply" }
                val status = reply.readInt()
                val responseError = reply.readString()
                val selected = SecondarySpoolBinder.readDescriptor(reply)
                val returnedOffset = reply.readLong()
                val bytes = reply.createByteArray() ?: error("missing secondary page bytes")
                require(bytes.size <= limit) { "oversize secondary page" }
                require(reply.dataAvail() == 0) { "unexpected secondary reply data" }
                if (status == CollectorHelperProtocol.STATUS_OK) {
                    require(returnedOffset == offset) { "secondary page offset mismatch" }
                    if (selected == null) {
                        require(descriptor == null && bytes.isEmpty()) { "secondary record disappeared" }
                    } else {
                        require(returnedOffset <= selected.length && bytes.size.toLong() <= selected.length - returnedOffset) {
                            "secondary page exceeds record"
                        }
                        if (descriptor != null) require(
                            selected.identity == descriptor.identity && selected.sha256 == descriptor.sha256 &&
                                selected.length == descriptor.length && selected.spoolOrder == descriptor.spoolOrder &&
                                selected.kind == descriptor.kind && selected.fileName == descriptor.fileName &&
                                selected.capturedWallMs == descriptor.capturedWallMs &&
                                selected.capturedElapsedMs == descriptor.capturedElapsedMs
                        ) { "secondary descriptor changed during paging" }
                    }
                }
                SecondarySpoolPage(status, selected, returnedOffset, bytes, responseError)
            } catch (error: DeadObjectException) {
                cached = null
                failure(STATUS_DEAD_OBJECT, error.message ?: "dead binder")
            } catch (error: Exception) {
                failure(STATUS_CLIENT_ERROR, "${error::class.java.simpleName}: ${error.message ?: "no message"}")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun acknowledgeSecondarySpool(descriptor: SecondaryTelemetrySpool.Descriptor): SecondarySpoolActionResult =
        secondarySpoolAction(CollectorHelperProtocol.TX_SECONDARY_ACK, descriptor, null)

    fun quarantineSecondarySpool(
        descriptor: SecondaryTelemetrySpool.Descriptor,
        reason: String
    ): SecondarySpoolActionResult = secondarySpoolAction(
        CollectorHelperProtocol.TX_SECONDARY_QUARANTINE, descriptor, reason.take(512)
    )

    private fun secondarySpoolAction(
        transaction: Int,
        descriptor: SecondaryTelemetrySpool.Descriptor,
        reason: String?
    ): SecondarySpoolActionResult = synchronized(lock) {
        val binder = ensureBinder() ?: return@synchronized SecondarySpoolActionResult(
            STATUS_NO_BINDER, error = "helper binder unavailable"
        )
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
            SecondarySpoolBinder.writeDescriptor(data, descriptor)
            if (transaction == CollectorHelperProtocol.TX_SECONDARY_QUARANTINE) data.writeString(reason)
            if (!binder.transact(transaction, data, reply, 0)) {
                cached = null
                return@synchronized SecondarySpoolActionResult(STATUS_TRANSACT_FALSE, error = "secondary action transact returned false")
            }
            val status = reply.readInt()
            val affected = reply.readInt()
            require(affected >= 0) { "negative secondary action count" }
            if (transaction == CollectorHelperProtocol.TX_SECONDARY_ACK) require(affected <= 1) { "invalid ACK count" }
            val error = reply.readString()
            require(reply.dataAvail() == 0) { "unexpected secondary action reply" }
            SecondarySpoolActionResult(status, affected, error)
        } catch (error: DeadObjectException) {
            cached = null
            SecondarySpoolActionResult(STATUS_DEAD_OBJECT, error = error.message ?: "dead binder")
        } catch (error: Exception) {
            SecondarySpoolActionResult(STATUS_CLIENT_ERROR, error = "${error::class.java.simpleName}: ${error.message ?: "no message"}")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun pendingWorkerSamples(limit: Int): PendingTelemetryWorkerSamples {
        if (limit !in 1..CollectorHelperProtocol.MAX_PENDING_WORKER_SAMPLES) {
            return pendingFailure(STATUS_CLIENT_ERROR, "invalid pending sample limit: $limit")
        }
        return synchronized(lock) {
            val binder = ensureBinder()
                ?: return@synchronized pendingFailure(STATUS_NO_BINDER, "helper binder unavailable")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
                data.writeInt(limit)
                if (!binder.transact(CollectorHelperProtocol.TX_WORKER_PENDING, data, reply, 0)) {
                    cached = null
                    return@synchronized pendingFailure(STATUS_TRANSACT_FALSE, "pending transact returned false")
                }
                val status = reply.readInt()
                val error = reply.readString()
                val count = reply.readInt()
                require(count in 0..limit) { "invalid pending sample count: $count" }
                PendingTelemetryWorkerSamples(
                    status = status,
                    samples = List(count) { readWorkerSample(reply) },
                    error = error
                )
            } catch (error: DeadObjectException) {
                cached = null
                pendingFailure(STATUS_DEAD_OBJECT, error.message ?: "dead binder")
            } catch (error: Exception) {
                pendingFailure(STATUS_CLIENT_ERROR, "${error::class.java.simpleName}: ${error.message ?: "no message"}")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    fun acknowledgeWorkerSample(
        identity: TelemetryWorkerSampleIdentity,
        acknowledgedAtMs: Long
    ): TelemetryWorkerAckResult {
        if (acknowledgedAtMs < 0) return ackFailure(STATUS_CLIENT_ERROR, "acknowledgedAtMs must be non-negative")
        return synchronized(lock) {
            val binder = ensureBinder()
                ?: return@synchronized ackFailure(STATUS_NO_BINDER, "helper binder unavailable")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
                data.writeString(identity.bootId)
                data.writeString(identity.helperGeneration)
                data.writeLong(identity.pollSequence)
                data.writeLong(acknowledgedAtMs)
                if (!binder.transact(CollectorHelperProtocol.TX_WORKER_ACK, data, reply, 0)) {
                    cached = null
                    return@synchronized ackFailure(STATUS_TRANSACT_FALSE, "ack transact returned false")
                }
                val status = reply.readInt()
                val updated = reply.readInt()
                require(updated == 0 || updated == 1) { "invalid ack update marker: $updated" }
                TelemetryWorkerAckResult(status, updated == 1, reply.readString())
            } catch (error: DeadObjectException) {
                cached = null
                ackFailure(STATUS_DEAD_OBJECT, error.message ?: "dead binder")
            } catch (error: Exception) {
                ackFailure(STATUS_CLIENT_ERROR, "${error::class.java.simpleName}: ${error.message ?: "no message"}")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    override fun requestStop(ownerMode: DirectHelperOwnerMode): DirectHelperStopResult {
        return synchronized(lock) {
            val binder = ensureBinder()
                ?: return@synchronized stopFailure(STATUS_NO_BINDER, "helper binder unavailable")
            requestStop(binder, ownerMode)
        }
    }

    /** Keep the original Binder: a timed-out stop must never resolve the replacement's service. */
    fun requestStopForReplacement(): DirectHelperStopResult = synchronized(lock) {
        val binder = ensureBinder()
            ?: return@synchronized stopFailure(STATUS_NO_BINDER, "helper binder unavailable")
        val mode = readOwnerMode(binder, stopOnly = true, preserveFailure = true)
            ?: return@synchronized stopFailure(STATUS_NO_BINDER, "old helper lifecycle handshake unavailable")
        if (Thread.currentThread().isInterrupted) {
            return@synchronized stopFailure(STATUS_CLIENT_ERROR, "old helper stop cancelled")
        }
        requestStop(binder, mode)
    }

    private fun requestStop(binder: IBinder, ownerMode: DirectHelperOwnerMode): DirectHelperStopResult {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
            data.writeInt(ownerMode.protocolValue)
            if (!binder.transact(CollectorHelperProtocol.TX_STOP_OWNER, data, reply, 0)) {
                cached = null
                return stopFailure(STATUS_TRANSACT_FALSE, "stop transact returned false")
            }
            val status = reply.readInt()
            val acceptedMarker = reply.readInt()
            require(acceptedMarker == 0 || acceptedMarker == 1) {
                "invalid stop accepted marker: $acceptedMarker"
            }
            val accepted = acceptedMarker == 1
            require((status == CollectorHelperProtocol.STATUS_OK) == accepted) {
                "inconsistent stop reply: status=$status accepted=$acceptedMarker"
            }
            val result = DirectHelperStopResult(status, accepted, reply.readString())
            if (result.ok) cached = null
            return result
        } catch (error: DeadObjectException) {
            cached = null
            return stopFailure(STATUS_DEAD_OBJECT, error.diagnosticDetail())
        } catch (error: Exception) {
            return stopFailure(STATUS_CLIENT_ERROR, error.diagnosticDetail())
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun readWorkerSample(reply: Parcel): TelemetryWorkerSample {
        val recordVersion = reply.readInt()
        require(recordVersion in 1..4) { "unsupported worker sample version: $recordVersion" }
        val identity = TelemetryWorkerSampleIdentity(
            requireNotNull(reply.readString()) { "worker sample boot id missing" },
            requireNotNull(reply.readString()) { "worker sample generation missing" },
            reply.readLong()
        )
        val catalogVersion = requireNotNull(reply.readString()) { "worker sample catalog version missing" }
        val capturedWallMs = reply.readLong()
        val capturedElapsedMs = reply.readLong()
        val pollElapsedMs = reply.readLong()
        require(capturedElapsedMs >= 0 && pollElapsedMs >= 0) { "worker sample elapsed time is negative" }
        val batchStatus = reply.readInt()
        val batchMode = reply.readInt()
        val nativeAvailable = reply.readInt()
        require(nativeAvailable == 0 || nativeAvailable == 1) { "invalid native availability marker" }
        val groupFailureCount = reply.readInt()
        require(groupFailureCount >= 0) { "negative group failure count" }
        val error = reply.readString()
        val fieldCount = reply.readInt()
        require(fieldCount in 1..CollectorHelperProtocol.MAX_WORKER_FIELD_COUNT) {
            "invalid worker field count: $fieldCount"
        }
        var previousIndex = -1
        val values = List(fieldCount) { ordinal ->
            val fieldIndex = reply.readInt()
            require(fieldIndex > previousIndex && fieldIndex < CollectorHelperProtocol.MAX_BATCH_SIZE &&
                (recordVersion >= 3 || fieldIndex == ordinal)) {
                "worker field order/index mismatch at ordinal=$ordinal index=$fieldIndex version=$recordVersion"
            }
            previousIndex = fieldIndex
            val tx = reply.readInt()
            require(tx == CollectorHelperProtocol.AUTO_TX_INT || tx == CollectorHelperProtocol.AUTO_TX_FLOAT) {
                "unsupported worker read transaction: $tx"
            }
            val dev = reply.readInt()
            val fid = reply.readInt()
            val status = reply.readInt()
            val hasRaw = reply.readInt()
            require(hasRaw == 0 || hasRaw == 1) { "invalid worker raw marker: $hasRaw" }
            TelemetryWorkerFieldValue(
                fieldIndex = fieldIndex,
                tx = tx,
                dev = dev,
                fid = fid,
                status = status,
                raw = if (hasRaw == 1) reply.readInt() else null,
                error = reply.readString(),
                callbackSource = CallbackValueSource.readNullable(reply, recordVersion >= 4),
                getLineage = if (recordVersion >= 4) HelperGetLineage.readNullable(reply)?.let {
                    DirectGetLineage(
                        it.helperBootId, it.helperGeneration, it.stream, it.sourceEpoch, it.readIdentity,
                        it.recordSequence, it.startedWallMs, it.startedElapsedMs, it.completedWallMs,
                        it.completedElapsedMs, it.callbackWatermarkStart, it.callbackWatermarkEnd,
                        it.supersededByCallback
                    )
                } else null
            )
        }
        return TelemetryWorkerSample(
            identity = identity,
            catalogVersion = catalogVersion,
            capturedWallMs = capturedWallMs,
            capturedElapsedMs = capturedElapsedMs,
            pollElapsedMs = pollElapsedMs,
            batchStatus = batchStatus,
            batchMode = batchMode,
            nativeAvailable = nativeAvailable == 1,
            groupFailureCount = groupFailureCount,
            error = error,
            values = values,
            recordVersion = recordVersion
        )
    }

    private fun transactScalar(code: Int, writeArgs: (Parcel) -> Unit): DirectHelperReadResult? {
        return synchronized(lock) {
            //synchronizes binder parcels because one cached binder is shared by polling and status checks
            val binder = ensureBinder() ?: return@synchronized null
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
                writeArgs(data)
                if (!binder.transact(code, data, reply, 0)) {
                    cached = null
                    return@synchronized DirectHelperReadResult(status = STATUS_TRANSACT_FALSE, raw = null, error = "binder transact returned false")
                }
                val status = if (reply.dataAvail() >= 4) reply.readInt() else STATUS_EMPTY_REPLY
                val raw = if (reply.dataAvail() >= 4) reply.readInt() else null
                DirectHelperReadResult(status = status, raw = raw)
            } catch (error: DeadObjectException) {
                cached = null
                DirectHelperReadResult(status = STATUS_DEAD_OBJECT, raw = null, error = error.message ?: "dead binder")
            } catch (error: Exception) {
                DirectHelperReadResult(status = STATUS_CLIENT_ERROR, raw = null, error = "${error::class.java.simpleName}: ${error.message ?: "no message"}")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }

    private fun transactTelegram(code: Int, operation: String, writeArgs: (Parcel) -> Unit): TelegramHelperOutcome =
        synchronized(lock) {
            val binder = ensureBinder()
                ?: throw IllegalStateException("helper binder unavailable during Telegram $operation")
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
                writeArgs(data)
                if (!binder.transact(code, data, reply, 0)) {
                    cached = null
                    throw IllegalStateException("Telegram $operation transact returned false")
                }
                TelegramHelperProtocol.readReply(reply)
            } catch (error: DeadObjectException) {
                cached = null
                throw error
            } catch (error: RemoteException) {
                cached = null
                throw error
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

    private fun batchFailure(count: Int, status: Int, error: String): DirectHelperBatchResult {
        return DirectHelperBatchResult(
            results = List(count) { DirectHelperReadResult(status, null, error) },
            diagnostics = DirectBatchDiagnostics(
                mode = "client_error",
                nativeAvailable = false,
                nativeGroupCount = 0,
                fallbackGroupCount = 0,
                fallbackReadCount = 0,
                groupFailureCount = 0,
                helperElapsedMs = 0,
                returnedCount = 0,
                error = error,
                status = status
            )
        )
    }

    private fun pendingFailure(status: Int, error: String): PendingTelemetryWorkerSamples =
        PendingTelemetryWorkerSamples(status, emptyList(), error)

    private fun ackFailure(status: Int, error: String): TelemetryWorkerAckResult =
        TelemetryWorkerAckResult(status, updated = false, error)

    private fun stopFailure(status: Int, error: String): DirectHelperStopResult =
        DirectHelperStopResult(status, accepted = false, error)

    private fun kpiSubscriptionFailure(status: Int, error: String): DirectKpiSubscriptionResult =
        DirectKpiSubscriptionResult(status, error = error)

    private fun kpiSnapshotFailure(subscriptionId: Long, status: Int, error: String): DirectKpiMailboxSnapshot =
        DirectKpiMailboxSnapshot(status, subscriptionId, error = error)

    private fun modeName(mode: Int): String = when (mode) {
        CollectorHelperProtocol.MODE_NATIVE -> "native"
        CollectorHelperProtocol.MODE_NATIVE_WITH_FALLBACK -> "native_with_fallback"
        CollectorHelperProtocol.MODE_SCALAR_FALLBACK -> "scalar_fallback"
        CollectorHelperProtocol.MODE_NO_WORK -> "no_work"
        else -> "rejected"
    }

    internal fun apnBinder(): IBinder? = synchronized(lock) {
        val target = ensureBinder(throwOnError = true) ?: return@synchronized null
        target.takeIf { readOwnerMode(it, stopOnly = false, preserveFailure = true) != null }
    }

    private fun ensureBinder(throwOnError: Boolean = false): IBinder? {
        //reuses the service-manager lookup until android tells us the binder died
        cached?.let {
            if (it.isBinderAlive) return it
            reportCallbackSourceLoss(it, "helper_binder_died", "IBinder.isBinderAlive returned false")
        }
        return resolveBinder(throwOnError)?.also { cached = it }
    }

    private fun resolveBinder(throwOnError: Boolean = false): IBinder? {
        return try {
            val serviceManager = Class.forName("android.os.ServiceManager")
            serviceManager.getMethod("getService", String::class.java)
                .invoke(null, CollectorHelperProtocol.SERVICE_NAME) as? IBinder
        } catch (error: Exception) {
            if (throwOnError) throw error
            Log.w(TAG, "getService failed: ${error.message}")
            null
        }
    }

    companion object {
        private class CallbackStatusRequest(val owner: DirectStreamCredentials,
            val task: FutureTask<CallbackSpoolStatus>, val startedNanos: Long) {
            @Volatile var timeout: TimeoutException? = null
        }
        private val callbackStatusRequests = mutableMapOf<Int, CallbackStatusRequest>()
        private val callbackStatusExecutor = Executors.newFixedThreadPool(2) { task ->
            Thread(task, "byd-callback-status").apply { isDaemon = true }
        }
        private const val CALLBACK_STATUS_TIMEOUT_MS = 1_000L
        private const val STATUS_CALLBACK_STATUS_TIMEOUT = -905

        internal fun ownerFromPing(status: Int, protocol: Int, mode: Int, stopOnly: Boolean): DirectHelperOwnerMode? {
            val supported = if (stopOnly) {
                protocol in CollectorHelperProtocol.MIN_STOP_PROTOCOL_VERSION..CollectorHelperProtocol.PROTOCOL_VERSION
            } else protocol == CollectorHelperProtocol.PROTOCOL_VERSION
            return if (status == CollectorHelperProtocol.STATUS_OK && supported) DirectHelperOwnerMode.fromProtocolValue(mode) else null
        }

        private const val TAG = "BYDCollectorHelper"
        private const val STATUS_NO_BINDER = -900
        private const val STATUS_TRANSACT_FALSE = -901
        private const val STATUS_EMPTY_REPLY = -902
        private const val STATUS_DEAD_OBJECT = -903
        private const val STATUS_CLIENT_ERROR = -904
        private const val MAX_KPI_REPLY_BYTES = 256 * 1_024
    }
}

data class DirectCallbackSourceLoss(
    val helperBootId: String,
    val helperGeneration: String,
    val reason: String,
    val diagnostic: String,
    val observedWallMs: Long,
    val observedElapsedMs: Long
)
