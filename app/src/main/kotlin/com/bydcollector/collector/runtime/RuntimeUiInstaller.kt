package com.bydcollector.collector.runtime

import android.content.pm.PackageManager
import com.bydcollector.collector.BuildConfig
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.adb.AdbLocalClient
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.util.diagnosticDetail
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture
import java.util.zip.ZipFile

internal class ClientAdbUnavailable(category: String, message: String) : IllegalStateException("$category: $message") {
    val requiresGrant = category == "adb_authorization_required"
}

/** APP owns one attempt, including its failure, across receiver and launcher lifetimes. */
internal object RuntimeUiInstaller {
    class Attempt {
        val repairRequired = CompletableFuture<Unit>()
        val finished = CompletableFuture<Unit>()
    }

    private var active: Attempt? = null
    private var verifiedClient: Pair<String, Long>? = null

    @Synchronized
    fun ensureClient(app: BydCollectorApplication): Attempt {
        check(!BuildConfig.RUNTIME_CLIENT)
        active?.takeUnless { it.finished.isDone }?.let { return it }
        val attempt = Attempt()
        active = attempt
        Thread({
            try {
                verifyOrInstall(app, attempt)
                attempt.finished.complete(Unit)
            } catch (error: Throwable) {
                try {
                    app.recordUpdateEvent("startup_access_client_install_failed", error.diagnosticDetail())
                } finally {
                    attempt.finished.completeExceptionally(error)
                }
            } finally {
                synchronized(this) { if (active === attempt) active = null }
            }
        }, "collector-client-bootstrap").start()
        return attempt
    }

    private fun verifyOrInstall(app: BydCollectorApplication, attempt: Attempt) = with(app) {
        val pm = packageManager
        fun installedIdentity(): Pair<String, Long>? {
            val info = try {
                pm.getPackageInfo(RuntimeEndpoint.UI_PACKAGE, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return null
            }
            val client = requireNotNull(info.applicationInfo)
            check(client.uid != applicationInfo.uid) { "Collector UI must have a separate UID" }
            check(pm.checkSignatures(packageName, RuntimeEndpoint.UI_PACKAGE) == PackageManager.SIGNATURE_MATCH) {
                "Collector UI signature mismatch"
            }
            return client.sourceDir to info.lastUpdateTime
        }
        // Installed APK paths are immutable; a replacement invalidates this process-local proof.
        val installed = installedIdentity()
        if (installed != null && installed == verifiedClient) return
        val expected = assets.open("collector-ui.apk").use(::sha256)
        fun matches(identity: Pair<String, Long>?): Boolean {
            if (identity == null || File(identity.first).inputStream().use(::sha256) != expected) return false
            verifiedClient = identity
            return true
        }
        if (matches(installed)) return
        attempt.repairRequired.complete(Unit)
        val client = AdbLocalClient(File(filesDir, "adb_keys"))
        try {
            install(app, client, expected)
            check(matches(installedIdentity())) { "Installed UI missing or digest mismatch" }
        } finally {
            if (CollectorSettings(app).isUserShutdownRequested()) {
                runCatching { client.closeLastOwnedSession() }.onFailure {
                    app.recordUpdateEvent("client_install_cleanup_failed", it.diagnosticDetail())
                }
            }
        }
    }

    private fun install(app: BydCollectorApplication, client: AdbLocalClient, expected: String) {
        val authorization = client.checkAuthorizationReadOnly()
        if (authorization.category.startsWith("adb_key_")) {
            app.recordUpdateEvent(
                "client_install_adb_key_failed", authorization.detail
            )
        }
        if (authorization.category != "adb_authorization_connected") {
            throw ClientAdbUnavailable(authorization.category, "${authorization.message} ${authorization.detail.orEmpty()}")
        }
        val apk = app.applicationInfo.sourceDir
        val quote = { value: String -> "'" + value.replace("'", "'\\''") + "'" }
        val result = client.execShell("CLASSPATH=${quote(apk)} app_process / ${RuntimeUiInstallerMain::class.java.name} ${quote(apk)} $expected",
            timeoutMs = 120_000, allowAuthorizationPrompt = false)
        result.output.lineSequence().firstOrNull { it.startsWith("UI_INSTALL_CLEANUP_ERROR:") }?.let {
            app.recordUpdateEvent("client_install_cleanup_failed", it)
        }
        check(result.ok && result.output.contains("COLLECTOR_UI_INSTALLED")) {
            "UI installation failed: ${result.error.orEmpty()} ${result.output}"
        }
    }
}

/** Shell UID extracts only our embedded, digest-checked APK; no private app data is exposed. */
object RuntimeUiInstallerMain {
    @JvmStatic fun main(args: Array<String>) {
        try {
            require(args.size == 2 && args[1].matches(Regex("[a-f0-9]{64}")))
            val target = File("/data/local/tmp/bydcollector-ui-${args[1]}.apk")
            try {
                ZipFile(args[0]).use { zip ->
                    val entry = requireNotNull(zip.getEntry("assets/collector-ui.apk"))
                    require(entry.size in 1..200_000_000)
                    zip.getInputStream(entry).use { input -> target.outputStream().use { input.copyTo(it) } }
                }
                check(target.inputStream().use(::sha256) == args[1]) { "Embedded UI digest mismatch" }
                val process = ProcessBuilder("/system/bin/pm", "install", "-r", target.absolutePath).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                val exit = process.waitFor()
                check(exit == 0 && output.trim() == "Success") { "pm install exit=$exit: $output" }
                println("COLLECTOR_UI_INSTALLED")
            } finally {
                if (target.exists() && !target.delete()) System.err.println("UI_INSTALL_CLEANUP_ERROR: $target")
            }
            kotlin.system.exitProcess(0)
        } catch (error: Exception) {
            System.err.println("UI_INSTALL_ERROR: ${error.stackTraceToString()}")
            kotlin.system.exitProcess(1)
        }
    }
}

private fun sha256(input: java.io.InputStream): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
