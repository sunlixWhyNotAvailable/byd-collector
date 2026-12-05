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
    private var task: Future<*>? = null
    @Volatile private var connection: HttpURLConnection? = null

    fun reconcile(token: Any, processPending: () -> CompletableFuture<Unit>) = synchronized(lock) {
        val enabled = settings.isTelegramEnabled() && settings.isTelegramCommandsEnabled() && !settings.isUserShutdownRequested()
        val next = "$enabled:${settings.telegramChatId()}:${settings.telegramCommandCredentialRevision()}"
        if (owner === token && fingerprint == next && task?.isDone == false) return@synchronized
        generation++
        cancelConnection()
        task?.cancel(true)
        owner = token
        fingerprint = next
        if (!enabled) { settings.setTelegramCommandStatus(null); return@synchronized }
        val current = generation
        task = executor.submit { receive(current, processPending) }
    }

    fun detach(token: Any) = synchronized(lock) {
        if (owner !== token) return@synchronized
        generation++
        owner = null
        fingerprint = null
        cancelConnection()
        task?.cancel(true)
        task = null
    }

    fun close() = synchronized(lock) {
        generation++
        owner = null
        cancelConnection()
        task?.cancel(true)
        executor.shutdownNow()
        cancellation.shutdown()
    }

    private fun cancelConnection() {
        val previous = connection ?: return
        connection = null
        cancellation.execute { previous.disconnect() }
    }

    private fun current(expected: Long): Boolean = synchronized(lock) {
        generation == expected && owner != null && !Thread.currentThread().isInterrupted &&
            settings.isTelegramEnabled() && settings.isTelegramCommandsEnabled() && !settings.isUserShutdownRequested()
    }

    private fun receive(expected: Long, processPending: () -> CompletableFuture<Unit>) {
        var failures = 0
        var username: String? = null
        while (current(expected)) {
            try {
                val token = settings.telegramBotToken()
                require(Regex("[0-9]+:[A-Za-z0-9_-]+").matches(token)) { "Telegram bot token is missing or invalid" }
                val chat = settings.telegramChatId()
                require(chat.toLongOrNull()?.let { it > 0 } == true) { "Bot commands require a numeric private Chat ID" }
                val store = checkNotNull((context.applicationContext as BydCollectorApplication).telegramStoreOrNull()) {
                    "Telegram command storage is unavailable"
                }
                val scope = TelegramCommands.scope(token, chat)
                val bot = TelegramCommands.botScope(token)
                val since = store.commands.registerScope(scope, maxOf(settings.telegramCommandCredentialsAt(),
                    TelegramCommandActivation.firstStart(settings.telegramCommandPeriods())))
                if (username == null) {
                    store.commands.unblockLocalGates(scope)
                    val webhook = request(expected, token, "getWebhookInfo", "").getJSONObject("result")
                    check(webhook.optString("url").isBlank()) { "Telegram commands cannot receive while this bot has a webhook" }
                    username = request(expected, token, "getMe", "").getJSONObject("result").getString("username")
                }
                try { if (store.commands.pending(scope) != null) processPending().get(5, TimeUnit.SECONDS) } catch (_: TimeoutException) {
                    // The single owner job retains its own completion; never submit a second copy.
                }
                if (!current(expected)) return
                settings.setTelegramCommandStatus("receiving")
                val offset = store.commands.offset(bot)
                val response = request(expected, token, "getUpdates",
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
                store.commands.accept(bot, next, accepted) { commit ->
                    synchronized(lock) {
                        if (!current(expected)) throw InterruptedException("Telegram command owner changed before commit")
                        commit()
                    }
                }
                failures = 0
            } catch (error: Exception) {
                if (error is InterruptedException || !current(expected)) return
                failures++
                val original = error.diagnosticDetail("stage=telegram_command_receive")
                val privateInputRedacted = Regex("(org\\.json\\.JSONException:)[\\s\\S]*?(?=\\n\\s+at |\\n(?:Caused by:|\\s*Suppressed:)|$)")
                    .replace(original) { it.groupValues[1] + " [JSON response input redacted]" }
                val safe = DiagnosticShareSanitizer().sanitizeText(privateInputRedacted)
                val delay = (error as? TelegramReceiveFailure)?.retryAfterMs
                    ?.coerceAtLeast(TelegramRetryPolicy().delayForFailure(failures))
                    ?: TelegramRetryPolicy().delayForFailure(failures)
                synchronized(lock) {
                    if (!current(expected)) return
                    settings.setTelegramCommandStatus(if (safe.length <= 2048) safe else safe.take(2000) + " [TRUNCATED; limit=2048 chars]")
                }
                try {
                    (context.applicationContext as BydCollectorApplication).operationalEventJournal.append(
                        java.time.Instant.now().toString(), android.os.SystemClock.elapsedRealtime(),
                        "telegram_commands", "receive_error", safe)
                } catch (logging: Exception) {
                    error.addSuppressed(logging)
                    android.util.Log.e("TelegramCommands", safe, logging)
                }
                try { Thread.sleep(delay) } catch (_: InterruptedException) { return }
            }
        }
    }

    private fun request(expected: Long, token: String, method: String, body: String): JSONObject {
        val http = URL("https://api.telegram.org/bot$token/$method").openConnection() as HttpURLConnection
        synchronized(lock) {
            check(current(expected)) { "Telegram command receiver was cancelled" }
            connection = http
        }
        try {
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
            check(!text.truncated) { "Telegram $method response exceeds 1048576 characters [TRUNCATED]" }
            val json = JSONObject(text.text)
            if (code !in 200..299 || !json.optBoolean("ok")) throw TelegramReceiveFailure(
                "Telegram $method HTTP=$code API=${json.optInt("error_code")} ${json.optString("description")}",
                json.optJSONObject("parameters")?.optLong("retry_after")?.times(1000))
            return json
        } finally {
            synchronized(lock) { if (connection === http) connection = null }
            http.disconnect()
        }
    }
}

private class TelegramReceiveFailure(message: String, val retryAfterMs: Long?) : IOException(message)
