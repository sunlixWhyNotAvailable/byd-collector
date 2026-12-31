package com.bydcollector.collector.adb

import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Real coordinator and ADB client against a controlled loopback adbd. */
class AdbRsaAdmissionTest {
    @Test
    fun automaticPromptIsSpentOnlyAfterPublicKeySendStarts() = withDaemon { adbd, keyDir ->
        val coordinator = AdbPipelineCoordinator()
        val once = AutomaticRsaPromptOnce()
        fun startup(manual: Boolean) = StartupRun(coordinator, adbd, keyDir, once, manual).awaitResult()

        // Read-only check sees an unknown key, then the automatic attempt dies before any key byte is written.
        adbd.plan(Auth.PROMPT_ACCEPT, Auth.CLOSE_AT_SIGNATURE)
        assertEquals("adb_authorization_error", startup(manual = false).category)
        assertEquals(0, adbd.keys.get())

        // AUTO_ONCE is still available: the next automatic attempt writes the key, then the transport fails.
        adbd.plan(Auth.PROMPT_ACCEPT, Auth.KEY_THEN_CLOSE)
        assertNotEquals("adb_authorization_connected", startup(manual = false).category)
        assertEquals(1, adbd.keys.get())

        // A failure after the key write started does not earn another automatic prompt.
        val ready = AdbLocalClient.nextAuthorizationForUi()
        adbd.plan(Auth.PROMPT_ACCEPT)
        assertEquals("adb_authorization_required", startup(manual = false).category)
        assertFalse(ready.isDone)
        assertEquals(1, adbd.keys.get())
        assertEquals(5, adbd.connections.get())

        // Manual retry stays available.
        adbd.plan(Auth.PROMPT_ACCEPT, Auth.PROMPT_ACCEPT)
        assertEquals("adb_authorization_connected", startup(manual = true).category)
        assertTrue(ready.isDone)
        assertEquals(2, adbd.keys.get())
    }

    @Test
    fun duplicateRequestsNeverRunOrPromptInParallel() = withDaemon { adbd, keyDir ->
        val coordinator = AdbPipelineCoordinator()
        val once = AutomaticRsaPromptOnce()
        adbd.plan(Auth.PROMPT_ACCEPT, Auth.KEY_THEN_HOLD, Auth.PROMPT_ACCEPT)
        val first = StartupRun(coordinator, adbd, keyDir, once, manual = false)
        assertTrue(adbd.awaitKeys(1))
        // A duplicate startup request replaces the first one; it must not run beside it or prompt again.
        val second = StartupRun(coordinator, adbd, keyDir, once, manual = false)
        assertTrue(first.done.await(10, TimeUnit.SECONDS))
        assertEquals("adb_authorization_required", second.awaitResult().category)
        assertTrue(first.failure is AdbOperationCancelledException, "first=${first.failure}")
        assertEquals(1, adbd.keys.get())
        assertEquals(1, adbd.maxPendingPrompts.get())
        assertEquals(1, StartupRun.maxRunning.get())

        // Background duplicates are rejected while one is admitted.
        val hold = CountDownLatch(1)
        assertTrue(coordinator.submit(AccessCheckMode.NORMAL) { hold.await(5, TimeUnit.SECONDS) })
        assertFalse(coordinator.submit(AccessCheckMode.NORMAL) { error("duplicate background check ran") })
        hold.countDown()
    }

