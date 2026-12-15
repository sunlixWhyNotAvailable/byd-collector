package com.bydcollector.collector.apn3

import android.content.Context
import android.net.*
import android.os.*
import android.util.Log
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.direct.CollectorHelperProtocol
import com.bydcollector.collector.data.direct.DirectVehicleHelperClient
import com.bydcollector.collector.ha.tailscale.HaTailscaleRuntime
import com.bydcollector.collector.runtime.RuntimeEndpoint
import com.bydcollector.collector.util.diagnosticDetail
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** The application keeps its socket identity. Only IPv4 destinations cross the private Binder. */
internal object Apn3Client {
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "apn3-control") }
    @Volatile private var helper: IBinder? = null
    private var death: IBinder.DeathRecipient? = null
    private var callback: Binder? = null
    private var connectivity: ConnectivityManager? = null
    private var registered = false
    // Arm the UI deadline at selection time, even if a previous Binder call is still blocked.
    @Volatile private var requested: Discovery? = null
    private var discovery: Discovery? = null // Worker-owned activation for the current callback.
    private val selected get() = discovery != null
    private var owner: Any? = null
    private var context: Context? = null
    private var onChange: (() -> Unit)? = null
    private val pending = LinkedHashSet<Apn3Lease>()
    // Independent of the Binder worker: even a stuck CONFIGURE must leave the UI bounded.
    private val deadlines by lazy { Handler(Looper.getMainLooper()) }
    private class Discovery(val id: Long, val app: Context) : Runnable {
        val state = AtomicReference("pending")
        @Volatile var lastFailure: Exception? = null

        override fun run() {
            if (requested !== this || !state.compareAndSet("pending", "failed")) return
            RuntimeEndpoint.changed(app)
            val error = TimeoutException("APN3 service check exceeded 10000 ms (request=$id)")
            lastFailure?.let { error.initCause(it) }
            recordFailure(app, "discovery_timeout", error)
        }

        fun complete(value: String) {
            deadlines.removeCallbacks(this)
            if (state.getAndSet(value) != value) RuntimeEndpoint.changed(app)
        }
    }

    private fun recordFailure(app: Context, stage: String, error: Exception) {
        Log.e("CollectorApn3", stage, error)
        try {
            (app as BydCollectorApplication).operationalEventJournal.tryAppend(
                java.time.Instant.now().toString(), SystemClock.elapsedRealtime(),
                "apn3_client_error", stage, error.diagnosticDetail("stage=$stage"))
        } catch (storage: Exception) {
            error.addSuppressed(storage)
            Log.e("CollectorApn3", "Cannot retain $stage", error)
        }
    }

    fun statusFor(id: Long): String = requested?.takeIf { it.id == id }?.state?.get() ?: "pending"

    private fun startDiscovery(id: Long?, app: Context) {
        requested?.let { deadlines.removeCallbacks(it) }
        requested = id?.let { Discovery(it, app) }
        requested?.let { deadlines.postDelayed(it, 10_000L) }
        RuntimeEndpoint.changed(app)
    }

    @Volatile private var snapshot = Path()
    internal data class Path(val token: String = "", val source: String = "", val pins: Set<String> = emptySet()) {
        companion object {
            fun parse(json: JSONObject): Path {
                val pins = json.optJSONArray("pins")
                return Path(json.getString("token"), json.getString("source"),
                    if (pins == null) emptySet() else (0 until pins.length()).map { pins.getString(it) }.toSet())
            }
        }
    }

    fun current(): Path = snapshot
    @Synchronized fun configure(service: Any, app: Context, request: Long?, notify: () -> Unit) {
        owner = service
        val application = app.applicationContext
        if (requested?.id != request) startDiscovery(request, application)
        worker.execute {
            context = application
            onChange = notify
            val next = requested
            if (discovery !== next) {
                discovery = next
                callback = null // Invalidate the helper's lastSent even for an identical result.
            } else if (next == null || helper != null) return@execute
            refresh()
        }
    }

    @Synchronized fun detach(service: Any) {
        if (owner !== service) return
        owner = null
        requested?.let { startDiscovery(null, it.app) }
        worker.execute {
            onChange = null
            if (selected) {
                discovery = null
                callback = null
                refresh()
            }
        }
    }

    private val wakeQueued = java.util.concurrent.atomic.AtomicBoolean()
    fun wake() {
        if (!wakeQueued.compareAndSet(false, true)) return
        worker.execute {
            wakeQueued.set(false)
            if (selected) refresh()
        }
    }

    private val networks by lazy { object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = wake()
        override fun onLost(network: Network) = wake()
        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = wake()
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = wake()
    } }

    private fun publish(path: Path) {
        val previous = snapshot
        if (previous == path) return
        snapshot = path
        val handover = previous.token != path.token || previous.source != path.source
        if (handover) HaTailscaleRuntime.current()?.physicalNetworkChanged()
        else if (path.pins.any { it !in previous.pins }) HaTailscaleRuntime.current()?.pinsChanged()
        if (handover || (previous.pins.isNotEmpty() && path.pins.isEmpty())) onChange?.invoke()
    }

    private fun observe(binder: IBinder) {
        if (helper === binder && callback != null) return
        if (helper !== binder) {
            val recipient = IBinder.DeathRecipient {
                worker.execute {
                    if (helper !== binder) return@execute
                    helper = null
                    callback = null
                    synchronized(this@Apn3Client) {
                        val active = discovery
                        // A helper restart must not extend an already running deadline.
                        if (active != null && active === requested && active.state.get() != "pending") {
                            startDiscovery(active.id, active.app)
                            discovery = requested
                        }
                    }
                    publish(Path())
                    if (selected || pending.isNotEmpty()) refresh()
                }
            }
            binder.linkToDeath(recipient, 0)
            death?.let { old -> helper?.takeIf { it.isBinderAlive }?.unlinkToDeath(old, 0) }
            helper = binder
            death = recipient
        }
        callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != 1 || getCallingUid() != 2000) return false
                data.enforceInterface(Apn3Manager.CALLBACK)
                val value = data.readString() ?: return false
                worker.execute {
                    if (helper !== binder || callback !== this || discovery !== requested) return@execute
                    try {
                        val response = JSONObject(value)
                        val next = Path.parse(response)
                        val status = response.getString("status")
                        if (selected && (status == "found" || status == "failed")) discovery?.complete(status)
                        if (selected || next.token.isEmpty()) publish(next)
                    } catch (error: Exception) {
                        discovery?.lastFailure = error
                        recordFailure(checkNotNull(context), "state", error)
                    }
                }
                return true
            }
        }
    }

    private var retry: java.util.concurrent.ScheduledFuture<*>? = null
    @Suppress("DEPRECATION")
    private fun refresh() {
        retry?.cancel(false)
        if (!selected) publish(Path(pins = snapshot.pins))
        try {
            val manager = connectivity ?: context?.getSystemService(ConnectivityManager::class.java)?.also { connectivity = it }
            // Observer failure must not block disable, retirement, or the shell's independent check.
            if (manager != null && registered != selected) try {
                if (selected) manager.registerNetworkCallback(NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), networks)
                else manager.unregisterNetworkCallback(networks)
                registered = selected
            } catch (error: Exception) {
                Log.e("CollectorApn3", "network observer", error)
                if (selected) retry = worker.schedule(::refresh, 30, TimeUnit.SECONDS)
            }
            if (!selected && helper == null && pending.isEmpty()) return
            val binder = helper?.takeIf { it.isBinderAlive } ?: DirectVehicleHelperClient().apnBinder()
                ?: throw IOException("Waiting for compatible APN3 helper")
            observe(binder)
            val wifi = selected && manager != null && manager.allNetworks.any {
                manager.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            send(Apn3Manager.CONFIGURE) {
                writeStrongBinder(callback)
                writeInt(if (selected) 1 else 0)
                writeInt(if (wifi) 1 else 0)
            }
            val retired = pending.iterator()
            while (retired.hasNext()) {
                retired.next().request(Apn3Manager.RELEASE, "")
                retired.remove()
            }
        } catch (error: Exception) {
            discovery?.lastFailure = error
            recordFailure(checkNotNull(context), "configure", error)
            retry?.cancel(false)
            if (selected || pending.isNotEmpty() || helper != null) {
                retry = worker.schedule(::refresh, 5, TimeUnit.SECONDS)
            }
        }
    }

    fun retire(lease: Apn3Lease) {
        worker.execute {
            try { lease.request(Apn3Manager.RELEASE, "") }
            catch (error: Exception) {
                Log.e("CollectorApn3", "defer release", error)
                pending.add(lease)
                refresh()
            }
        }
    }

    fun send(op: Int, payload: Parcel.() -> Unit) {
        val binder = helper ?: throw IOException("APN3 helper disconnected")
        val input = Parcel.obtain()
        val result = Parcel.obtain()
        try {
            input.writeInterfaceToken(CollectorHelperProtocol.DESCRIPTOR)
            input.writeInt(op)
            input.payload()
            if (!binder.transact(CollectorHelperProtocol.TX_APN3, input, result, 0)) throw IOException("APN3 request rejected")
            val reason = result.readString() ?: throw IOException("Missing APN3 acknowledgement")
            if (reason.isNotEmpty()) throw IOException(reason)
        } finally { result.recycle(); input.recycle() }
    }
}

