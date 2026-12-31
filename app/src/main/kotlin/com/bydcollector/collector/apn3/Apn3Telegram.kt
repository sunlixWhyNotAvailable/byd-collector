package com.bydcollector.collector.apn3

import android.util.Log
import com.bydcollector.collector.telegram.TelegramTcp
import com.bydcollector.collector.util.BoundedUtf8Text
import com.bydcollector.collector.util.readBoundedUtf8
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import java.io.IOException
import java.net.*
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/** One HTTPS attempt, without a fallback socket or transparent HTTP replay. */
internal class Apn3Telegram private constructor(private val lease: Apn3Lease) : Dns {
    companion object {
        fun open(): Apn3Telegram? {
            // No Android calls on the JVM-only ordinary path.
            val shell = Apn3Manager.shellState().isNotEmpty()
            if (!shell && Apn3Client.current().token.isEmpty() && Apn3Client.current().pins.isEmpty()) return null
            val lease = Apn3Lease(if (shell) "telegram-shell" else "telegram-app")
            if (lease.network.token.isEmpty() && lease.network.pins.isEmpty()) return null
            return Apn3Telegram(lease)
        }
        private val random = SecureRandom()
    }

    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname != "api.telegram.org") throw UnknownHostException("Unexpected Telegram hostname")
        try {
            if (lease.network.token.isEmpty()) {
                return Dns.SYSTEM.lookup(hostname).filterNot { it.hostAddress in lease.network.pins }
                    .ifEmpty { throw UnknownHostException("Telegram still pinned to APN3") }
            }
            val dns = "1.1.1.1"
            val id = random.nextInt(65536)
            val query = Apn3Packets.dnsQuery(hostname, id)
            lease.prepare(dns)
            val answers = DatagramSocket(null).use { socket ->
                socket.soTimeout = 5000
                socket.bind(InetSocketAddress(InetAddress.getByName(lease.network.source), 0))
                socket.connect(InetAddress.getByName(dns), 53)
                socket.send(DatagramPacket(query, query.size))
                val packet = DatagramPacket(ByteArray(4096), 4096)
                socket.receive(packet)
                Apn3Packets.dnsAnswers(packet.data.copyOf(packet.length), id)
            }
            var failed: Exception? = null
            for (ip in answers) {
                try {
                    lease.prepare(requireNotNull(ip.hostAddress))
                    return listOf(ip)
                } catch (error: Exception) {
                    failed?.let(error::addSuppressed)
                    failed = error
                }
            }
            throw failed ?: UnknownHostException("No Telegram IPv4 answer")
        } catch (error: Exception) {
            throw UnknownHostException("Telegram route lookup failed").apply { initCause(error) }
        }
    }

    @Volatile private var call: Call? = null
    @Volatile private var cancelled = false
    fun cancel() {
        cancelled = true
        call?.cancel()
    }

    fun post(url: URL, bytes: ByteArray, connect: Int, read: Int, limit: Int,
        onWritten: (() -> Unit)? = null, onStatus: ((Int) -> Unit)? = null,
        tcp: TelegramTcp? = null): Pair<Int, BoundedUtf8Text> {
        try {
            val client = OkHttpClient.Builder()
                .dns(this).proxy(Proxy.NO_PROXY)
                .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
                .protocols(listOf(Protocol.HTTP_1_1))
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .connectTimeout(connect.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(read.toLong(), TimeUnit.MILLISECONDS)
                .build()
            val transport = if (tcp == null) client else client.newBuilder()
                .sslSocketFactory(tcp.observe(client.sslSocketFactory), checkNotNull(client.x509TrustManager))
                .build()
            val body = object : RequestBody() {
                override fun contentType() = "application/x-www-form-urlencoded; charset=UTF-8".toMediaType()
                override fun contentLength() = bytes.size.toLong()
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) {
                    tcp?.beforeWrite()
                    sink.write(bytes)
                    if (onWritten != null) {
                        sink.flush()
                        onWritten()
                    }
                }
            }
            val request = Request.Builder().url(url).post(body).header("Connection", "close")
                .header("Accept", "application/json").header("User-Agent", "BYDCollector").build()
            val active = transport.newCall(request)
            call = active
            if (cancelled) throw IOException("Telegram receive cancelled before connect")
            return active.execute().use { response ->
                onStatus?.invoke(response.code)
                response.code to (readBoundedUtf8(response.body?.byteStream(), limit)
                    ?: BoundedUtf8Text("", truncated = false))
            }
        } finally {
            call = null
            // A cleanup error cannot turn Telegram's confirmed result into a retry.
            try { lease.close() }
            catch (error: Exception) { Log.e("CollectorApn3", "Telegram release", error) }
        }
    }
}
