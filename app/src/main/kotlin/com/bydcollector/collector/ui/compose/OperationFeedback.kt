package com.bydcollector.collector.ui.compose

import org.json.JSONObject
import com.bydcollector.collector.update.UpdateFailureStage

private fun feedback(ukrainian: Boolean, uk: String, en: String) = if (ukrainian) uk else en
private fun UiStrings.feedback(uk: String, en: String) = feedback(step == "Крок", uk, en)

internal fun telegramReceiveMessage(strings: UiStrings, status: String?): String? =
    telegramReceiveMessage(strings.step == "Крок", status)

internal fun telegramReceiveMessage(ukrainian: Boolean, status: String?): String? = when (status) {
    null, "receiving" -> null
    "invalid_token" -> feedback(ukrainian, "Неправильний формат Bot token.", "Invalid Bot token format.")
    "invalid_chat" -> feedback(ukrainian, "Неправильний формат Chat ID.", "Invalid Chat ID format.")
    "private_chat_required" -> feedback(ukrainian, "Команди бота потребують Chat ID приватного чату.",
        "Bot commands require a private Chat ID.")
    "network_error" -> feedback(ukrainian, "Не вдалося з’єднатися з Telegram. Повторимо автоматично.",
        "Could not connect to Telegram. Retrying automatically.")
    "storage_error" -> feedback(ukrainian, "Не вдалося прочитати збережені реквізити Telegram. Подробиці — у логах.",
        "Could not read the saved Telegram credentials. See the logs for details.")
    "webhook_active", "http:409" -> feedback(ukrainian, "Прийом команд заблокований іншим отримувачем або webhook бота.",
        "Bot command reception is blocked by another receiver or the bot webhook.")
    "http:401", "http:403" -> feedback(ukrainian, "Telegram відхилив доступ. Перевірте токен і права бота.",
        "Telegram denied access. Check the token and bot permissions.")
    "http:429" -> feedback(ukrainian, "Telegram обмежив частоту запитів. Очікуємо дозволеного повтору.",
        "Telegram rate-limited requests. Waiting before retrying.")
    else -> feedback(ukrainian, "Не вдалося прийняти команди бота. ", "Could not receive bot commands. ") +
        operationFailureDetail(ukrainian, status)
}

internal fun runtimeJobMessage(
    strings: UiStrings,
    kind: String,
    completed: Boolean,
    result: JSONObject = JSONObject(),
    error: String = "",
    updateStage: UpdateFailureStage = UpdateFailureStage.UNKNOWN
): String {
    if (!completed && kind == "updateDownload") return updateFailureMessage(strings, updateStage, error)
    if (!completed) return operationFailureMessage(strings, kind, error)
    return when (kind) {
        "logClear" -> if ((result.optJSONArray("warnings")?.length() ?: 0) == 0) strings.logsCleared
            else strings.logsPartiallyCleared
        "logStart" -> strings.feedback("Запис logcat почато", "Logcat recording started")
        "logStop" -> strings.feedback("Запис logcat зупинено", "Logcat recording stopped")
        "mqttTest", "influxTest" -> connectionTestMessage(strings,
            if (kind == "mqttTest") "MQTT" else "InfluxDB", result.optBoolean("ok"), result.optString("message"))
        "mqttCleanup" -> strings.haIdentity.mqttCleanupSuccess
        else -> strings.feedback("Операцію виконано", "Operation completed")
    }
}

internal fun updateFailureMessage(strings: UiStrings, stage: UpdateFailureStage, detail: String): String {
    val title = when (stage) {
        UpdateFailureStage.CHECK -> strings.updateError
        UpdateFailureStage.DOWNLOAD -> strings.feedback("Помилка завантаження оновлення", "Update download error")
        UpdateFailureStage.VERIFICATION -> strings.feedback("Помилка перевірки файлу оновлення", "Update file verification error")
        UpdateFailureStage.INSTALLATION -> strings.feedback("Помилка встановлення оновлення", "Update installation error")
        UpdateFailureStage.UNKNOWN -> strings.feedback("Помилка оновлення", "Update error")
    }
    val explanation = when (stage) {
        UpdateFailureStage.VERIFICATION -> strings.updateVerificationFailed
        UpdateFailureStage.INSTALLATION -> strings.updateInstallFailed
        UpdateFailureStage.CHECK, UpdateFailureStage.DOWNLOAD -> operationFailureDetail(strings, detail)
        UpdateFailureStage.UNKNOWN -> strings.updateGenericError
    }
    return "$title: $explanation"
}

internal fun operationFailureMessage(strings: UiStrings, kind: String, detail: String): String {
    val title = when (kind) {
        "logStart" -> strings.feedback("Не вдалося почати запис logcat", "Could not start logcat recording")
        "logStop" -> strings.feedback("Не вдалося зупинити запис logcat", "Could not stop logcat recording")
        "logClear" -> strings.logsClearFailed
        "logShare" -> strings.logsShareFailed
        "archiveShare" -> strings.archiveShareFailed
        "updateDownload" -> strings.updateDownloadFailed
        "updateDismiss" -> strings.feedback("Не вдалося зберегти закриття вікна оновлення", "Could not save the update dialog dismissal")
        "mqttCleanup" -> strings.haIdentity.mqttCleanupFailed
        "mqttTest" -> strings.feedback("MQTT: перевірка з’єднання невдала", "MQTT: connection test failed")
        "influxTest" -> strings.feedback("InfluxDB: перевірка з’єднання невдала", "InfluxDB: connection test failed")
        "mqttStart" -> strings.feedback("Не вдалося запустити MQTT", "Could not start MQTT")
        "mqttStop" -> strings.feedback("Не вдалося зупинити MQTT", "Could not stop MQTT")
        "influxStart" -> strings.feedback("Не вдалося запустити InfluxDB", "Could not start InfluxDB")
        "influxStop" -> strings.feedback("Не вдалося зупинити InfluxDB", "Could not stop InfluxDB")
        "mqttSave" -> strings.feedback("Не вдалося зберегти налаштування MQTT", "Could not save MQTT settings")
        "tailscaleBrowser" -> strings.feedback("Не вдалося відкрити сторінку входу Tailscale", "Could not open the Tailscale sign-in page")
        "access" -> strings.feedback("Не вдалося перевірити дозволи", "Could not check permissions")
        else -> strings.feedback("Не вдалося виконати операцію", "Could not complete the operation")
    }
    return "$title\n${operationFailureDetail(strings, detail)}"
}