    @Test
    fun manualGrantIsAdmittedBeforeWaitingBackgroundWorkWithoutAbortingRunningShell() = withDaemon { adbd, keyDir ->
        val running = CountDownLatch(1).also { adbd.held["running"] = it }
        fun background(command: String) = Shell(AdbLocalClient(keyDir, endpoints = listOf(adbd.endpoint)), command)
        val first = background("running")
        assertTrue(poll { "shell:running" in adbd.events })
        val queued = background("queued")
        assertTrue(poll { queued.thread.state == Thread.State.TIMED_WAITING })

        // Same wiring as a manual Grant: FORCE lease, manual client priority, read-only check, then grants.
        val manualThread = AtomicReference<Thread>()
        val manualDone = CountDownLatch(1)
        val manualResult = AtomicReference<Any>()
        assertTrue(AdbPipelineCoordinator().submit(AccessCheckMode.FORCE) { lease ->
            manualThread.set(Thread.currentThread())
            try {
                val client = AdbLocalClient(keyDir, endpoints = listOf(adbd.endpoint),
                    cancellation = lease.cancellation, manualPriority = true)
                val authorization = AutomaticRsaPromptOnce().startup(client, manual = true)
                manualResult.set(authorization to client.execShell("grant"))
            } catch (error: Throwable) {
                manualResult.set(error)
            } finally {
                manualDone.countDown()
            }
        })
        assertTrue(poll { manualThread.get()?.state == Thread.State.TIMED_WAITING })
        val later = background("later")
        assertTrue(poll { later.thread.state == Thread.State.TIMED_WAITING })

        running.countDown()
        listOf(first, queued, later).forEach { it.thread.join(20_000) }
        assertTrue(manualDone.await(20, TimeUnit.SECONDS))

        val events = adbd.events.toList()
        val manualConnect = events.indexOf("connect#2")
        assertTrue(events.indexOf("shell:running") in 0 until manualConnect, "$events")
        assertTrue(manualConnect < events.indexOf("shell:queued"), "$events")
        assertTrue(manualConnect < events.indexOf("shell:later"), "$events")
        listOf("running", "queued", "later", "grant").forEach { command ->
            assertEquals(1, events.count { it == "shell:$command" }, "$events")
        }
        assertEquals("out:running", first.result?.output) // the running shell was not aborted
        assertEquals(true, queued.result?.ok)
        assertEquals(true, later.result?.ok)
        val (authorization, grant) = manualResult.get() as Pair<*, *>
        assertEquals("adb_authorization_connected", (authorization as AdbAuthorizationResult).category)
        assertEquals("out:grant", (grant as AdbShellResult).output)
        assertEquals(2, adbd.connections.get()) // later work reused the authorized socket
        assertEquals(0, adbd.keys.get())
    }

    private class Shell(client: AdbLocalClient, command: String) {
        @Volatile var result: AdbShellResult? = null
        val thread = thread(name = "background-$command") { result = client.execShell(command) }
    }

    private class StartupRun(
        coordinator: AdbPipelineCoordinator,
        adbd: FakeAdbd,
        keyDir: File,
        once: AutomaticRsaPromptOnce,
        manual: Boolean
    ) {
        val done = CountDownLatch(1)
        @Volatile var result: AdbAuthorizationResult? = null
        @Volatile var failure: Throwable? = null

        init {
            assertTrue(coordinator.submit(AccessCheckMode.FORCE) { lease ->
                val running = active.incrementAndGet()
                maxRunning.accumulateAndGet(running, ::maxOf)
                try {
                    val client = AdbLocalClient(keyDir, endpoints = listOf(adbd.endpoint),
                        cancellation = lease.cancellation, manualPriority = manual)
                    result = once.startup(client, manual)
                } catch (error: Throwable) {
                    failure = error
                } finally {
                    active.decrementAndGet()
                    done.countDown()
                }
            })
        }

        fun awaitResult(): AdbAuthorizationResult {
            assertTrue(done.await(20, TimeUnit.SECONDS))
            assertNull(failure)
            return checkNotNull(result)
        }

        companion object {
            private val active = AtomicInteger()
            val maxRunning = AtomicInteger()
        }
    }

    private fun withDaemon(block: (FakeAdbd, File) -> Unit) {
        val keyDir = createTempDirectory("adb-rsa").toFile()
        try {
            FakeAdbd().use { adbd ->
                // An existing key, as after the first Grant: read-only checks never create one.
                AdbLocalClient(keyDir, endpoints = listOf(adbd.endpoint)).keyFingerprint()
                block(adbd, keyDir)
            }
        } finally {
            keyDir.deleteRecursively()
        }
    }

    enum class Auth { TRUSTED, PROMPT_ACCEPT, CLOSE_AT_SIGNATURE, KEY_THEN_CLOSE, KEY_THEN_HOLD }

    /** Minimal adbd: AUTH token/signature/public key, then shell OPEN/WRTE/CLSE with an exit marker. */
    class FakeAdbd : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val plans = ConcurrentLinkedQueue<Auth>()
        private val sockets = CopyOnWriteArrayList<Socket>()
        val endpoint = AdbEndpoint("127.0.0.1", server.localPort)
        val events = CopyOnWriteArrayList<String>()
        val held = ConcurrentHashMap<String, CountDownLatch>()
        val connections = AtomicInteger()
        val keys = AtomicInteger()
        private val pendingPrompts = AtomicInteger()
        val maxPendingPrompts = AtomicInteger()
        @Volatile var fallback = Auth.TRUSTED

