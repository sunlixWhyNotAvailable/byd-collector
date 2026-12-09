package com.bydcollector.collector.adb

import java.io.EOFException
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

//implements the small local adb client needed on dilink without depending on an external adb server
class AdbLocalClient(
    private val keyDir: File,
    private val eventSink: ((category: String, message: String, detail: String?) -> Unit)? = null,
    private val endpoints: List<AdbEndpoint> = LOCAL_ADB_ENDPOINTS,
    private val cancellation: AdbCancellation = AdbCancellation(),
    /** Manual Grant: admitted before background ADB work that has not started yet. */
    private val manualPriority: Boolean = false
) {
    @Volatile private var lastSessionUse: AdbSessionUse? = null

    /** Set before the public-key write begins: even a failed write may already have shown the RSA prompt. */
    @Volatile var publicKeySendStarted = false
        private set

    init {
        require(endpoints.all { it.isLoopbackHost() }) {
            "AdbLocalClient endpoints must use loopback hosts only"
        }
    }

    fun execShell(
        command: String,
        timeoutMs: Int = SHELL_TIMEOUT_MS,
        allowAuthorizationPrompt: Boolean = false,
        authLockTimeoutMs: Long = AUTH_LOCK_TIMEOUT_MS
    ): AdbShellResult {
        cancellation.throwIfCancelled()
        //keeps shell calls serialized with auth so one adb socket owns the rsa prompt/handshake sequence
        if (!tryAcquireAuthLock(authLockTimeoutMs)) {
            return AdbShellResult(
                ok = false,
                output = "",
                error = "adb_authorization_unavailable: ADB auth lock timeout",
                elapsedMs = 0
            )
        }
        return try {
            var lastResult: AdbShellResult? = null
            for (endpoint in endpoints) {
                val result = execShell(endpoint, command, timeoutMs, allowAuthorizationPrompt)
                if (!shouldTryNextEndpoint(result.error) || endpoint == endpoints.last()) return result
                lastResult = result
            }
            lastResult ?: AdbShellResult(
                ok = false,
                output = "",
                error = "adb_authorization_unavailable: Local ADB daemon is not reachable",
                elapsedMs = 0
            )
        } finally {
            AUTH_LOCK.release()
        }
    }

    private fun execShell(
        endpoint: AdbEndpoint,
        command: String,
        timeoutMs: Int,
        allowAuthorizationPrompt: Boolean
    ): AdbShellResult {
        var use: AdbSessionUse? = null
        return try {
            use = acquireSession(endpoint, allowAuthorizationPrompt)
            val session = use.session
            val commandResult = runShell(session.socket, session.input, session.output,
                command, timeoutMs, session.nextStreamId++)
            if (!commandResult.reusable) {
                val cleanup = discardSession(session)
                return commandResult.result.let { result ->
                    if (cleanup == null) result else result.copy(error = "${result.error}\nADB cleanup: ${cleanup.stackTraceToString()}")
                }
            }
            commandResult.result
        } catch (error: AdbAuthorizationFailed) {
            AdbShellResult(false, "", "${error.result.category}: ${error.result.message}\n${error.stackTraceToString()}", 0)
        } catch (error: AdbOperationCancelledException) {
            use?.let { discardSession(it.session)?.let(error::addSuppressed) }
            throw error
        } catch (error: Exception) {
            use?.let { discardSession(it.session)?.let(error::addSuppressed) }
            cancellation.throwIfCancelled(error)
            AdbShellResult(
                ok = false,
                output = "",
                error = "${error::class.java.simpleName}: ${error.message}\n${error.stackTraceToString()}",
                elapsedMs = 0
            )
        } finally {
            use?.let { cancellation.unregister(it.lease) }
        }
    }

    fun checkAuthorization(): AdbAuthorizationResult {
        return authorizeAcrossEndpoints(
            allowAuthorizationPrompt = false,
            timeoutMessage = "ADB authorization check timed out"
        )
    }

    /** Checks the existing ADB identity without creating, migrating, or prompting for a key. */
    fun checkAuthorizationReadOnly(): AdbAuthorizationResult {
        val keyPair = loadExistingKeyPairReadOnly() ?: return AdbAuthorizationResult(
            category = "adb_authorization_required",
            message = "ADB key is not available; request authorization from the app UI first",
            detail = "no existing ADB private key"
        )
        return authorizeAcrossEndpoints(
            allowAuthorizationPrompt = false,
            timeoutMessage = "ADB authorization check timed out",
            keyPair = keyPair
        )
    }

    fun requestAuthorization(): AdbAuthorizationResult {
        return authorizeAcrossEndpoints(
            allowAuthorizationPrompt = true,
            timeoutMessage = "ADB authorization timed out; accept RSA, then tap Grant ADB"
        )
    }

    private fun authorizeAcrossEndpoints(
        allowAuthorizationPrompt: Boolean,
        timeoutMessage: String,
        keyPair: KeyPair? = null
    ): AdbAuthorizationResult {
        cancellation.throwIfCancelled()
        if (!tryAcquireAuthLock()) {
            return AdbAuthorizationResult(
                category = "adb_authorization_unavailable",
                message = "ADB auth lock timeout",
                detail = "another local ADB operation is still running"
            )
        }
        return try {
            var lastResult: AdbAuthorizationResult? = null
            for (endpoint in endpoints) {
                val result = checkAuthorization(endpoint, allowAuthorizationPrompt, timeoutMessage, keyPair)
                if (!shouldTryNextEndpoint(result.category) || endpoint == endpoints.last()) return result
                lastResult = result
            }
            lastResult ?: AdbAuthorizationResult(
                category = "adb_authorization_unavailable",
                message = "Local ADB daemon is not reachable",
                detail = "no endpoint attempted"
            )
        } finally {
            AUTH_LOCK.release()
        }
    }

    private fun checkAuthorization(
        endpoint: AdbEndpoint,
        allowAuthorizationPrompt: Boolean,
        timeoutMessage: String,
        keyPair: KeyPair? = null
    ): AdbAuthorizationResult {
        var use: AdbSessionUse? = null
        return try {
            // An explicit check proves current authorization, not merely an old connection flag.
            use = acquireSession(endpoint, allowAuthorizationPrompt, fresh = true, keyPair = keyPair)
            use.authorization
        } catch (error: AdbAuthorizationFailed) {
            error.result.copy(detail = error.stackTraceToString())
        } catch (error: AdbOperationCancelledException) {
            use?.let { discardSession(it.session)?.let(error::addSuppressed) }
            throw error
        } catch (error: ConnectException) {
            AdbAuthorizationResult(
                category = "adb_authorization_unavailable",
                message = "Local ADB daemon is not reachable",
                detail = "target=${endpoint.host}:${endpoint.port}\n${error.stackTraceToString()}"
            )
        } catch (error: SocketTimeoutException) {
            AdbAuthorizationResult(
                category = "adb_authorization_timeout",
                message = timeoutMessage,
                detail = "target=${endpoint.host}:${endpoint.port}\n${error.stackTraceToString()}"
            )
        } catch (error: SocketException) {
            cancellation.throwIfCancelled(error)
            AdbAuthorizationResult(
                category = "adb_authorization_error",
                message = "ADB authorization check failed",
                detail = error.stackTraceToString()
            )
        } catch (error: Exception) {
            cancellation.throwIfCancelled(error)
            AdbAuthorizationResult(
                category = "adb_authorization_error",
                message = "ADB authorization check failed",
                detail = error.stackTraceToString()
            )
        } finally {
            use?.let { cancellation.unregister(it.lease) }
        }
    }

    private fun acquireSession(
        endpoint: AdbEndpoint,
        allowAuthorizationPrompt: Boolean,
        fresh: Boolean = false,
        keyPair: KeyPair? = null
    ): AdbSessionUse {
        check(AUTH_LOCK.isHeldByCurrentThread)
        cancellation.throwIfCancelled()
        var lease: AdbSocketLease? = null
        try {
            val keys = keyPair ?: loadOrCreateKeyPair()
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(keys.private.encoded)
            val identity = digest.digest(keys.public.encoded)
            val directory = keyDir.canonicalPath
            var session = retainedSession
            if (session != null && (fresh || session.directory != directory || !session.identity.contentEquals(identity) ||
                    session.endpoint != endpoint || session.socket.isClosed || session.nextStreamId == Int.MAX_VALUE)) {
                discardSession(session)?.let { throw it }
                session = null
            }
            val authorization: AdbAuthorizationResult
            if (session == null) {
                lease = openLocalAdbSocket(endpoint)
                val socket = lease.socket
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                authorization = connectAuthorized(socket, input, output, allowAuthorizationPrompt, keys)
                if (authorization.category != "adb_authorization_connected") throw AdbAuthorizationFailed(authorization)
                cancellation.throwIfCancelled()
                session = AdbSession(socket, input, output, directory, identity, endpoint)
                retainedSession = session
            } else {
                lease = cancellation.register(session.socket)
                authorization = AdbAuthorizationResult("adb_authorization_connected", "ADB authorized", "existing authenticated transport")
            }
            val use = AdbSessionUse(session, lease, ++nextUseId, authorization)
            session.lastUseId = use.id
            lastSessionUse = use
            return use
        } catch (error: Exception) {
            // Never retain a connection after identity/authentication failure or partial acquisition.
            retainedSession?.let { discardSession(it)?.let(error::addSuppressed) }
            lease?.let {
                try { it.socket.close() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                cancellation.unregister(it)
            }
            cancellation.throwIfCancelled(error)
            throw error
        }
    }

    /** Teardown may close only the session last used by this caller, never newer work. */
    internal fun closeLastOwnedSession(authLockTimeoutMs: Long = AUTH_LOCK_TIMEOUT_MS) {
        val use = lastSessionUse ?: return
        if (!tryAcquireAuthLock(authLockTimeoutMs)) throw IllegalStateException("ADB teardown lock timeout")
        try {
            if (retainedSession === use.session && use.session.lastUseId == use.id) {
                discardSession(use.session)?.let { throw it }
            }
        } finally {
            AUTH_LOCK.release()
        }
    }

    private class AdbAuthorizationFailed(val result: AdbAuthorizationResult) :
        RuntimeException("${result.category}: ${result.message}\n${result.detail.orEmpty()}")

    private class AdbSession(
        val socket: Socket,
        val input: InputStream,
        val output: OutputStream,
        val directory: String,
        val identity: ByteArray,
        val endpoint: AdbEndpoint,
        var nextStreamId: Int = 1,
        var lastUseId: Long = 0L
    )

    private class AdbSessionUse(
        val session: AdbSession,
        val lease: AdbSocketLease,
        val id: Long,
        val authorization: AdbAuthorizationResult
    )

    private fun discardSession(session: AdbSession): Exception? {
        check(AUTH_LOCK.isHeldByCurrentThread)
        if (retainedSession === session) retainedSession = null
        return try { session.socket.close(); null } catch (error: Exception) { error }
    }

    fun keyFingerprint(): String {
        val publicKey = loadOrCreateKeyPair().public.encoded
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKey)
        return digest.joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun openLocalAdbSocket(endpoint: AdbEndpoint): AdbSocketLease {
        val socket = Socket()
        val lease = cancellation.register(socket)
        try {
            cancellation.throwIfCancelled()
            //normalizes local adb endpoints to loopback because the app must never shell out to remote hosts
            val socketAddress = when (endpoint.port) {
                5555 -> InetSocketAddress("127.0.0.1", 5555)
                1439 -> InetSocketAddress("127.0.0.1", 1439)
                else -> InetSocketAddress(endpoint.host, endpoint.port)
            }
            socket.connect(socketAddress, ADB_CONNECT_TIMEOUT_MS)
            socket.soTimeout = DEFAULT_TIMEOUT_MS
            socket.tcpNoDelay = true
            eventSink?.invoke(
                "adb_socket_connected",
                "Connected to local ADB daemon",
                "target=${endpoint.host}:${endpoint.port} connect_timeout_ms=$ADB_CONNECT_TIMEOUT_MS"
            )
            return lease
        } catch (error: Exception) {
            try { socket.close() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
            cancellation.unregister(lease)
            cancellation.throwIfCancelled(error)
            try {
                eventSink?.invoke("adb_socket_unavailable", "Local ADB connection setup failed",
                    "target=${endpoint.host}:${endpoint.port}\n${error.stackTraceToString()}")
            } catch (loggingError: Exception) {
                error.addSuppressed(loggingError)
            }
            throw error
        }
    }

    /** Opens an authenticated, unbounded shell stream; closing the handle closes the remote shell. */
    fun openShellStream(
        command: String,
        output: OutputStream,
        allowAuthorizationPrompt: Boolean = false
    ): AdbShellStream {
        require(command.isNotBlank()) { "command must not be blank" }
        cancellation.throwIfCancelled()
        if (!tryAcquireAuthLock()) {
            throw IllegalStateException("adb_authorization_unavailable: ADB auth lock timeout")
        }
        try {
            var lastError: Throwable? = null
            for (endpoint in endpoints) {
                var lease: AdbSocketLease? = null
                try {
                    lease = openLocalAdbSocket(endpoint)
                    val socket = lease.socket
                    val input = socket.getInputStream()
                    val socketOutput = socket.getOutputStream()
                    val authResult = connectAuthorized(socket, input, socketOutput, allowAuthorizationPrompt)
                    if (authResult.category != "adb_authorization_connected") {
                        throw IllegalStateException("${authResult.category}: ${authResult.message}")
                    }
                    socket.soTimeout = DEFAULT_TIMEOUT_MS
                    val localId = 1
                    writePacket(socketOutput, COMMAND_OPEN, localId, 0, "shell:$command\u0000".toByteArray())
                    var remoteId = 0
                    while (remoteId == 0) {
                        cancellation.throwIfCancelled()
                        val packet = readPacket(input)
                        when (packet.command) {
                            COMMAND_OKAY -> if (packet.arg1 == localId) remoteId = packet.arg0
                            COMMAND_WRTE -> if (packet.arg1 == localId) {
                                remoteId = packet.arg0
                                output.write(packet.payload)
                                output.flush()
                                writePacket(socketOutput, COMMAND_OKAY, localId, remoteId, ByteArray(0))
                            }
                            COMMAND_CLSE -> throw IllegalStateException("ADB shell stream closed during open")
                        }
                    }
                    // Only an established stream may wait indefinitely; opening still holds AUTH_LOCK.
                    socket.soTimeout = 0
                    return AdbShellStream(lease, input, socketOutput, output, localId, remoteId)
                } catch (error: AdbOperationCancelledException) {
                    lease?.let {
                        try { it.socket.close() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                        cancellation.unregister(it)
                    }
                    throw error
                } catch (error: Exception) {
                    lastError = error
                    lease?.let {
                        try { it.socket.close() } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                        cancellation.unregister(it)
                    }
                    if (!shouldTryNextEndpoint(error.message)) throw error
                }
            }
            throw lastError ?: IllegalStateException("adb_authorization_unavailable: Local ADB daemon is not reachable")
        } finally {
            AUTH_LOCK.release()
        }
    }

    private fun tryAcquireAuthLock(timeoutMs: Long = AUTH_LOCK_TIMEOUT_MS): Boolean {
        return try {
            AUTH_LOCK.tryAcquire(timeoutMs, manualPriority)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw AdbOperationCancelledException()
        }
    }

    private fun shouldTryNextEndpoint(categoryOrError: String?): Boolean {
        val value = categoryOrError ?: return false
        return value.startsWith("adb_authorization_unavailable") ||
            value.startsWith("ConnectException:")
    }

    private fun connectAuthorized(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        allowAuthorizationPrompt: Boolean,
        existingKeyPair: KeyPair? = null
    ): AdbAuthorizationResult {
        cancellation.throwIfCancelled()
        val keyPair = existingKeyPair ?: loadOrCreateKeyPair()
        writePacket(output, COMMAND_CNXN, ADB_VERSION, ADB_MAX_DATA, ADB_BANNER.toByteArray())
        eventSink?.invoke(
            "adb_cnxn_sent",
            "ADB CNXN sent",
            "banner=${ADB_BANNER.trimEnd('\u0000')} allow_prompt=$allowAuthorizationPrompt"
        )

        var signatureSent = false
        var publicKeySent = false
        //tries signature auth first so already-approved installs avoid showing the rsa prompt again
        while (true) {
            cancellation.throwIfCancelled()
            val response = try {
                readPacket(input)
            } catch (error: SocketTimeoutException) {
                if (publicKeySent) {
                    return AdbAuthorizationResult(
                        category = "adb_authorization_timeout",
                        message = "ADB RSA prompt timed out; accept RSA, then tap Grant ADB",
                        detail = "prompt_sent=true\n${error.stackTraceToString()}"
                    )
                }
                throw error
            }
            eventSink?.invoke(
                "adb_handshake_response",
                "ADB handshake response received",
                response.summary()
            )
            if (signatureSent && !publicKeySent) {
                eventSink?.invoke(
                    "adb_signature_response",
                    "ADB signature response received",
                    response.summary()
                )
            }

            if (response.command == COMMAND_CNXN) {
                val authMode = when {
                    publicKeySent -> "public_key"
                    signatureSent -> "signature"
                    else -> "not_required"
                }
                return AdbAuthorizationResult(
                    category = "adb_authorization_connected",
                    message = "ADB authorized",
                    detail = "auth=$authMode"
                )
            }

            if (response.command != COMMAND_AUTH || response.arg0 != AUTH_TOKEN) {
                return AdbAuthorizationResult(
                    category = "adb_authorization_error",
                    message = "ADB returned an unexpected handshake response",
                    detail = response.summary()
                )
            }

            if (!signatureSent) {
                writePacket(output, COMMAND_AUTH, AUTH_SIGNATURE, 0, signToken(keyPair.private, response.payload))
                signatureSent = true
                eventSink?.invoke(
                    "adb_signature_sent",
                    "ADB signature sent",
                    "token_bytes=${response.payload.size}"
                )
                continue
            }

            if (!publicKeySent) {
                if (!allowAuthorizationPrompt) {
                    return AdbAuthorizationResult(
                        category = "adb_authorization_required",
                        message = "ADB key is not authorized; request authorization from the app UI first",
                        detail = response.summary()
                    )
                }
                val publicKeyPayload = androidAdbPublicKey(keyPair.public as RSAPublicKey)
                publicKeySendStarted = true
                writePacket(output, COMMAND_AUTH, AUTH_RSAPUBLICKEY, 0, publicKeyPayload)
                publicKeySent = true
                eventSink?.invoke(
                    "adb_authorization_prompt_sent",
                    "ADB public key sent; accept RSA, then tap Grant ADB if it times out",
                    "key_comment=bydcollector@collector"
                )
                socket.soTimeout = AUTH_APPROVAL_TIMEOUT_MS
                continue
            }

            return AdbAuthorizationResult(
                category = "adb_authorization_required",
                message = "ADB key is not authorized after RSA public key prompt",
                detail = response.summary()
            )
        }
    }

    private fun runShell(
        socket: Socket,
        input: InputStream,
        output: OutputStream,
        command: String,
        timeoutMs: Int,
        localId: Int
    ): AdbCommandResult {
        val startedAt = System.currentTimeMillis()
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        //adds an explicit marker because adb shell streams do not otherwise expose the remote exit code
        val service = "shell:($command); echo __BYDCOLLECTOR_EXIT_${'$'}?__\u0000"
        var remoteId = 0
        val outputBuilder = StringBuilder()
        var stage = "open"
        try {
            cancellation.throwIfCancelled()
            // Once OPEN starts writing, execution is uncertain on failure: never replay here.
            writePacket(output, COMMAND_OPEN, localId, 0, service.toByteArray())
            stage = "read"
            while (true) {
                cancellation.throwIfCancelled()
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0L) throw SocketTimeoutException("ADB shell deadline exceeded")
                socket.soTimeout = TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                val packet = readPacket(input)
                // ADB permits late packets for a closed stream; never attribute them to the next one.
                if (packet.arg1 in 1 until localId &&
                    (packet.command == COMMAND_OKAY || packet.command == COMMAND_WRTE || packet.command == COMMAND_CLSE)) continue
                check(packet.arg1 == localId) { "ADB stream mismatch: expected=$localId ${packet.summary()}" }
                when (packet.command) {
                    COMMAND_OKAY -> {
                        check(remoteId == 0 && packet.arg0 != 0) { "Unexpected ADB OKAY: ${packet.summary()}" }
                        remoteId = packet.arg0
                    }
                    COMMAND_WRTE -> {
                        check(remoteId != 0 && packet.arg0 == remoteId) { "Unexpected ADB WRTE: ${packet.summary()}" }
                        outputBuilder.append(String(packet.payload))
                        writePacket(output, COMMAND_OKAY, localId, remoteId, ByteArray(0))
                    }
                    COMMAND_CLSE -> {
                        check(packet.arg0 == remoteId) { "Unexpected ADB CLSE: ${packet.summary()}" }
                        check(remoteId != 0) { "ADB shell stream rejected during open" }
                        writePacket(output, COMMAND_CLSE, localId, remoteId, ByteArray(0))
                        return AdbCommandResult(shellResult(outputBuilder.toString(), startedAt), reusable = true)
                    }
                    else -> error("Unexpected ADB shell packet: ${packet.summary()}")
                }
            }
        } catch (error: Exception) {
            cancellation.throwIfCancelled(error)
            val result = shellResult(outputBuilder.toString(), startedAt)
            return AdbCommandResult(result.copy(
                ok = false,
                error = "ADB shell stage=$stage command_may_have_started=true\n${error.stackTraceToString()}"
            ), reusable = false)
        }
    }

    private data class AdbCommandResult(val result: AdbShellResult, val reusable: Boolean)

    private fun shellResult(output: String, startedAt: Long): AdbShellResult {
        val marker = "__BYDCOLLECTOR_EXIT_"
        val markerStart = output.lastIndexOf(marker)
        val markerEnd = if (markerStart >= 0) output.indexOf("__", markerStart + marker.length) else -1
        val exitCode = if (markerStart >= 0 && markerEnd > markerStart) {
            output.substring(markerStart + marker.length, markerEnd).trim().toIntOrNull()
        } else {
            null
        }
        val cleanOutput = if (markerStart >= 0 && markerEnd > markerStart) {
            output.removeRange(markerStart, (markerEnd + 2).coerceAtMost(output.length)).trim()
        } else {
            output.trim()
        }
        return AdbShellResult(
            ok = exitCode == 0,
            output = cleanOutput,
            error = when {
                exitCode == null -> "shell exit marker missing"
                exitCode != 0 -> "shell exit code $exitCode"
                else -> null
            },
            elapsedMs = System.currentTimeMillis() - startedAt
        )
    }

    inner class AdbShellStream internal constructor(
        private val lease: AdbSocketLease,
        private val input: InputStream,
        private val socketOutput: OutputStream,
        private val output: OutputStream,
        private val localId: Int,
        private val remoteId: Int
    ) : AutoCloseable {
        private val socket = lease.socket
        private val closed = AtomicBoolean(false)
        private val cleaned = AtomicBoolean(false)
        private val outputLock = Any()
        private val reader = Thread({ readLoop() }, "bydcollector-adb-shell-stream").apply {
            isDaemon = true
            start()
        }

        val isAlive: Boolean
            get() = !closed.get() && reader.isAlive

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            synchronized(outputLock) {
                runCatching { writePacket(socketOutput, COMMAND_CLSE, localId, remoteId, ByteArray(0)) }
            }
            runCatching { socket.close() }
            if (Thread.currentThread() !== reader) runCatching { reader.join(STREAM_CLOSE_JOIN_MS) }
            cleanup()
        }

        private fun readLoop() {
            try {
                while (!closed.get()) {
                    cancellation.throwIfCancelled()
                    val packet = readPacket(input)
                    when (packet.command) {
                        COMMAND_WRTE -> if (packet.arg0 == remoteId && packet.arg1 == localId) {
                            output.write(packet.payload)
                            output.flush()
                            synchronized(outputLock) {
                                if (!closed.get()) writePacket(socketOutput, COMMAND_OKAY, localId, remoteId, ByteArray(0))
                            }
                        }
                        COMMAND_CLSE -> {
                            synchronized(outputLock) {
                                runCatching { writePacket(socketOutput, COMMAND_CLSE, localId, remoteId, ByteArray(0)) }
                            }
                            closed.set(true)
                        }
                    }
                }
            } catch (_: AdbOperationCancelledException) {
                //cancellation is the normal shutdown path for the diagnostic stream
            } catch (error: Throwable) {
                if (!closed.get()) {
                    eventSink?.invoke(
                        "adb_shell_stream_error",
                        "ADB shell stream stopped",
                        "${error::class.java.simpleName}: ${error.message ?: "no message"}"
                    )
                }
            } finally {
                cleanup()
            }
        }

        private fun cleanup() {
            if (!cleaned.compareAndSet(false, true)) return
            closed.set(true)
            runCatching { socket.close() }
            cancellation.unregister(lease)
            runCatching { output.close() }
        }
    }

    private fun loadOrCreateKeyPair(): KeyPair {
        val privateFile = File(keyDir, "adb_key.priv")
        val publicFile = File(keyDir, "adb_key.pub")
        keyDir.mkdirs()
        //keeps the same adb identity across app updates so the user grant remains stable
        migrateLegacyAdbKeyIfPresent(privateFile, publicFile)
        if (privateFile.exists()) {
            return try {
                val keyFactory = KeyFactory.getInstance("RSA")
                val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(privateFile.readBytes()))
                val publicKey = if (publicFile.exists()) {
                    keyFactory.generatePublic(X509EncodedKeySpec(publicFile.readBytes()))
                } else {
                    derivePublicKey(keyFactory, privateKey).also { publicFile.writeBytes(it.encoded) }
                }
                KeyPair(publicKey, privateKey)
            } catch (error: Exception) {
                throw IllegalStateException("Stored ADB key is invalid; refusing automatic replacement", error)
            }
        }

        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048)
        return generator.generateKeyPair().also { keyPair ->
            privateFile.writeBytes(keyPair.private.encoded)
            publicFile.writeBytes(keyPair.public.encoded)
        }
    }

    private fun loadExistingKeyPairReadOnly(): KeyPair? {
        val privateFile = File(keyDir, "adb_key.priv")
        val parent = keyDir.parentFile ?: return null
        val legacyPrivateFile = File(parent, "bydhud_adb_private.pk8")
        val privateSource = when {
            privateFile.isFile -> privateFile
            legacyPrivateFile.isFile -> legacyPrivateFile
            else -> return null
        }
        return try {
            val keyFactory = KeyFactory.getInstance("RSA")
            val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(privateSource.readBytes()))
            val publicFile = File(keyDir, "adb_key.pub")
            val publicKey = if (privateSource == privateFile && publicFile.isFile) {
                keyFactory.generatePublic(X509EncodedKeySpec(publicFile.readBytes()))
            } else {
                derivePublicKey(keyFactory, privateKey)
            }
            KeyPair(publicKey, privateKey)
        } catch (error: Exception) {
            throw IllegalStateException("Stored ADB key is invalid; refusing automatic replacement", error)
        }
    }

    private fun migrateLegacyAdbKeyIfPresent(privateFile: File, publicFile: File) {
        if (privateFile.exists()) return
        val legacyPrivateFile = File(keyDir.parentFile ?: return, "bydhud_adb_private.pk8")
        if (!legacyPrivateFile.exists()) return
        legacyPrivateFile.copyTo(privateFile, overwrite = false)
        if (publicFile.exists()) publicFile.delete()
        eventSink?.invoke(
            "adb_key_migrated",
            "Migrated legacy ADB private key",
            "source=bydhud_adb_private.pk8 target=${privateFile.absolutePath}"
        )
    }

    private fun derivePublicKey(keyFactory: KeyFactory, privateKey: PrivateKey): PublicKey {
        val rsaPrivateKey = privateKey as? RSAPrivateCrtKey
            ?: throw IllegalStateException("ADB private key does not include RSA CRT public parameters")
        return keyFactory.generatePublic(
            RSAPublicKeySpec(rsaPrivateKey.modulus, rsaPrivateKey.publicExponent)
        )
    }

    private fun signToken(privateKey: PrivateKey, token: ByteArray): ByteArray {
        //matches android adb's sha1 digestinfo signing format instead of a generic rsa signature wrapper
        val digestInfo = SHA1_DIGEST_INFO_PREFIX + token
        val signature = Signature.getInstance("NONEwithRSA")
        signature.initSign(privateKey)
        signature.update(digestInfo)
        return signature.sign()
    }

    private fun androidAdbPublicKey(publicKey: RSAPublicKey): ByteArray {
        //serializes rsa public key in android adb's little-endian wire format for AUTH_RSAPUBLICKEY
        val wordCount = 64
        val radix = BigInteger.ONE.shiftLeft(32)
        val mask = radix.subtract(BigInteger.ONE)
        var modulus = publicKey.modulus
        var rr = BigInteger.ONE.shiftLeft(4096).mod(modulus)
        val n0inv = modulus.and(mask).modInverse(radix).negate().mod(radix)
        val buffer = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN)

        buffer.putInt(wordCount)
        buffer.putInt(n0inv.toInt())
        repeat(wordCount) {
            buffer.putInt(modulus.and(mask).toInt())
            modulus = modulus.shiftRight(32)
        }
        repeat(wordCount) {
            buffer.putInt(rr.and(mask).toInt())
            rr = rr.shiftRight(32)
        }
        buffer.putInt(publicKey.publicExponent.toInt())

        val keyBody = Base64.getEncoder().encodeToString(buffer.array())
        return "$keyBody bydcollector@collector\u0000".toByteArray()
    }

    private fun writePacket(
        output: OutputStream,
        command: Int,
        arg0: Int,
        arg1: Int,
        payload: ByteArray
    ) {
        val header = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(command)
        header.putInt(arg0)
        header.putInt(arg1)
        header.putInt(payload.size)
        header.putInt(payload.sumOf { it.toInt() and 0xff })
        header.putInt(command.inv())
        output.write(header.array())
        if (payload.isNotEmpty()) output.write(payload)
        output.flush()
    }

    private fun readPacket(input: InputStream): AdbPacket {
        val header = readFully(input, 24)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val payloadLength = buffer.int
        val checksum = buffer.int
        val magic = buffer.int
        if (payloadLength !in 0..MAX_PAYLOAD) {
            throw IllegalStateException("ADB packet payload length out of range: $payloadLength")
        }
        val payload = if (payloadLength > 0) readFully(input, payloadLength) else ByteArray(0)
        if (payload.sumOf { it.toInt() and 0xff } != checksum) {
            eventSink?.invoke(
                "adb_packet_checksum_mismatch",
                "ADB packet checksum mismatch ignored",
                "command=0x${Integer.toHexString(command)} payload=$payloadLength"
            )
        }
        check(magic == command.inv()) { "ADB packet magic mismatch: command=0x${Integer.toHexString(command)} magic=0x${Integer.toHexString(magic)}" }
        return AdbPacket(command, arg0, arg1, payload)
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val count = input.read(bytes, offset, length - offset)
            if (count < 0) throw EOFException("EOF after $offset of $length bytes")
            offset += count
        }
        return bytes
    }

    private fun AdbPacket.summary(): String {
        return "command=0x${Integer.toHexString(command)} arg0=$arg0 arg1=$arg1 payload=${payload.size}"
    }

    private fun AdbEndpoint.isLoopbackHost(): Boolean {
        val value = host.trim().lowercase()
        return value == "localhost" ||
            value == "::1" ||
            value == "[::1]" ||
            value == "0:0:0:0:0:0:0:1" ||
            LOOPBACK_IPV4.matches(value)
    }

    companion object {
        const val COMMAND_CNXN = 0x4e584e43
        const val COMMAND_AUTH = 0x48545541
        const val COMMAND_OPEN = 0x4e45504f
        const val COMMAND_OKAY = 0x59414b4f
        const val COMMAND_CLSE = 0x45534c43
        const val COMMAND_WRTE = 0x45545257
        const val AUTH_TOKEN = 1
        const val AUTH_SIGNATURE = 2
        const val AUTH_RSAPUBLICKEY = 3
        private const val ADB_VERSION = 0x01000001
        private const val ADB_MAX_DATA = 262_144
        private const val MAX_PAYLOAD = 1_048_576
        private const val ADB_CONNECT_TIMEOUT_MS = 3_000
        private const val ADB_BANNER = "host::\u0000"
        private const val DEFAULT_TIMEOUT_MS = 5_000
        private const val AUTH_APPROVAL_TIMEOUT_MS = 60_000
        private const val AUTH_LOCK_TIMEOUT_MS = 70_000L
        private const val SHELL_TIMEOUT_MS = 15_000
        private const val STREAM_CLOSE_JOIN_MS = 1_000L
        private val AUTH_LOCK = AdbAuthGate()
        // Owned by this process, guarded by AUTH_LOCK; no Activity, sink or operation token is retained.
        private var retainedSession: AdbSession? = null
        private var nextUseId = 0L
        private val LOCAL_ADB_ENDPOINTS = listOf(
            AdbEndpoint("127.0.0.1", 5555)
        )
        private val LOOPBACK_IPV4 = Regex("""127(?:\.\d{1,3}){3}""")
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02,
            0x1a, 0x05, 0x00, 0x04, 0x14
        )
    }
}

