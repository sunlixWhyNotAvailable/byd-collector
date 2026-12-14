package com.bydcollector.collector.telegram

import android.content.Context
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.data.local.TelegramCommandRequest
import com.bydcollector.collector.diagnostics.DiagnosticShareSanitizer
import com.bydcollector.collector.service.CollectorSettings
import com.bydcollector.collector.util.diagnosticDetail
import com.bydcollector.collector.util.readBoundedUtf8
import com.bydcollector.collector.util.namedSingleThreadExecutor
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** APP identity owns Keystore, private SQLite and receiving; HTTP sending retains its existing helper owner. */
internal class TelegramCommandRuntime(private val context: Context) {
    private val settings = CollectorSettings(context)
    private val executor = namedSingleThreadExecutor("byd-telegram-receive")
    private val cancellation = namedSingleThreadExecutor("byd-telegram-receive-cancel")
    private val lock = Any()
    private var owner: Any? = null
    private var fingerprint: String? = null
    private var generation = 0L
    private var credentialRevision = -1L
    private var pausedForConfiguration = false
    private var task: Future<*>? = null
    private var retryWait: TelegramReceiveRetryWait? = null
    private var connection: ReceiveConnection? = null

    private class ReceiveConnection(val disconnect: () -> Unit, val networkRevision: Long) {
        @Volatile var cancelledForNetworkRecovery = false
    }

    fun reconcile(token: Any, processPending: () -> CompletableFuture<Unit>) = synchronized(lock) {
        val enabled = settings.isTelegramEnabled() && settings.isTelegramCommandsEnabled() && !settings.isUserShutdownRequested()
        val next = "$enabled:${settings.telegramChatId()}:${settings.telegramCommandCredentialRevision()}"
        if (owner === token && fingerprint == next && (task?.isDone == false || pausedForConfiguration)) return@synchronized
        generation++
        retryWait?.stop()
        retryWait = null
        cancelConnection()
        task?.cancel(true)
        owner = token
        fingerprint = next
        pausedForConfiguration = false
        credentialRevision = settings.telegramCommandCredentialRevision()
        if (!enabled || settings.telegramChatId().isBlank() || !settings.isTelegramBotTokenSet()) {
            pausedForConfiguration = true
            settings.setTelegramCommandStatus(null)
            return@synchronized
        }
        if (settings.telegramChatId().toLongOrNull()?.let { it > 0 } != true) {
            pausedForConfiguration = true
            settings.setTelegramCommandStatus("private_chat_required")
            return@synchronized
        }
        val current = generation
        val revision = credentialRevision
        val wait = TelegramReceiveRetryWait().also { retryWait = it }
        task = executor.submit { receive(current, revision, wait, processPending) }
    }

    /** Called under the APP credential lock before any part of the active pair changes. */
    fun credentialsChanging() = synchronized(lock) {
        generation++
        fingerprint = null
        pausedForConfiguration = false
        retryWait?.stop()
        retryWait = null
        cancelConnection()
        task?.cancel(true)
        task = null
        settings.setTelegramCommandStatus(null)
    }

    /** The existing service network observer supplies coalesced edges for this owner only. */
    fun networkRecovered(token: Any, revision: Long) = synchronized(lock) {
        if (owner !== token || task?.isDone != false || !current(generation)) return@synchronized
        val wait = retryWait ?: return@synchronized
        if (!wait.networkRecovered(revision)) return@synchronized
        connection?.takeIf { it.networkRevision < revision }?.let {
            it.cancelledForNetworkRecovery = true
            cancelConnection()
        }
    }

    fun detach(token: Any) = synchronized(lock) {
        if (owner !== token) return@synchronized
        generation++
        retryWait?.stop()
        retryWait = null
        owner = null
        fingerprint = null
        cancelConnection()
        task?.cancel(true)
        task = null
    }

    fun close() = synchronized(lock) {
        generation++
        retryWait?.stop()
        retryWait = null
        owner = null
        cancelConnection()
        task?.cancel(true)
        executor.shutdownNow()
        cancellation.shutdown()
    }

    private fun cancelConnection() {
        val previous = connection ?: return
        connection = null
        cancellation.execute {
            try { previous.disconnect() }
            catch (error: RuntimeException) {
                val safe = DiagnosticShareSanitizer().sanitizeText(error.diagnosticDetail(
                    "stage=telegram_receive_disconnect request_revision=${previous.networkRevision}" +
                        " recovery_cancelled=${previous.cancelledForNetworkRecovery}"))
                try {
                    (context.applicationContext as BydCollectorApplication).operationalEventJournal.append(
                        java.time.Instant.now().toString(), android.os.SystemClock.elapsedRealtime(),
                        "telegram_commands", "receive_disconnect_error", safe)
                } catch (logging: Exception) {
                    error.addSuppressed(logging)
                    android.util.Log.e("TelegramCommands", safe, logging)
                }
            }
        }
    }

