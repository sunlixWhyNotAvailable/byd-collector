package com.bydcollector.collector.ha.tailscale

import android.content.Context
import android.net.ConnectivityManager
import android.os.Process
import com.bydcollector.collector.BuildConfig
import org.json.JSONObject
import org.json.JSONArray
import com.bydcollector.collector.util.diagnosticDetail
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.UUID
import java.net.NetworkInterface

internal data class TailscaleNativeStatus(val id: String, val state: String, val loginUrl: String?, val error: String?,
    val requestId: String? = null, val profile: String? = null) {
    companion object {
        fun parse(value: JSONObject) = TailscaleNativeStatus(value.optString("id"), value.getString("state"),
            value.optString("loginUrl").takeIf(String::isNotBlank), value.optString("error").takeIf(String::isNotBlank),
            value.optString("requestId").takeIf(String::isNotBlank), value.optString("profile").takeIf(String::isNotBlank))
    }
}

internal class TailscaleTransportException(message: String, cause: Throwable? = null,
    val startingGeneration: String? = null) : IOException(message, cause)

internal object NativeTailscale {
    @Volatile var listener: ((TailscaleNativeStatus) -> Unit)? = null
    private lateinit var context: Context
    private var loaded = false
    @Synchronized fun load(owner: Context) {
        check(!BuildConfig.RUNTIME_CLIENT && Process.myUid() != 2000) { "Tailscale belongs to the application runtime UID" }
        context = owner.applicationContext
        if (!loaded) { System.loadLibrary("collector_tailscale"); loaded = true }
    }
    @Volatile var physicalSource: () -> String = { "" }
    @Volatile var preparePhysical: (String) -> Unit = {}
    @JvmStatic fun apnSource(): String = physicalSource()
    @JvmStatic fun apnRoute(address: String): String = try {
        preparePhysical(address)
        ""
    } catch (error: Exception) {
        val detail = error.diagnosticDetail("physical_route")
        android.util.Log.e("CollectorTailscale", detail)
        detail
    }
    @JvmStatic external fun call(operation: String, request: String): String
    // Android permits this API while denying Go's netlink interface enumeration.
    @JvmStatic fun interfaces(): String = try {
        val entries = JSONArray()
        val interfaces = NetworkInterface.getNetworkInterfaces()
        while (interfaces != null && interfaces.hasMoreElements()) {
            val network = interfaces.nextElement()
            val addresses = JSONArray()
            network.interfaceAddresses.forEach { address ->
                addresses.put("${address.address.hostAddress!!.substringBefore('%')}/${address.networkPrefixLength}")
            }
            var flags = 0
            if (network.isUp) flags = flags or 1
            if (network.interfaceAddresses.any { it.broadcast != null }) flags = flags or 2
            if (network.isLoopback) flags = flags or 4
            if (network.isPointToPoint) flags = flags or 8
            if (network.supportsMulticast()) flags = flags or 16
            entries.put(JSONObject().put("name", network.name).put("index", network.index)
                .put("mtu", network.mtu).put("flags", flags).put("addresses", addresses))
        }
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val route = interfacesForRoute(manager, entries)
        JSONObject().put("interfaces", entries).put("defaultInterface", route).toString()
    } catch (error: Throwable) { JSONObject().put("error", error.diagnosticDetail()).toString() }
    private fun interfacesForRoute(manager: ConnectivityManager, entries: JSONArray): String {
        val source = apnSource()
        if (source.isEmpty()) return manager.activeNetwork?.let(manager::getLinkProperties)?.interfaceName.orEmpty()
        for (i in 0 until entries.length()) {
            val item = entries.getJSONObject(i)
            val ips = item.getJSONArray("addresses")
            if ((0 until ips.length()).any { ips.getString(it).substringBefore('/') == source }) return item.getString("name")
        }
        return ""
    }
    @JvmStatic fun onEvent(json: String) {
        try { listener?.invoke(TailscaleNativeStatus.parse(JSONObject(json))) }
        catch (error: Throwable) { android.util.Log.e("CollectorTailscale", "Native event delivery failed", error) }
    }
}

/** Calls are owned/serialized by HaTailscaleRuntime; callbacks never execute UI work. */
internal class TailscaleNativeSession(private val context: Context, val id: String = UUID.randomUUID().toString()) : Closeable {
    private val physical = com.bydcollector.collector.apn3.Apn3Lease("ha")
    fun matchesNetwork() = physical.network.token == com.bydcollector.collector.apn3.Apn3Client.current().token

    fun start(): TailscaleNativeStatus {
        NativeTailscale.physicalSource = { physical.network.source }
        NativeTailscale.preparePhysical = physical::prepare
        NativeTailscale.load(context)
        val key = TailscaleStateKey.readOrCreate(context)
        val prefs = context.getSharedPreferences("ha_tailscale_identity", Context.MODE_PRIVATE)
        val name = prefs.getString("name", null) ?: ("byd-collector-" + UUID.randomUUID().toString().take(8)).also {
            check(prefs.edit().putString("name", it).commit()) { "Cannot persist Tailscale node name" }
        }
        try {
            return TailscaleNativeStatus.parse(request("start", JSONObject()
                .put("directory", File(context.noBackupFilesDir, "ha-tailscale").absolutePath)
                .put("name", name).put("key", Base64.getEncoder().encodeToString(key))))
        } finally { key.fill(0) }
    }
    fun status() = TailscaleNativeStatus.parse(request("status"))
    fun networkChanged() { request("network") }
    fun lease(host: String, port: Int, requestId: String?, profile: String?): TailscaleBridgeLease {
        val response = request("lease", JSONObject().put("host", host).put("port", port)
            .put("requestId", requestId).put("profile", profile).put("purpose", if (requestId != null) "influx" else "mqtt"))
        if (response.optString("state") != "ready") throw TailscaleTransportException("Tailscale is ${response.optString("state")}")
        return TailscaleBridgeLease(response.getInt("port"), response.getString("token")) { token ->
            request("release", JSONObject().put("token", token))
        }
    }
    private fun request(operation: String, arguments: JSONObject = JSONObject()): JSONObject {
        val result = JSONObject(NativeTailscale.call(operation, arguments.put("id", id).toString()))
        if (result.optString("state") == "error") throw TailscaleTransportException(result.getString("error"),
            startingGeneration = id.takeIf { result.optString("code") == "tailnet_starting" })
        return result
    }
    override fun close() {
        // Go tears down the owner before it reports individual socket close failures.
        try { request("close") } finally { physical.close() }
    }
}

internal class TailscaleBridgeLease(val port: Int, val token: String, private val release: (String) -> Unit) : Closeable {
    private var closed = false
    @Synchronized override fun close() { if (!closed) { release(token); closed = true } }
}
