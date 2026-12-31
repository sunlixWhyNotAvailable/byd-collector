package com.bydcollector.collector.data.local

import android.app.Application
import android.os.Parcel
import com.bydcollector.collector.direct.HelperTelegramLane
import com.bydcollector.collector.telegram.TelegramDeliveryCredentials
import com.bydcollector.collector.telegram.TelegramDeliveryQueue
import com.bydcollector.collector.telegram.TelegramHelperAttemptKey
import com.bydcollector.collector.telegram.TelegramHelperAmbiguity
import com.bydcollector.collector.telegram.TelegramHelperProtocol
import com.bydcollector.collector.telegram.TelegramHelperRemoteFailure
import com.bydcollector.collector.telegram.TelegramHelperState
import com.bydcollector.collector.telegram.TelegramHttpClient
import com.bydcollector.collector.telegram.TelegramSendFailureKind
import com.bydcollector.collector.telegram.TelegramSendMessage
import com.bydcollector.collector.telegram.TelegramSendResult
import com.bydcollector.collector.telegram.TelegramTcpEvidence
import com.bydcollector.collector.telegram.TelegramTcpSample
import com.bydcollector.collector.telegram.reconciledTelegramResult
import com.bydcollector.collector.telegram.TelegramRetryPolicy
import com.bydcollector.collector.telegram.telegramFailureCode
import com.bydcollector.collector.util.DurableFiles
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.SYNC
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class TelegramLaneStorageTest {
    // Robolectric opens directories as regular files. DurableFilesDeviceCheck covers Android directory fsync.
    @Implements(value = DurableFiles::class, isInAndroidSdk = false)
    object HostFiles {
        @JvmStatic @Implementation fun ensureDirectory(directory: File) {
            Files.createDirectories(directory.toPath())
        }

        @JvmStatic @Implementation fun write(target: File, bytes: ByteArray) {
            val pending = Files.createTempFile(target.toPath().parent, "telegram-", ".pending")
            Files.write(pending, bytes, WRITE, SYNC)
            move(pending.toFile(), target)
        }

        @JvmStatic @Implementation fun move(source: File, target: File) {
            Files.move(source.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        }

        @JvmStatic @Implementation fun openRead(target: File) = FileInputStream(target)
    }

    @Test fun onlyBytesStillUnsentAtFailureQualifyForRetry() {
        // DiLink loopback control and the ordinary/APN3 requests on 30–31 December.
        val held = TelegramTcpSample(6145, 368640, 368640)
        assertEquals(TelegramTcpEvidence.UNSENT, held.evidence(374785))
        val wifi = TelegramTcpSample(518, 1328, 1248)
        val cellular = TelegramTcpSample(598, 1248, 0)
        assertEquals(wifi.end, cellular.end)
        assertEquals(TelegramTcpEvidence.SENT_NO_ACK, cellular.evidence(wifi.end))
        assertEquals(TelegramTcpEvidence.ACKED, TelegramTcpSample(1846, 0, 0).evidence(cellular.end))
        // A later TLS record must not trigger a replay of the earlier POST.
        assertEquals(TelegramTcpEvidence.ACKED, TelegramTcpSample(1846, 24, 24).evidence(wifi.end))
        assertEquals(TelegramTcpEvidence.UNAVAILABLE, TelegramTcpSample(1, 0, 0).evidence(wifi.end))
    }

    @Test fun lostResponseRetiresOnlyTheWrittenReportAndReleasesTheFinalReport() {
        val context = RuntimeEnvironment.getApplication()
        val name = "tg_drop_" + System.nanoTime() + ".db"
        val at = 1_000L
        val parked = TelegramOutboxMessage("trip:summary", "trip_summary", "parked")
        val final = TelegramOutboxMessage("trip:final_summary", "trip_summary", "final", parked.dedupeKey)
        fun openStore() = TelegramStore(context, TelegramDatabaseHelper(context, name), { at })
        val events = mutableListOf<String>()
        fun queue(store: TelegramStore) = TelegramDeliveryQueue(store,
            credentials = { TelegramDeliveryCredentials(true, "123:offline", "test-chat") },
            commitDelivery = { _, _, _, _ -> error("No confirmed delivery") },
            record = { kind, _, _ -> events.add(kind) }, nowMs = { at })
        try {
            openStore().use { it.commitTelegramEvents(listOf(parked, final), null, at) }
            // Reopen a v12 queue with both messages still pending.
            TelegramDatabaseHelper(context, name).use {
                it.writableDatabase.execSQL("DROP TABLE telegram_unconfirmed_delivery")
                it.writableDatabase.version = 12
            }
            val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val endpoint = URL("http://127.0.0.1:${server.localPort}/sendMessage")
            val client = TelegramHttpClient { endpoint.openConnection(Proxy.NO_PROXY) as HttpURLConnection }
            server.use {
                val received = CompletableFuture.supplyAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val size = generateSequence { input.readLine() }.takeWhile { it.isNotEmpty() }
                            .toList().single { it.startsWith("Content-Length:", true) }.substringAfter(':').trim().toInt()
                        CharArray(size) { input.read().toChar() }.concatToString()
                    } // Drop the connection after the entire POST, before the first response byte.
                }
                openStore().use { store ->
                    val queue = queue(store)
                    assertNull(queue.beginAttempt("off", final.dedupeKey))
                    val attempt = assertNotNull(queue.beginAttempt("parking"))
                    val result = client.sendMessage(attempt.request)
                    assertEquals("chat_id=test-chat&text=parked", received.get(6, TimeUnit.SECONDS))
                    queue.completeAttempt(attempt, result)
                    queue.acknowledgePersistedAttempt(attempt)
                    assertTrue("unconfirmed" in events)
                }
            }
            openStore().use { store ->
                store.unblockTelegramMessages(at)
                store.commitTelegramEvents(listOf(parked), null, at)
                assertNull(store.telegramMessageByDedupeKey(parked.dedupeKey))
                assertNull(store.telegramDeliveryReceipt(parked.dedupeKey))
                val diagnostic = store.recoveryDiagnosticLines().single { it.startsWith("telegram_delivery_unconfirmed=") }
                assertTrue("invalid_response" in diagnostic)
                assertTrue("tcp=unavailable" in diagnostic)
                assertFalse(listOf("test-chat", "123:offline", parked.payload, parked.dedupeKey).any { it in diagnostic })
                val queue = queue(store)
                val attempt = assertNotNull(queue.beginAttempt("off"))
                assertEquals(final.dedupeKey, attempt.dedupeKey)
                // The server is now closed. A connection failure must still schedule a retry.
                queue.completeAttempt(attempt, client.sendMessage(attempt.request))
                queue.acknowledgePersistedAttempt(attempt)
                assertTrue(assertNotNull(store.nextTelegramAttemptAtMs()) > at)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Config(shadows = [HostFiles::class])
    @Test fun interruptedHelperRequiresWriteEvidenceToRetireAReport() {
        val directory = Files.createTempDirectory(RuntimeEnvironment.getApplication().cacheDir.toPath(), "tg_write").toFile()
        val key = TelegramHelperAttemptKey(UUID.randomUUID(), UUID.randomUUID(), 1L, sha("body"), sha("chat"), sha("event"))
        val lane = HelperTelegramLane(directory)
        try {
            val file = File(directory, "${key.ownerId}.json")
            val latest = JSONObject().put("state", "STARTED").put("key", TelegramHelperProtocol.keyToJson(key))
            val ledger = JSONObject().put("version", 1).put("owner_id", key.ownerId.toString())
                .put("acknowledged_sequence", 0).put("latest", latest)
            file.writeText(ledger.toString())
            assertEquals(TelegramHelperAmbiguity.INTERRUPTED_ATTEMPT, lane.telegramQuery(key).ambiguity)
            latest.put("written_at_ms", 1_000L)
            file.writeText(ledger.toString())
            val outcome = lane.telegramQuery(key)
            assertEquals(TelegramHelperState.RESULT, outcome.state)
            val failure = assertIs<TelegramSendResult.Failure>(outcome.result)
            assertEquals(TelegramSendFailureKind.INVALID_RESPONSE, failure.kind)
            assertFalse(failure.kind.retryable)
            assertEquals(TelegramHelperState.ACKED, lane.telegramAck(key).state)
        } finally {
            lane.closeAfterDrain()
            directory.deleteRecursively()
        }
    }

    @Config(shadows = [HostFiles::class])
    @Test fun sameSequenceConflictReconcilesPersistedAttemptAcrossReopenWithoutSending() {
        val context = RuntimeEnvironment.getApplication()
        val name = "tg_conflict_" + System.nanoTime() + ".db"
        val directory = File(context.cacheDir, name + ".ledger")
        val message = TelegramOutboxMessage("old-summary", "trip_summary", "kept payload")
        val next = TelegramOutboxMessage("new-summary", "trip_summary", "next payload")
        val at = 1_000L
        fun openStore() = TelegramStore(context, TelegramDatabaseHelper(context, name), { at })
        fun TelegramStore.prepare(message: TelegramOutboxMessage) = prepareTelegramDeliveryAttempt(
            assertNotNull(telegramMessageByDedupeKey(message.dedupeKey)),
            sha("request:" + message.payload), sha("destination"), sha(message.dedupeKey), sha("bot"), at
        )
        fun key(a: TelegramPersistedDeliveryAttempt) = TelegramHelperAttemptKey(UUID.fromString(a.ownerId),
            UUID.fromString(a.attemptId), a.sequence, a.requestDigest, a.destinationDigest, a.dedupeRef)
        val lane = HelperTelegramLane(directory)
        try {
            val attempt = openStore().use { store ->
                store.commitTelegramEvents(listOf(message, next), null, at)
                store.prepare(message)
            }
            val persistedKey = key(attempt).copy(attemptId = UUID.randomUUID())
            assertEquals(1L, persistedKey.sequence)
            assertEquals(TelegramHelperAmbiguity.LEDGER_RECOVERED, lane.telegramRecover(persistedKey).ambiguity)
            val original = assertFailsWith<IllegalArgumentException> { lane.telegramQuery(key(attempt)) }
            val parcel = Parcel.obtain()
            val conflict = try {
                TelegramHelperProtocol.writeFailureReply(parcel, "telegram_query", original, null)
                parcel.setDataPosition(0)
                assertFailsWith<TelegramHelperRemoteFailure> { TelegramHelperProtocol.readReply(parcel) }
            } finally { parcel.recycle() }
            assertTrue(conflict.isPersistedQueryKeyConflict())
            assertFalse(TelegramHelperRemoteFailure("telegram_submit", conflict.exceptionType, conflict.diagnostic)
                .isPersistedQueryKeyConflict())
            val retired = lane.telegramReconcile(key(attempt))
            assertTrue(retired.ownerRetired)
            assertEquals(persistedKey, retired.actualKey)
            openStore().use { store ->
                assertFailsWith<IllegalStateException> {
                    store.reconcileTelegramDeliveryAttempt(attempt.copy(outboxId = -1), retired, conflict.diagnostic)
                }
                assertEquals(attempt, store.activeTelegramDeliveryAttempt())
                store.reconcileTelegramDeliveryAttempt(attempt, retired, conflict.diagnostic)
            }
            openStore().use { store ->
                assertEquals(attempt.copy(reconciledOutcome = retired), store.activeTelegramDeliveryAttempt())
                assertFalse(assertNotNull(store.telegramMessageByDedupeKey(message.dedupeKey)).blocked)
                assertNull(store.telegramDeliveryReceipt(message.dedupeKey))
                assertFalse(store.commitTelegramEvents(listOf(message), null, at).single().inserted)
                assertNotNull(store.telegramMessageByDedupeKey(next.dedupeKey))
                val restored = assertNotNull(store.restoreConflictingTelegramAttempt())
                assertEquals(attempt.copy(reconciledOutcome = retired), restored)
                val outcome = lane.telegramReconcile(key(restored))
                assertTrue(outcome.ownerRetired)
                assertEquals(persistedKey, outcome.actualKey)
                val wire = Parcel.obtain()
                try {
                    TelegramHelperProtocol.writeSuccessReply(wire, outcome)
                    wire.setDataPosition(0)
                    assertEquals(outcome, TelegramHelperProtocol.readReply(wire))
                } finally { wire.recycle() }
                store.reconcileTelegramDeliveryAttempt(restored, outcome, conflict.diagnostic)
            }
            openStore().use { store ->
                val restored = assertNotNull(store.activeTelegramDeliveryAttempt())
                val result = assertIs<TelegramSendResult.Failure>(reconciledTelegramResult(key(restored),
                    assertNotNull(restored.reconciledOutcome), at).first)
                val retryAt = at + TelegramRetryPolicy().delayForFailure(1)
                store.settleTelegramDeliveryFailure(restored.attemptId, telegramFailureCode(result), at, retryAt)
                store.acknowledgeTelegramDeliveryAttempt(restored.attemptId)
                val recovered = assertNotNull(store.telegramMessageByDedupeKey(message.dedupeKey))
                assertFalse(recovered.blocked)
                assertEquals(retryAt, recovered.nextAttemptAtMs)
                val following = store.prepare(next)
                assertTrue(following.ownerId != attempt.ownerId)
                assertEquals(1L, following.sequence)
                assertEquals(TelegramHelperState.ABSENT, lane.telegramQuery(key(following)).state)
                assertEquals(TelegramHelperAmbiguity.LEDGER_RECOVERED, lane.telegramQuery(persistedKey).ambiguity)
                val diagnostic = store.recoveryDiagnosticLines().joinToString("\n")
                assertTrue(diagnostic.contains("\"resolution\":\"settled\""))
                assertTrue(diagnostic.contains("\"actual_sequence\":1"))
                assertTrue(diagnostic.contains("IllegalArgumentException"))
                assertFalse(diagnostic.contains(message.payload))
                assertFalse(diagnostic.contains(attempt.ownerId))
                assertFalse(diagnostic.contains(attempt.attemptId))
            }
            context.openOrCreateDatabase(name, 0, null).use { db ->
                db.rawQuery("SELECT payload, diagnostic FROM telegram_conflicting_delivery", null).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(message.payload, it.getString(0))
                    assertEquals(conflict.diagnostic, it.getString(1))
                }
            }
        } finally {
            lane.closeAfterDrain()
            directory.deleteRecursively()
            context.deleteDatabase(name)
        }
    }

    @Config(shadows = [HostFiles::class])
    @Test fun damagedTimingRetainsIndependentStateOutboxAndOriginalEvidenceAcrossReopen() {
        val context = RuntimeEnvironment.getApplication()
        val name = "tg_state_recovery_${System.nanoTime()}.db"
        fun openStore() = TelegramStore(context, TelegramDatabaseHelper(context, name))
        val raw = """{"initialized":true,"tripId":"trip-kept","chargeGunConnected":true,
            "fullSent":true,"detectorTiming":{"version":999,"reported_power":"power-kept"}}"""
        try {
            openStore().use { store ->
                store.commitTelegramEvents(listOf(TelegramOutboxMessage("kept", "test", "payload")), raw)
                var failure: Exception? = null
                var evidenceName: String? = null
                val recovered = store.loadTelegramRuntimeState { error, evidence ->
                    failure = error
                    evidenceName = evidence
                }
                assertIs<IllegalArgumentException>(failure)
                assertEquals("trip-kept", recovered.tripId)
                assertEquals(true, recovered.chargeGunConnected)
                assertTrue(recovered.fullSent)
                assertEquals("power-kept", recovered.detectorTiming.reportedPowerSessionId)
                val evidence = File(File(store.databaseFile().parentFile, "telegram-state-recovery"), assertNotNull(evidenceName))
                assertEquals(raw, org.json.JSONObject(evidence.readText()).getString("state"))
            }
            openStore().use { store ->
                assertEquals("trip-kept", store.loadTelegramRuntimeState { _, _ -> error("Already recovered") }.tripId)
                assertEquals(1L, store.diagnosticSnapshot().outboxTotal)
            }
        } finally { context.deleteDatabase(name) }
    }

    @Config(shadows = [HostFiles::class])
    @Test fun missingAndCorruptLedgerRecoverWithoutSendingAndAllowTheNextAttempt() {
        val directory = File(RuntimeEnvironment.getApplication().cacheDir, "tg_recovery_${System.nanoTime()}")
        val request = TelegramSendMessage("invalid!token", "chat", "body")
        var key = TelegramHelperAttemptKey(UUID.randomUUID(), UUID.randomUUID(), 2L,
            TelegramHelperProtocol.requestDigest(request), TelegramHelperProtocol.destinationDigest(request), sha("event"))
        var lane = HelperTelegramLane(directory)
        try {
            assertEquals(TelegramHelperAmbiguity.LEDGER_MISSING, lane.telegramQuery(key).ambiguity)
            assertEquals(TelegramHelperAmbiguity.LEDGER_RECOVERED, lane.telegramRecover(key).ambiguity)
            assertTrue(lane.closeAfterDrain())
            lane = HelperTelegramLane(directory)
            assertEquals(TelegramHelperAmbiguity.LEDGER_RECOVERED, lane.telegramQuery(key).ambiguity)
            assertNull(lane.telegramQuery(key).result)
            assertEquals(TelegramHelperState.ACKED, lane.telegramAck(key).state)

            key = key.copy(attemptId = UUID.randomUUID(), sequence = 3L)
            lane.telegramSubmit(key, request)
            assertTrue(lane.awaitHttpIdle(5_000L))
            assertEquals(TelegramSendFailureKind.CONFIGURATION,
                assertIs<TelegramSendResult.Failure>(lane.telegramQuery(key).result).kind)
            // Real corrupt bytes on disk, not an injected Binder/HTTP outcome.
            File(directory, "${key.ownerId}.json").writeText("{broken-ledger")
            assertEquals(TelegramHelperAmbiguity.LEDGER_CORRUPT, lane.telegramQuery(key).ambiguity)
            val recovered = lane.telegramRecover(key)
            assertEquals(TelegramHelperAmbiguity.LEDGER_RECOVERED, recovered.ambiguity)
            assertTrue(assertNotNull(recovered.diagnostic).contains("JSONException"))
            assertTrue(File(directory, "recovery-${key.attemptId}").listFiles()!!.any { it.readText() == "{broken-ledger" })
            assertEquals(TelegramHelperState.ACKED, lane.telegramAck(key).state)
            assertTrue(lane.closeAfterDrain())
            lane = HelperTelegramLane(directory)
            key = key.copy(attemptId = UUID.randomUUID(), sequence = 4L)
            lane.telegramSubmit(key, request)
            assertTrue(lane.awaitHttpIdle(5_000L))
            assertEquals(TelegramSendFailureKind.CONFIGURATION,
                assertIs<TelegramSendResult.Failure>(lane.telegramQuery(key).result).kind)
        } finally {
            lane.awaitHttpIdle(5_000L)
            lane.closeAfterDrain()
            directory.deleteRecursively()
        }
    }

    @Test fun overflowEvictsWholeDependencyGroupAndRepairsOldOrphans() {
        val context = RuntimeEnvironment.getApplication()
        val name = "tg_groups_${System.nanoTime()}.db"
        val helper = TelegramDatabaseHelper(context, name)
        val store = TelegramStore(context, helper)
        try {
            store.commitTelegramEvents(listOf(
                TelegramOutboxMessage("leg:summary", "trip_summary", "summary"),
                TelegramOutboxMessage("leg:location", "trip_summary", "location", "leg:summary")), null, 1000L)
            val result = store.commitTelegramEvents((1..999).map {
                TelegramOutboxMessage("extra:$it", "trip_summary", "message $it")
            }, null, 2000L)
            assertEquals(2, result.sumOf { it.overflowCount })
            assertNull(store.telegramMessageByDedupeKey("leg:summary"))
            assertNull(store.telegramMessageByDedupeKey("leg:location"))
            // A database created by the previous eviction algorithm may contain this orphan.
            helper.writableDatabase.execSQL("INSERT INTO telegram_outbox " +
                "(dedupe_key,event_type,payload,created_at_ms,next_attempt_at_ms,waits_for_summary_key) " +
                "VALUES ('old:location','trip_summary','location',0,0,'old:summary')")
            assertEquals(0 to 1, store.repairTelegramDependencies())
            assertNull(store.telegramMessageByDedupeKey("old:location"))
            val protected = assertNotNull(store.telegramMessageByDedupeKey("extra:1"))
            store.commitTelegramEvents(listOf(
                TelegramOutboxMessage("extra:1:location", "trip_summary", "location", "extra:1"),
                TelegramOutboxMessage("tail", "trip_summary", "tail")), null, 3000L,
                protectedTelegramIds = setOf(protected.id))
            assertNotNull(store.telegramMessageByDedupeKey("extra:1"))
            assertNotNull(store.telegramMessageByDedupeKey("extra:1:location"))
            assertNull(store.telegramMessageByDedupeKey("extra:2"))
        } finally {
            store.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun apiRejectionKeepsItsDescriptionAndRedactsSecretsAcrossIpc() {
        val request = TelegramSendMessage("123:private_token", "private-chat", "private payload")
        val parsed = com.bydcollector.collector.telegram.TelegramHttpClient().classify(400,
            org.json.JSONObject().put("ok", false).put("error_code", 400)
                .put("description", "Bad Request: chat not found ${request.chatId} ${request.botToken} ${request.text}").toString(), request)
        val failure = assertIs<TelegramSendResult.Failure>(parsed)
        assertEquals(400, failure.telegramErrorCode)
        val diagnostic = assertNotNull(failure.diagnostic)
        assertTrue(diagnostic.contains("Bad Request: chat not found"))
        listOf(request.botToken, request.chatId, request.text).forEach { assertFalse(diagnostic.contains(it)) }
        val parcel = Parcel.obtain()
        try {
            TelegramHelperProtocol.writeSuccessReply(parcel, com.bydcollector.collector.telegram.TelegramHelperOutcome(
                TelegramHelperState.RESULT, failure, 123L))
            parcel.setDataPosition(0)
            assertEquals(failure, TelegramHelperProtocol.readReply(parcel).result)
        } finally { parcel.recycle() }
    }

    @Config(shadows = [HostFiles::class])
    @Test
    fun reopen() {
        val context = RuntimeEnvironment.getApplication()
        val name = "tg_${System.nanoTime()}.db"
        val directory = File(context.cacheDir, "tg_${System.nanoTime()}")
        fun openStore() = TelegramStore(context, TelegramDatabaseHelper(context, name))
        var store = openStore()
        var lane = HelperTelegramLane(ledgerDirectory = directory)
        try {
            // The real client rejects this token before opening a connection. No fabricated HTTP result.
            val request = TelegramSendMessage("invalid!token-storage-check", "private-chat-check", "private-text-check")
            val message = TelegramOutboxMessage("trip:location", "trip_location", request.text)
            store.commitTelegramEvents(listOf(message), null, nowMs = 1_000L)
            val entry = assertNotNull(store.oldestDueTelegramMessage(1_000L))
            fun prepare() = store.prepareTelegramDeliveryAttempt(
                assertNotNull(store.telegramMessageByDedupeKey(message.dedupeKey)),
                TelegramHelperProtocol.requestDigest(request),
                TelegramHelperProtocol.destinationDigest(request),
                sha(message.dedupeKey), sha(request.botToken), 1_001L
            )
            val attempt = prepare()
            val key = TelegramHelperAttemptKey(
                UUID.fromString(attempt.ownerId), UUID.fromString(attempt.attemptId), attempt.sequence,
                attempt.requestDigest, attempt.destinationDigest, attempt.dedupeRef
            )
            assertEquals(attempt, prepare())
            store.close()
            store = openStore()
            assertEquals(attempt, store.activeTelegramDeliveryAttempt())
            assertEquals(setOf(entry.id), store.protectedTelegramOutboxIds())

            // Retention must protect a durable attempt without an APP-local inFlight flag.
            store.commitTelegramEvents((1..TelegramDatabaseHelper.MAX_PENDING.toInt()).map {
                TelegramOutboxMessage("extra:$it", "trip_location", "extra message $it")
            }, null, nowMs = 2_000L)
            assertNotNull(store.telegramMessageByDedupeKey(message.dedupeKey))

            assertEquals(TelegramHelperState.RUNNING, lane.telegramSubmit(key, request).state)
            assertTrue(lane.awaitHttpIdle(5_000L))
            val outcome = lane.telegramQuery(key)
            val failure = assertIs<TelegramSendResult.Failure>(outcome.result)
            assertEquals(TelegramSendFailureKind.CONFIGURATION, failure.kind)
            val parcel = Parcel.obtain()
            try {
                TelegramHelperProtocol.writeSuccessReply(parcel, outcome)
                parcel.setDataPosition(0)
                assertEquals(outcome, TelegramHelperProtocol.readReply(parcel))
            } finally { parcel.recycle() }
            assertTrue(lane.closeAfterDrain())
            lane = HelperTelegramLane(ledgerDirectory = directory)
            assertEquals(outcome, lane.telegramQuery(key))
            assertEquals(outcome, lane.telegramSubmit(key, request))
            val ledger = directory.listFiles()!!.single { it.extension == "json" }.readText()
            listOf(request.botToken, request.chatId, request.text).forEach { assertFalse(ledger.contains(it)) }

            store.settleTelegramDeliveryFailure(attempt.attemptId, failure.kind.name,
                assertNotNull(outcome.confirmedAtMs), nextAttemptAtMs = null)
            store.close()
            store = openStore()
            assertTrue(assertNotNull(store.activeTelegramDeliveryAttempt()).localSettled)
            val blocked = assertNotNull(store.telegramMessageByDedupeKey(message.dedupeKey))
            assertTrue(blocked.blocked)
            assertEquals(1, blocked.attemptCount)
            assertEquals(1, blocked.failureCount)
            assertEquals(TelegramHelperState.ACKED, lane.telegramAck(key).state)
            assertTrue(lane.closeAfterDrain())
            lane = HelperTelegramLane(ledgerDirectory = directory)
            assertEquals(TelegramHelperState.ACKED, lane.telegramQuery(key).state)
            assertEquals(TelegramHelperState.ACKED, lane.telegramSubmit(key, request).state)
            store.acknowledgeTelegramDeliveryAttempt(attempt.attemptId)
            assertNull(store.activeTelegramDeliveryAttempt())

            store.unblockTelegramMessages(3_000L)
            val next = prepare()
            assertEquals(attempt.ownerId, next.ownerId)
            assertEquals(attempt.sequence + 1, next.sequence)
            assertTrue(store.discardPreparedTelegramDeliveryAttempt(next.attemptId))
            val nextPrepared = prepare()
            assertEquals(next.sequence, nextPrepared.sequence)
            val nextKey = TelegramHelperAttemptKey(
                UUID.fromString(nextPrepared.ownerId), UUID.fromString(nextPrepared.attemptId), nextPrepared.sequence,
                nextPrepared.requestDigest, nextPrepared.destinationDigest, nextPrepared.dedupeRef
            )
            assertEquals(TelegramHelperState.ABSENT, lane.telegramQuery(nextKey).state)
            assertEquals(TelegramHelperState.RUNNING, lane.telegramSubmit(nextKey, request).state)
            assertTrue(lane.awaitHttpIdle(5_000L))
            assertEquals(TelegramSendFailureKind.CONFIGURATION,
                assertIs<TelegramSendResult.Failure>(lane.telegramQuery(nextKey).result).kind)
            assertEquals(TelegramHelperState.ACKED, lane.telegramAck(nextKey).state)
            assertEquals(TelegramHelperState.ACKED, lane.telegramSubmit(key, request).state)

            val blockedDirectory = File(directory, "not-a-directory").apply { writeText("file") }
            val brokenLane = HelperTelegramLane(ledgerDirectory = blockedDirectory)
            try {
                val original = assertFails { brokenLane.telegramQuery(key) }
                val reply = Parcel.obtain()
                try {
                    TelegramHelperProtocol.writeFailureReply(reply, "query", original)
                    reply.setDataPosition(0)
                    val remote = assertFailsWith<TelegramHelperRemoteFailure> {
                        TelegramHelperProtocol.readReply(reply)
                    }
                    assertEquals(original.javaClass.name, remote.exceptionType)
                    assertTrue(remote.diagnostic.contains("not-a-directory"))
                    assertTrue(remote.diagnostic.contains(original.javaClass.name))
                } finally { reply.recycle() }
            } finally { brokenLane.closeAfterDrain() }
        } finally {
            lane.awaitHttpIdle(5_000L)
            lane.closeAfterDrain()
            store.close()
            context.deleteDatabase(name)
            directory.deleteRecursively()
        }
    }

    private fun sha(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