/**
 * Process-wide ADB owner. Running work is never interrupted; when it releases, a waiting manual Grant
 * is admitted before background work, which keeps waiting only within its own unchanged lock budget.
 */
internal class AdbAuthGate {
    // ponytail: priority is per acquisition; one background op may run between two manual-flow ops.
    private val state = ReentrantLock()
    private val changed = state.newCondition()
    private var owner: Thread? = null
    private var holds = 0
    private var manualWaiting = 0

    val isHeldByCurrentThread: Boolean
        get() = state.withLock { owner === Thread.currentThread() }

    fun tryAcquire(timeoutMs: Long, manual: Boolean): Boolean = state.withLock {
        val current = Thread.currentThread()
        if (owner === current) {
            holds++
            return true
        }
        if (Thread.interrupted()) throw InterruptedException()
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        if (manual) manualWaiting++
        try {
            while (owner != null || (!manual && manualWaiting > 0)) {
                if (remaining <= 0L) return false
                remaining = changed.awaitNanos(remaining)
            }
            owner = current
            holds = 1
            true
        } finally {
            if (manual) {
                manualWaiting--
                changed.signalAll()
            }
        }
    }

    fun release() {
        state.withLock {
            check(owner === Thread.currentThread()) { "ADB auth lock is not held by this thread" }
            if (--holds == 0) {
                owner = null
                changed.signalAll()
            }
        }
    }
}