internal fun archivePreflightWarning(strings: UiStrings): String = strings.feedback(
    "Не вдалося перевірити базу та черги. Їхній стан невідомий; архівація може залишити ненадіслані дані лише в архіві. Подробиці — у логах.",
    "Could not check the database and queues. Their state is unknown; archiving may leave unsent data only in the archive. See the logs for details."
)

internal fun archiveCompletionWarning(strings: UiStrings, warning: String): String {
    val text = warning.lowercase()
    val summary = strings.feedback("Архівацію завершено з попередженнями. Подробиці — у логах.",
        "Archiving completed with warnings. See the logs for details.")
    return if ("pending energy transfer could not be verified" in text) summary + "\n" + strings.feedback(
        "Перенесення відкладених енергетичних записів не підтверджено. Вихідні файли збережено в архіві.",
        "Pending energy records could not be confirmed as transferred. The source files are preserved in the archive.")
    else if ("archive verification could not be scheduled" in text) summary + "\n" + strings.feedback(
        "Сирий архів збережено, але його перевірку та пакування не запущено.",
        "The raw archive is preserved, but its verification and compression could not be started.")
    else summary
}

internal fun connectionTestMessage(strings: UiStrings, channel: String, ok: Boolean, detail: String): String {
    val code = httpStatusCode.find(detail)?.groupValues?.get(1)?.let { " (HTTP $it)" }.orEmpty()
    val result = if (ok) strings.feedback("з’єднання успішне", "connection successful")
        else strings.feedback("перевірка з’єднання невдала", "connection test failed")
    return "$channel: $result$code" + if (ok) "" else "\n${operationFailureDetail(strings, detail)}"
}

private val httpStatusCode = Regex("\\bhttp[ :]+([1-5][0-9]{2})\\b", RegexOption.IGNORE_CASE)

// Raw errors remain in the job/operation journal; UI copy never echoes backend payloads.
internal fun operationFailureDetail(strings: UiStrings, detail: String): String =
    operationFailureDetail(strings.step == "Крок", detail)

internal fun operationFailureDetail(ukrainian: Boolean, detail: String): String {
    val text = detail.lowercase()
    val httpCode = httpStatusCode.find(detail)?.groupValues?.get(1)
    return when {
        "mqtt_cleanup_pending" in text || "retained discovery cleanup is pending" in text ->
            feedback(ukrainian, "Для цього Device ID залишилось незавершене очищення. Виберіть попередній або інший ID без такого очищення, завершіть очищення, потім поверніться до потрібного ID.",
                "Cleanup is pending for this Device ID. Select the previous or another ID without pending cleanup, finish cleanup, then return to the desired ID.")
        "insufficient free space" in text || "no space left" in text || "free-space reserve" in text ->
            feedback(ukrainian, "Недостатньо вільного місця. Звільніть місце та повторіть.",
                "Not enough free space. Free up space and retry.")
        "unauthorized" in text && "adb" in text || "adb_not_authorized" in text ->
            feedback(ukrainian, "Надайте доступ ADB та повторіть.", "Grant ADB access and retry.")
        httpCode == "401" || httpCode == "403" || "not authorized" in text || "bad user name or password" in text ->
            feedback(ukrainian, "Перевірте облікові дані та права доступу.", "Check credentials and access permissions.")
        "permission denied" in text || "securityexception" in text ->
            feedback(ukrainian, "Недостатньо прав доступу. Перевірте дозволи застосунку.",
                "Access denied. Check the app permissions.")
        "invalid or stale archive selection" in text ->
            feedback(ukrainian, "Оновіть список архівів і виберіть файли знову.", "Refresh the archive list and select the files again.")
        "already running" in text || "already active" in text || "maintenance is active" in text ->
            feedback(ukrainian, "Інша операція ще виконується. Дочекайтеся її завершення.",
                "Another operation is still running. Wait for it to finish.")
        "timeout" in text || "timed out" in text || "failed to connect" in text || "connection refused" in text ||
            "unknownhost" in text || "unable to resolve host" in text || "no address associated" in text ||
            "network is unreachable" in text || "connection lost" in text ->
            feedback(ukrainian, "Перевірте з’єднання, адресу сервера та VPN, якщо він потрібний, і повторіть.",
                "Check the connection, server address and VPN if required, then retry.")
        "not configured" in text || "host is blank" in text || "invalid port" in text ->
            feedback(ukrainian, "Перевірте налаштування з’єднання.", "Check connection settings.")
        else -> feedback(ukrainian, "Подробиці — у логах. Повторіть після усунення помилки.",
            "See the logs for details. Retry after resolving the error.")
    }
}
