package com.bydcollector.collector.apn3

import android.content.Context
import android.net.*
import android.os.*
import android.util.Log
import com.bydcollector.collector.direct.CollectorHelperProtocol
import com.bydcollector.collector.data.direct.DirectVehicleHelperClient
import com.bydcollector.collector.ha.tailscale.HaTailscaleRuntime
import com.bydcollector.collector.runtime.RuntimeEndpoint
import org.json.JSONObject
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The application keeps its socket identity. Only IPv4 destinations cross the private Binder. */
internal object Apn3Client {
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "apn3-control") }
    @Volatile private var helper: IBinder? = null
    private var death: IBinder.DeathRecipient? = null
    private var callback: Binder? = null
    private var connectivity: ConnectivityManager? = null
    private var registered = false
    private var selected = false
    private var owner: Any? = null
    private var context: Context? = null
    private var onChange: (() -> Unit)? = null
    private val pending = LinkedHashSet<Apn3Lease>()
    @Volatile var status = "pending"
        private set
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
    fun configure(service: Any, app: Context, enabled: Boolean, notify: () -> Unit) {
        worker.execute {
            owner = service
            context = app.applicationContext
            onChange = notify
            if (selected == enabled && (!enabled || helper != null)) return@execute
            selected = enabled
            refresh()
        }
    }

    fun detach(service: Any) {
        worker.execute {
            if (owner !== service) return@execute
            owner = null
            onChange = null
            if (selected) {
                selected = false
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

    private fun publish(path: Path, state: String) {
        if (status != state) {
            status = state
            context?.let { RuntimeEndpoint.changed(it) }
        }
        val previous = snapshot
        if (previous == path) return
        snapshot = path
        val handover = previous.token != path.token || previous.source != path.source
        if (handover) HaTailscaleRuntime.current()?.physicalNetworkChanged()
        else if (path.pins.any { it !in previous.pins }) HaTailscaleRuntime.current()?.pinsChanged()
        if (handover || (previous.pins.isNotEmpty() && path.pins.isEmpty())) onChange?.invoke()
    }

    private fun observe(binder: IBinder) {
        if (helper === binder) return
        val recipient = IBinder.DeathRecipient {
            worker.execute {
                if (helper !== binder) return@execute
                helper = null
                callback = null
                publish(Path(), "pending")
                if (selected || pending.isNotEmpty()) refresh()
            }
        }
        binder.linkToDeath(recipient, 0)
        death?.let { old -> helper?.takeIf { it.isBinderAlive }?.unlinkToDeath(old, 0) }
        helper = binder
        death = recipient
        callback = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != 1 || getCallingUid() != 2000) return false
                data.enforceInterface(Apn3Manager.CALLBACK)
                val value = data.readString() ?: return false
                worker.execute {
                    if (helper === binder) try {
                        val response = JSONObject(value)
                        val next = Path.parse(response)
                        if (selected || next.token.isEmpty()) publish(next, response.getString("status"))
                    } catch (error: Exception) { Log.e("CollectorApn3", "state", error) }
                }
                return true
            }
        }
    }

    private var retry: java.util.concurrent.ScheduledFuture<*>? = null
    @Suppress("DEPRECATION")
    private fun refresh() {
        retry?.cancel(false)
        if (!selected) publish(Path(pins = snapshot.pins), "pending")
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
            Log.e("CollectorApn3", "configure", error)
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