internal class Apn3Lease(private val consumer: String) : java.io.Closeable {
    private val shell = consumer == "telegram-shell"
    private val id = UUID.randomUUID().toString()
    private fun path(): Apn3Client.Path {
        if (!shell) return Apn3Client.current()
        val state = Apn3Manager.shellState()
        return if (state.isEmpty()) Apn3Client.Path() else Apn3Client.Path.parse(JSONObject(state))
    }
    val network = path()
    @Volatile private var closed = false
    @Volatile private var claimed = false

    fun request(op: Int, ip: String) {
        if (shell) Apn3Manager.shellRoute(op, network.token, id, ip)
        else Apn3Client.send(op) {
            writeString(network.token); writeString(id); writeString(consumer); writeString(ip)
        }
    }

    @Synchronized fun prepare(ip: String) {
        val live = path()
        if (closed || live.token != network.token || live.source != network.source) throw IOException("APN3 session changed")
        if (ip in live.pins) throw IOException("Destination is still routed through APN3")
        if (network.token.isEmpty()) return
        claimed = true
        request(Apn3Manager.CLAIM, ip)
        if (path() != network) throw IOException("APN3 network changed during route preparation")
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        if (!claimed) return
        if (shell) request(Apn3Manager.RELEASE, "") else Apn3Client.retire(this)
    }
}