class AdbCancellation {
    private val cancelled = AtomicBoolean(false)
    private val sockets = ConcurrentHashMap.newKeySet<AdbSocketLease>()
    @Volatile private var closeFailure: Exception? = null

    val isCancelled: Boolean
        get() = cancelled.get()

    fun cancel() {
        if (!cancelled.compareAndSet(false, true)) return
        // Concurrent removal can invalidate toList's size-based singleton path.
        for (lease in sockets) recordCloseFailure(lease.cancel())
    }

    internal fun register(socket: Socket): AdbSocketLease {
        val lease = AdbSocketLease(socket)
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            recordCloseFailure(lease.cancel())
            throwIfCancelled()
        }
        sockets += lease
        try {
            throwIfCancelled()
            return lease
        } catch (error: AdbOperationCancelledException) {
            lease.cancel()?.let(error::addSuppressed)
            unregister(lease)
            throw error
        }
    }

    internal fun unregister(lease: AdbSocketLease) {
        // Retire before another operation borrows the socket, even if cancel already took a snapshot.
        lease.release()
        sockets -= lease
    }

    fun throwIfCancelled(cause: Throwable? = null) {
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw AdbOperationCancelledException(cause).also { error ->
                closeFailure?.let { if (it !== cause) error.addSuppressed(it) }
            }
        }
    }

    @Synchronized private fun recordCloseFailure(error: Exception?) {
        if (error == null) return
        val first = closeFailure
        if (first == null) closeFailure = error else if (first !== error) first.addSuppressed(error)
    }
}

internal class AdbSocketLease(val socket: Socket) {
    private var active = true

    @Synchronized fun release() { active = false }

    @Synchronized fun cancel(): Exception? =
        if (!active) null else try { socket.close(); null } catch (error: Exception) { error }
}

class AdbOperationCancelledException(cause: Throwable? = null) : RuntimeException("ADB operation cancelled", cause)

data class AdbEndpoint(
    val host: String,
    val port: Int
)

data class AdbAuthorizationResult(
    val category: String,
    val message: String,
    val detail: String?
)

data class AdbShellResult(
    val ok: Boolean,
    val output: String,
    val error: String?,
    val elapsedMs: Long
)

private data class AdbPacket(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val payload: ByteArray
)