    private fun current(expected: Long): Boolean = synchronized(lock) {
        generation == expected && owner != null && !Thread.currentThread().isInterrupted &&
            credentialRevision == settings.telegramCommandCredentialRevision() &&
            settings.isTelegramEnabled() && settings.isTelegramCommandsEnabled() && !settings.isUserShutdownRequested()
    }

    private fun receive(expected: Long, revision: Long, wait: TelegramReceiveRetryWait, processPending: () -> CompletableFuture<Unit>) {
        var failures = 0
        var username: String? = null
        while (current(expected)) {
            try {
                val credentials = TelegramCredentials.snapshot(settings)
                if (!current(expected) || credentials.revision != revision) return
                val token = credentials.token
                val chat = credentials.chatId
                if (!TelegramCredentials.tokenValid(token)) {
                    synchronized(lock) {
                        if (current(expected)) {
                            pausedForConfiguration = true
                            settings.setTelegramCommandStatus(if (token.isBlank()) null else "invalid_token")
                        }
                    }
                    return
                }
                val store = checkNotNull((context.applicationContext as BydCollectorApplication).telegramStoreOrNull()) {
                    "Telegram command storage is unavailable"
                }
                val scope = TelegramCommands.scope(token, chat)
                val bot = TelegramCommands.botScope(token)
                val since = store.commands.registerScope(scope, maxOf(settings.telegramCommandCredentialsAt(),
                    TelegramCommandActivation.firstStart(settings.telegramCommandPeriods())))
                if (username == null) {
                    store.commands.unblockLocalGates(scope)
                    val webhook = request(expected, wait, token, "getWebhookInfo", "").getJSONObject("result")
                    check(webhook.optString("url").isBlank()) { "Telegram commands cannot receive while this bot has a webhook" }
                    username = request(expected, wait, token, "getMe", "").getJSONObject("result").getString("username")
                }
                try { if (store.commands.pending(scope) != null) processPending().get(5, TimeUnit.SECONDS) } catch (_: TimeoutException) {
                    // The single owner job retains its own completion; never submit a second copy.
                }
                if (!current(expected)) return
                synchronized(lock) { if (!current(expected)) return else settings.setTelegramCommandStatus("receiving") }
                val offset = store.commands.offset(bot)
                val response = request(expected, wait, token, "getUpdates",
                    "offset=$offset&limit=50&timeout=25&allowed_updates=%5B%22message%22%5D")
                if (!current(expected)) return
                val updates = response.getJSONArray("result")
                var next = offset
                val commands = settings.telegramCommandConfig()
                val periods = settings.telegramCommandPeriods()
                val accepted = buildList {
                    for (i in 0 until updates.length()) {
                        val update = updates.getJSONObject(i)
                        val id = update.getLong("update_id")
                        require(id >= 0 && id < Long.MAX_VALUE) { "Invalid Telegram update ID" }
                        next = maxOf(next, id + 1)
                        if (id < offset) continue
                        val command = TelegramCommands.authorizedCommand(update, chat, checkNotNull(username), commands) ?: continue
                        val at = Math.multiplyExact(update.getJSONObject("message").getLong("date"), 1000)
                        if (at < since || !TelegramCommandActivation.allowed(periods, at)) continue
                        add(TelegramCommandRequest(scope, id, command, at, commands.getValue(command).template, null))
                    }
                }
                if (!TelegramCredentials.commitIfCurrent(settings, revision) {
                    store.commands.accept(bot, next, accepted) { commit ->
                        synchronized(lock) {
                            if (!current(expected)) throw InterruptedException("Telegram command owner changed before commit")
                            commit()
                        }
                    }
                }) return
                failures = 0
            } catch (error: Exception) {
                if (error is InterruptedException || !current(expected)) return
                failures++
                val transport = error as? TelegramReceiveTransportFailure
                val failure = transport?.original ?: error
                val original = failure.diagnosticDetail("stage=telegram_command_receive" +
                    (transport?.let { " request_revision=${it.networkRevision} recovery_cancelled=${it.cancelledForNetworkRecovery}" } ?: ""))
                val privateInputRedacted = Regex("(org\\.json\\.JSONException:)[\\s\\S]*?(?=\\n\\s+at |\\n(?:Caused by:|\\s*Suppressed:)|$)")
                    .replace(original) { it.groupValues[1] + " [JSON response input redacted]" }
                val safe = DiagnosticShareSanitizer().sanitizeText(privateInputRedacted)
                val delay = (failure as? TelegramReceiveFailure)?.retryAfterMs
                    ?.coerceAtLeast(TelegramRetryPolicy().delayForFailure(failures))
                    ?: TelegramRetryPolicy().delayForFailure(failures)
                synchronized(lock) {
                    if (!current(expected)) return
                    settings.setTelegramCommandStatus(when {
                        failure is TelegramReceiveFailure -> "http:${failure.httpCode}"
                        failure is com.bydcollector.collector.security.SecretAccessException -> "storage_error"
                        transport != null -> "network_error"
                        failure.message == "Telegram commands cannot receive while this bot has a webhook" -> "webhook_active"
                        else -> "receive_error"
                    })
                }
                try {
                    (context.applicationContext as BydCollectorApplication).operationalEventJournal.append(
                        java.time.Instant.now().toString(), android.os.SystemClock.elapsedRealtime(),
                        "telegram_commands", "receive_error", safe)
                } catch (logging: Exception) {
                    failure.addSuppressed(logging)
                    android.util.Log.e("TelegramCommands", safe, logging)
                }
                try {
                    if (wait.await(transport?.networkRevision ?: wait.revision(), delay, transport != null) && current(expected)) {
                        try {
                            (context.applicationContext as BydCollectorApplication).operationalEventJournal.append(
                                java.time.Instant.now().toString(), android.os.SystemClock.elapsedRealtime(),
                                "telegram_commands", "receive_network_wake",
                                "request_revision=${transport?.networkRevision} network_revision=${wait.revision()} action=retry")
                        } catch (logging: Exception) {
                            android.util.Log.e("TelegramCommands", "Receiver network-wake diagnostic failed", logging)
                        }
                    }
                } catch (_: InterruptedException) { return }
            }
        }
    }