        init {
            thread(isDaemon = true, name = "fake-adbd") {
                while (!server.isClosed) {
                    val socket = try { server.accept() } catch (_: IOException) { break }
                    sockets += socket
                    val id = connections.incrementAndGet()
                    val auth = plans.poll() ?: fallback
                    thread(isDaemon = true, name = "fake-adbd-$id") { serve(socket, id, auth) }
                }
            }
        }

        fun plan(vararg auth: Auth) { plans.addAll(auth) }

        fun awaitKeys(count: Int): Boolean = poll { keys.get() >= count }

        private fun serve(socket: Socket, id: Int, auth: Auth) = try {
            socket.use {
                val input = it.getInputStream()
                val output = it.getOutputStream()
                while (true) {
                    val packet = read(input) ?: break
                    when (packet.command) {
                        AdbLocalClient.COMMAND_CNXN -> write(output, AdbLocalClient.COMMAND_AUTH, AdbLocalClient.AUTH_TOKEN, 0, ByteArray(20))
                        AdbLocalClient.COMMAND_AUTH -> if (packet.arg0 == AdbLocalClient.AUTH_SIGNATURE) {
                            when (auth) {
                                Auth.TRUSTED -> connected(output, id)
                                Auth.CLOSE_AT_SIGNATURE -> return@use
                                else -> write(output, AdbLocalClient.COMMAND_AUTH, AdbLocalClient.AUTH_TOKEN, 0, ByteArray(20))
                            }
                        } else if (packet.arg0 == AdbLocalClient.AUTH_RSAPUBLICKEY) {
                            events += "key#$id"
                            keys.incrementAndGet()
                            when (auth) {
                                Auth.KEY_THEN_CLOSE -> return@use
                                Auth.KEY_THEN_HOLD -> {
                                    maxPendingPrompts.accumulateAndGet(pendingPrompts.incrementAndGet(), ::maxOf)
                                    try { while (input.read() >= 0) Unit } finally { pendingPrompts.decrementAndGet() }
                                    return@use
                                }
                                else -> connected(output, id)
                            }
                        }
                        AdbLocalClient.COMMAND_OPEN -> shell(output, packet)
                    }
                }
            }
        } catch (_: IOException) {
            // The client closed or cancelled this transport.
        }

        private fun connected(output: OutputStream, id: Int) {
            events += "connect#$id"
            write(output, AdbLocalClient.COMMAND_CNXN, 0x01000001, 262_144, "device::\u0000".toByteArray())
        }

        private fun shell(output: OutputStream, packet: Packet) {
            val command = String(packet.payload).removePrefix("shell:(").substringBefore("); echo __BYDCOLLECTOR_EXIT_")
            events += "shell:$command"
            held[command]?.await(15, TimeUnit.SECONDS)
            val remote = 1000 + packet.arg0
            write(output, AdbLocalClient.COMMAND_OKAY, remote, packet.arg0, ByteArray(0))
            write(output, AdbLocalClient.COMMAND_WRTE, remote, packet.arg0, "out:$command\n__BYDCOLLECTOR_EXIT_0__".toByteArray())
            write(output, AdbLocalClient.COMMAND_CLSE, remote, packet.arg0, ByteArray(0))
        }

        override fun close() {
            server.close()
            sockets.forEach { runCatching { it.close() } }
        }

        class Packet(val command: Int, val arg0: Int, val payload: ByteArray)

        private fun read(input: InputStream): Packet? {
            val header = try { readFully(input, 24) } catch (_: EOFException) { return null }
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = buffer.int
            val arg0 = buffer.int
            buffer.int
            val length = buffer.int
            return Packet(command, arg0, if (length > 0) readFully(input, length) else ByteArray(0))
        }

        private fun readFully(input: InputStream, length: Int): ByteArray {
            val bytes = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val count = input.read(bytes, offset, length - offset)
                if (count < 0) throw EOFException()
                offset += count
            }
            return bytes
        }

        @Synchronized
        private fun write(output: OutputStream, command: Int, arg0: Int, arg1: Int, payload: ByteArray) {
            val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(command).putInt(arg0).putInt(arg1).putInt(payload.size)
                .putInt(payload.sumOf { it.toInt() and 0xff }).putInt(command.inv())
            output.write(header.array())
            output.write(payload)
            output.flush()
        }
    }

    companion object {
        fun poll(condition: () -> Boolean): Boolean {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline) {
                if (condition()) return true
                Thread.sleep(10)
            }
            return condition()
        }
    }
}
