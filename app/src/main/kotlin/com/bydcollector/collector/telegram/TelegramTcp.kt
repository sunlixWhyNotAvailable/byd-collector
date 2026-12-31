package com.bydcollector.collector.telegram

import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.Log
import com.bydcollector.collector.util.diagnosticDetail
import java.net.InetAddress
import java.net.Socket
import javax.net.ssl.SSLSocketFactory

internal enum class TelegramTcpEvidence { ACKED, UNSENT, SENT_NO_ACK, UNAVAILABLE }

internal data class TelegramTcpSample(val acked: Long, val queued: Long, val unsent: Long) {
    val end get() = acked + queued

    // TLS shutdown can append bytes after the POST. Only count bytes inside the flushed request.
    fun evidence(requestEnd: Long): TelegramTcpEvidence = when {
        end < requestEnd -> TelegramTcpEvidence.UNAVAILABLE
        acked >= requestEnd -> TelegramTcpEvidence.ACKED
        end - unsent < requestEnd -> TelegramTcpEvidence.UNSENT
        else -> TelegramTcpEvidence.SENT_NO_ACK
    }
}

/** One sendMessage socket. No reads between flush and the end of the HTTP attempt. */
internal class TelegramTcp {
    private var socket: Socket? = null
    private var descriptor: ParcelFileDescriptor? = null
    private var before: TelegramTcpSample? = null
    private var flushed: TelegramTcpSample? = null
    private var problem: Throwable? = null
    var diagnostic = "tcp=unavailable"
        private set

    fun observe(tls: SSLSocketFactory) = object : SSLSocketFactory() {
        override fun createSocket(raw: Socket, host: String, port: Int, autoClose: Boolean): Socket {
            if (socket != null) problem = IllegalStateException("Multiple Telegram TCP sockets")
            socket = raw
            return tls.createSocket(raw, host, port, autoClose)
        }
        override fun getDefaultCipherSuites() = tls.defaultCipherSuites
        override fun getSupportedCipherSuites() = tls.supportedCipherSuites
        override fun createSocket() = tls.createSocket()
        override fun createSocket(h: String, p: Int) = tls.createSocket(h, p)
        override fun createSocket(h: String, p: Int, a: InetAddress, l: Int) = tls.createSocket(h, p, a, l)
        override fun createSocket(h: InetAddress, p: Int) = tls.createSocket(h, p)
        override fun createSocket(h: InetAddress, p: Int, a: InetAddress, l: Int) = tls.createSocket(h, p, a, l)
    }

    fun beforeWrite() = measure {
        val raw = checkNotNull(socket) { "No underlying Telegram TCP socket" }
        check(Build.VERSION.SDK_INT >= 29) { "Socket duplication requires Android 10" }
        check(loaded)
        descriptor = checkNotNull(ParcelFileDescriptor.fromSocket(raw)) { "Cannot duplicate Telegram TCP socket" }
        before = read()
    }

    fun afterFlush(bodySize: Int) = measure {
        val start = checkNotNull(before)
        val current = read()
        check(current.acked >= start.acked && current.end >= start.end + bodySize) {
            "Incomplete TCP boundary before=$start flushed=$current body_bytes=$bodySize"
        }
        flushed = current
    }

    fun onFailure(error: Exception): TelegramTcpEvidence {
        var evidence = TelegramTcpEvidence.UNAVAILABLE
        measure {
            val target = checkNotNull(flushed) { "Missing TCP flush boundary" }
            val fd = checkNotNull(descriptor)
            descriptor = null
            val last = fd.use {
                // The duplicate keeps TCP observable even when the HTTP client closed its socket.
                checkNotNull(socket).close()
                val current = read(it.fd)
                if (current.acked >= target.acked && current.evidence(target.end) == TelegramTcpEvidence.UNSENT) {
                    // Discard any unsent tail on last close. Recheck in case it drained meanwhile.
                    read(it.fd, abortUnsent = true)
                } else current
            }
            check(last.acked >= target.acked) { "TCP counters reset flushed=$target last=$last" }
            evidence = last.evidence(target.end)
            diagnostic = "tcp=${evidence.name.lowercase()} flushed=$target last=$last"
        }
        problem?.let {
            error.addSuppressed(it)
            diagnostic = "tcp=unavailable cause=${it.javaClass.simpleName} ${it.message.orEmpty()}"
        }
        return evidence
    }

    fun close() {
        try { descriptor?.close() }
        catch (error: Exception) { Log.w("TelegramTcp", error.diagnosticDetail("stage=tcp_close")) }
    }

    private inline fun measure(action: () -> Unit) {
        if (problem != null) return
        try { action() }
        catch (error: Exception) { problem = error }
        catch (error: LinkageError) { problem = error }
    }

    private fun read(fd: Int = checkNotNull(descriptor).fd, abortUnsent: Boolean = false): TelegramTcpSample {
        val values = sample(fd, abortUnsent)
        return TelegramTcpSample(values[0], values[1], values[2])
    }

    private external fun sample(fd: Int, abortUnsent: Boolean): LongArray

    private companion object {
        val loaded by lazy {
            if (Process.myUid() == 2000) {
                // app_process receives the installed base APK as its only class path.
                val apk = checkNotNull(System.getenv("CLASSPATH"))
                check(apk.startsWith("/data/app/") && apk.endsWith("/base.apk") && ':' !in apk)
                System.load("$apk!/lib/arm64-v8a/libcollector_telegram_tcp.so")
            } else System.loadLibrary("collector_telegram_tcp")
            true
        }
    }
}