    private fun request(expected: Long, wait: TelegramReceiveRetryWait, token: String, method: String, body: String): JSONObject {
        val url = URL("https://api.telegram.org/bot$token/$method")
        val apn = com.bydcollector.collector.apn3.Apn3Telegram.open()
        val http = if (apn == null) url.openConnection() as HttpURLConnection else null
        val active = synchronized(lock) {
            check(current(expected)) { "Telegram command receiver was cancelled" }
            ReceiveConnection({ if (apn != null) apn.cancel() else http?.disconnect() }, wait.revision()).also { connection = it }
        }
        var originalFailure: Throwable? = null
        try {
            val (code, text) = if (apn != null) {
                apn.post(url, body.toByteArray(Charsets.UTF_8), 10_000, 40_000, 1_048_576)
            } else {
                checkNotNull(http)
                http.connectTimeout = 10_000
                http.readTimeout = 40_000
                http.instanceFollowRedirects = false
                http.requestMethod = "POST"
                http.doOutput = true
                http.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
                http.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = http.responseCode
                val stream = if (code in 200..299) http.inputStream else http.errorStream
                val text = checkNotNull(stream) { "Telegram $method returned HTTP $code without a response" }
                    .use { checkNotNull(readBoundedUtf8(it, 1_048_576)) }
                code to text
            }
            check(!text.truncated) { "Telegram $method response exceeds 1048576 characters [TRUNCATED]" }
            val json = JSONObject(text.text)
            if (code !in 200..299 || !json.optBoolean("ok")) throw TelegramReceiveFailure(
                "Telegram $method HTTP=$code API=${json.optInt("error_code")} ${json.optString("description")}",
                json.optJSONObject("parameters")?.optLong("retry_after")?.times(1000), code)
            return json
        } catch (error: Throwable) {
            originalFailure = error
            if (error is IOException && error !is TelegramReceiveFailure) throw TelegramReceiveTransportFailure(
                error, active.networkRevision, active.cancelledForNetworkRecovery)
            throw error
        } finally {
            synchronized(lock) { if (connection === active) connection = null }
            try { http?.disconnect() }
            catch (cleanup: RuntimeException) {
                if (originalFailure != null) originalFailure.addSuppressed(cleanup) else throw cleanup
            }
        }
    }
}

private class TelegramReceiveFailure(message: String, val retryAfterMs: Long?, val httpCode: Int) : IOException(message)

private class TelegramReceiveTransportFailure(
    val original: IOException,
    val networkRevision: Long,
    val cancelledForNetworkRecovery: Boolean
) : IOException(original.message, original)
