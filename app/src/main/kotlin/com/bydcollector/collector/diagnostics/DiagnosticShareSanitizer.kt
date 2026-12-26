package com.bydcollector.collector.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Locale

private val ACCESSIBILITY_COMPONENT = Regex("""(?<![\w./])[a-zA-Z][\w.]*/[\p{L}\p{N}_.$]+""")

internal fun redactAccessibilityComponents(text: String): String =
    ACCESSIBILITY_COMPONENT.replace(text, "[redacted]")

/**
 * Output-only privacy policy for the text copied into a diagnostic share.
 * The identity aliases live only for this instance (one share bundle).
 */
internal class DiagnosticShareSanitizer {
    private enum class IdentityKind(val label: String) {
        VIN("VIN"),
        CHAT_ID("CHAT_ID"),
        ACCOUNT_ID("ACCOUNT_ID")
    }

    private data class KeyClassification(
        val sensitive: Boolean,
        val identity: IdentityKind?,
        val coordinate: Boolean
    )

    private val aliases = IdentityKind.entries.associateWith { LinkedHashMap<String, String>() }
    private val keyClassifications = object : LinkedHashMap<String, KeyClassification>(KEY_CACHE_LIMIT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, KeyClassification>?): Boolean =
            size > KEY_CACHE_LIMIT
    }
    private val textCache = object : LinkedHashMap<String, String>(TEXT_CACHE_LIMIT, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > TEXT_CACHE_LIMIT
    }

    fun sanitizeText(text: String): String {
        // Unlabelled numbers/IDs remain diagnostic data, not guessed identities.
        if (':' !in text && '=' !in text && '-' !in text &&
            !text.contains("vin", ignoreCase = true) && !text.contains("imei", ignoreCase = true) &&
            !text.contains("imsi", ignoreCase = true) && !text.contains("iccid", ignoreCase = true) &&
            !text.contains("Location[", ignoreCase = true) && "enabled_accessibility_services" !in text) return text
        if (text.length <= TEXT_CACHE_MAX_CHARS) textCache[text]?.let { return it }
        // Gates contain necessary literals only; the regex still decides every match.
        var sanitized = if (text.contains("cookie", ignoreCase = true)) replaceCookieHeaders(text) else text
        // Older grant records include the shared list twice, even when the command succeeded.
        if ("enabled_accessibility_services" in sanitized) {
            val start = sanitized.indexOf("command=if [ \"\$(settings get secure enabled_accessibility_services)")
            if (start >= 0) {
                val end = sanitized.indexOf("; fi", start)
                sanitized = sanitized.take(start) + "command=accessibility_service" +
                    if (end < 0) " [truncated]" else sanitized.substring(end + 4)
            }
            sanitized = redactAccessibilityComponents(sanitized)
        }
        if ("CollectorAccessibilityService=denied, unrecognized list: " in sanitized) {
            sanitized = sanitized.substringBefore("=denied, unrecognized list: ") + "=denied, unrecognized list"
        }
        if (sanitized.contains("authorization", ignoreCase = true)) sanitized = replaceAuthHeaders(sanitized)
        // Android Wi-Fi dumps allow an unquoted SSID containing spaces. Match
        // only named properties, ending at the next property or record boundary.
        if (sanitized.contains("ssid", ignoreCase = true)) sanitized = WIFI_PROPERTY_PATTERN.replace(sanitized) { match ->
            match.groups["prefix"]!!.value + replaceMaskedToken(match.groups["value"]!!.value, REDACTED)
        }
        if (sanitized.contains("vin", ignoreCase = true)) sanitized = VIN_RESULT_PATTERN.replace(sanitized) { match ->
            match.groups["prefix"]!!.value + replaceMaskedToken(match.groups["value"]!!.value,
                alias(IdentityKind.VIN, match.groups["value"]!!.value))
        }
        if (sanitized.contains("imei", ignoreCase = true) || sanitized.contains("imsi", ignoreCase = true) ||
            sanitized.contains("iccid", ignoreCase = true)) sanitized = RADIO_ID_PATTERN.replace(sanitized) { match ->
            match.groups["prefix"]!!.value + REDACTED
        }
        if (':' in sanitized || '-' in sanitized) sanitized = MAC_PATTERN.replace(sanitized, REDACTED)
        if (':' in sanitized || '=' in sanitized) sanitized = ASSIGNMENT_PATTERN.replace(sanitized) { match ->
            val key = match.groups["key"]?.value.orEmpty()
            val token = match.groups["value"]?.value.orEmpty()
            val prefix = match.groups["prefix"]?.value.orEmpty()
            val classification = classifyJsonKey(key)
            when (val identity = classification.identity) {
                null -> if (classification.coordinate) {
                    if (numericToken(token) != null) prefix + replaceMaskedToken(token, REDACTED_COORDINATE) else match.value
                } else prefix + replaceMaskedToken(token, REDACTED)
                else -> prefix + replaceMaskedToken(token, alias(identity, token))
            }
        }
        if ('@' in sanitized && "://" in sanitized) sanitized = URI_USERINFO_PATTERN.replace(sanitized) { match ->
            "${match.groups["scheme"]?.value.orEmpty()}$REDACTED@"
        }
        if (sanitized.contains("telegram.org/", ignoreCase = true)) sanitized = TELEGRAM_HOST_BOT_PATTERN.replace(sanitized) { match ->
            "${match.groups["prefix"]?.value.orEmpty()}$REDACTED"
        }
        if (sanitized.contains("/bot", ignoreCase = true)) sanitized = TELEGRAM_BOT_PATH_PATTERN.replace(sanitized) { match ->
            "${match.groups["prefix"]?.value.orEmpty()}$REDACTED"
        }
        if (sanitized.contains("geo:", ignoreCase = true)) sanitized = GEO_COORDINATE_PATTERN.replace(sanitized) { match ->
            "${match.groups["prefix"]?.value.orEmpty()}$REDACTED_COORDINATE,$REDACTED_COORDINATE"
        }
        if (sanitized.contains("Location[", ignoreCase = true)) sanitized = ANDROID_LOCATION_PATTERN.replace(sanitized) { match ->
            "${match.groups["prefix"]?.value.orEmpty()}$REDACTED_COORDINATE,$REDACTED_COORDINATE"
        }
        val result = if ("://" in sanitized) URL_PATTERN.replace(sanitized) { match ->
            val url = match.value
            if (isRecognizedMapUrl(url)) sanitizeMapUrl(url) else url
        } else sanitized
        if (text.length <= TEXT_CACHE_MAX_CHARS && result.length <= TEXT_CACHE_MAX_CHARS) textCache[text] = result
        return result
    }

    /** Parses exactly one JSON value; trailing non-whitespace is an error. */
    fun sanitizeJsonLine(line: String, onTimestamp: ((String?) -> Unit)? = null): String {
        val tokener = JSONTokener(line)
        val value = tokener.nextValue()
        if (tokener.nextClean().code != 0) throw tokener.syntaxError("Trailing data")
        val sanitized = sanitizeJsonValue(value)
        val output = jsonText(sanitized)
        onTimestamp?.invoke((sanitized as? JSONObject)?.optString("timestamp")?.takeIf(String::isNotBlank))
        return output
    }

    private fun sanitizeJsonValue(value: Any?): Any? = when (value) {
        is JSONObject -> {
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val original = value.get(key)
                val classification = classifyJsonKey(key)
                val replacement = when {
                    classification.sensitive -> if (original === JSONObject.NULL) JSONObject.NULL else REDACTED
                    classification.identity != null -> identityValue(classification.identity, original)
                    classification.coordinate -> coordinateValue(original)
                    else -> sanitizeJsonValue(original)
                }
                if (replacement !== original) value.put(key, replacement)
            }
            value
        }
        is JSONArray -> {
            for (index in 0 until value.length()) value.put(index, sanitizeJsonValue(value.get(index)))
            value
        }
        is String -> sanitizeText(value)
        else -> value
    }

    private fun identityValue(kind: IdentityKind, value: Any?): Any? {
        if (value === JSONObject.NULL) return JSONObject.NULL
        val raw = when (value) {
            is String -> value
            is Number, is Boolean -> value.toString()
            else -> return REDACTED
        }
        return raw.takeIf(String::isNotBlank)?.let { alias(kind, it) } ?: value
    }

    private fun coordinateValue(value: Any?): Any? {
        if (value === JSONObject.NULL) return JSONObject.NULL
        return when (value) {
            is Number -> if (value.toDouble().isFinite()) REDACTED_COORDINATE else value
            is String -> if (numericToken(value) != null) REDACTED_COORDINATE else value
            else -> value
        }
    }

    private fun alias(kind: IdentityKind, token: String): String {
        val quoted = token.length >= 2 &&
            token.first() == token.last() && token.first() in charArrayOf('\'', '"')
        val raw = if (quoted) token.substring(1, token.length - 1) else token
        if (raw.isBlank()) return ""
        val values = aliases.getValue(kind)
        return values.getOrPut(raw) { "[${kind.label}-${values.size + 1}]" }
    }

    private fun replaceCookieHeaders(text: String): String = COOKIE_HEADER_PATTERN.replace(text) { match ->
        "${match.groups["prefix"]?.value.orEmpty()}${match.groups["separator"]?.value.orEmpty()}$REDACTED"
    }

    private fun replaceAuthHeaders(text: String): String = AUTH_HEADER_PATTERN.replace(text) { match ->
        match.groups["prefix"]?.value.orEmpty() + replaceMaskedToken(match.groups["value"]?.value.orEmpty(), REDACTED)
    }

    private fun replaceMaskedToken(token: String, replacement: String): String {
        if (token.length >= 2 && token.first() == token.last() && token.first() in charArrayOf('\'', '"')) {
            return "${token.first()}$replacement${token.last()}"
        }
        return replacement
    }

    private fun numericToken(token: String): Double? {
        val raw = if (token.length >= 2 && token.first() == token.last() && token.first() in charArrayOf('\'', '"')) {
            token.substring(1, token.length - 1)
        } else token
        return raw.toDoubleOrNull()?.takeIf(Double::isFinite)
    }

    private fun classifyJsonKey(key: String): KeyClassification {
        keyClassifications[key]?.let { return it }
        val normalized = normalize(key)
        val identity = when (normalized) {
            in VIN_KEYS -> IdentityKind.VIN
            in CHAT_ID_KEYS -> IdentityKind.CHAT_ID
            in ACCOUNT_ID_KEYS -> IdentityKind.ACCOUNT_ID
            else -> null
        }
        return KeyClassification(
            sensitive = normalized in SENSITIVE_KEYS,
            identity = identity,
            coordinate = normalized in COORDINATE_KEYS
        ).also { keyClassifications[key] = it }
    }

    private fun normalize(key: String): String = key.lowercase(Locale.US).filter(Char::isLetterOrDigit)

    private fun isRecognizedMapUrl(url: String): Boolean = MAP_HOST_PATTERN.containsMatchIn(url)

    private fun sanitizeMapUrl(url: String): String {
        var output = MAP_FRAGMENT_PATTERN.replace(url) { match ->
            "${match.groups["prefix"]?.value.orEmpty()}${match.groups["zoom"]?.value.orEmpty()}/$REDACTED_COORDINATE/$REDACTED_COORDINATE"
        }
        output = MAP_QUERY_COORDINATE_PATTERN.replace(output) { match ->
            "${match.groups["prefix"]?.value.orEmpty()}$REDACTED_COORDINATE"
        }
        return MAP_PAIR_PATTERN.replace(output) { match ->
            "${match.groups["prefix"]?.value.orEmpty()}$REDACTED_COORDINATE${match.groups["separator"]?.value.orEmpty()}$REDACTED_COORDINATE"
        }
    }

    private fun jsonText(value: Any?): String = when (value) {
        is JSONObject, is JSONArray -> value.toString()
        is String -> JSONObject.quote(value)
        JSONObject.NULL, null -> "null"
        else -> value.toString()
    }

    companion object {
        private const val REDACTED = "[redacted]"
        private const val REDACTED_COORDINATE = "[redacted-coordinate]"
        private const val KEY_CACHE_LIMIT = 256
        private const val TEXT_CACHE_LIMIT = 256
        private const val TEXT_CACHE_MAX_CHARS = 4096
        private val SENSITIVE_KEYS = setOf(
            "password", "passwd", "mqttpassword", "influxpassword",
            "bottoken", "telegrambottoken", "apikey", "accesstoken",
            "refreshtoken", "clientsecret", "authorization", "proxyauthorization",
            "cookie", "setcookie", "xapikey",
            "ssid", "bssid", "mssid", "mbssid", "wifissid", "wifibssid",
            "imei", "imei1", "imei2", "imsi", "iccid"
        )
        private val VIN_KEYS = setOf("vin", "infovin", "vehiclevin", "autovin", "realautovin", "bodyworkautovin", "bodyworkrealautovin")
        private val CHAT_ID_KEYS = setOf("chatid", "telegramchatid")
        private val ACCOUNT_ID_KEYS = setOf("accountid", "telegramaccountid")
        private val COORDINATE_KEYS = setOf(
            "latitude", "longitude", "lat", "lon", "lng", "locationlatitude", "locationlongitude"
        )
        private val ASSIGNMENT_KEYS =
            "(?:password|passwd|mqtt[-_.]?password|influx[-_.]?password|(?:telegram[-_.]?)?bot[-_.]?token|" +
                "api[-_.]?key|access[-_.]?token|refresh[-_.]?token|client[-_.]?secret|" +
                "authorization|proxy[-_.]?authorization|cookie|set[-_.]?cookie|x[-_.]?api[-_.]?key|" +
                "imei[12]?|imsi|iccid|" +
                "vin|info[-_.]?vin|vehicle[-_.]?vin|(?:bodywork[-_.]?)?(?:real[-_.]?)?auto[-_.]?vin|" +
                "(?:telegram[-_.]?)?chat[-_.]?id|(?:telegram[-_.]?)?account[-_.]?id|" +
                "latitude|longitude|location[-_.]?(?:latitude|longitude)|lat|lon|lng)"
        private val ASSIGNMENT_PATTERN = Regex(
            "(?i)(?<![A-Za-z0-9_.-])(?<prefix>(?<key>$ASSIGNMENT_KEYS)(?<separator>[ \\t]*(?:[\\\"'][ \\t]*)?[:=][ \\t]*))(?<value>\\\"(?:\\\\.|[^\\\"\\\\])*\\\"|'(?:\\\\.|[^'\\\\])*'|\\[redacted(?:-coordinate)?\\]|[^\\s,;}&\\]]+)"
        )
        private val WIFI_PROPERTY_PATTERN = Regex(
            """(?i)(?<![A-Za-z0-9_.-])(?<prefix>(?:m?(?:ssid|bssid)|wifi[-_.]?(?:ssid|bssid))[ \t]*(?:["'][ \t]*)?[:=][ \t]*)(?<value>"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|[^,;\r\n}\]]+?)(?=[ \t]+[A-Za-z][A-Za-z0-9_.-]*[ \t]*[:=]|[,;\r\n}\]]|$)"""
        )
        // VIN-valued API/property results, not arbitrary 17-character IDs or MACs.
        private val VIN_RESULT_PATTERN = Regex(
            """(?i)(?<![A-Za-z0-9_.-])(?<prefix>(?:get(?:Vehicle)?Vin\(\)[ \t]*(?:[:=]|->|returns?)[ \t]*|INFO_VIN[ \t]+(?:value|result)[ \t]*[:=][ \t]*|VIN[ \t]+))(?<value>"[A-HJ-NPR-Z0-9]{17}"|'[A-HJ-NPR-Z0-9]{17}'|[A-HJ-NPR-Z0-9]{17})(?![A-Za-z0-9])"""
        )
        private val RADIO_ID_PATTERN = Regex(
            """(?i)(?<![A-Za-z0-9_.-])(?<prefix>(?:imei[12]?|imsi|iccid)[ \t]+)[0-9]{14,22}(?![A-Za-z0-9])"""
        )
        private val MAC_PATTERN = Regex(
            """(?i)(?<![A-Za-z0-9:-])(?:[0-9A-F]{2}(?::[0-9A-F]{2}){5}|[0-9A-F]{2}(?:-[0-9A-F]{2}){5})(?![A-Za-z0-9:-])"""
        )
        private val AUTH_HEADER_PATTERN = Regex(
            "(?i)(?<![A-Za-z0-9_.-])(?<prefix>(?:Authorization|Proxy-Authorization)[ \\t]*(?:[\\\"'][ \\t]*)?[:=][ \\t]*)(?<value>\\\"(?:\\\\.|[^\\\"\\\\])*\\\"|'(?:\\\\.|[^'\\\\])*'|(?:(?:Bearer|Basic)[ \\t]+)?[^\\s,;&}\\]]+)"
        )
        private val COOKIE_HEADER_PATTERN = Regex(
            "(?im)^(?<prefix>[ \\t]*(?:Cookie|Set-Cookie))(?<separator>[ \\t]*:[ \\t]*)[^\\r\\n]+"
        )
        private val URI_USERINFO_PATTERN = Regex(
            "(?i)(?<scheme>\\b[a-z][a-z0-9+.-]*://)[^/?#\\s@]+@"
        )
        private val TELEGRAM_HOST_BOT_PATTERN = Regex(
            "(?i)(?<prefix>https?://(?:api\\.)?telegram\\.org/(?:[^\\s?#]*/)?bot)[^/\\s?#]+"
        )
        private val TELEGRAM_BOT_PATH_PATTERN = Regex(
            "(?i)(?<prefix>(?<![A-Za-z0-9])/bot)\\d{5,}:[A-Za-z0-9_-]{5,}(?=/|[?#]|$)"
        )
        private val GEO_COORDINATE_PATTERN = Regex(
            "(?i)(?<prefix>\\bgeo:)[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+),\\s*[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+)"
        )
        private val ANDROID_LOCATION_PATTERN = Regex(
            "(?i)(?<prefix>\\bLocation\\[[^\\]\\r\\n]*?)[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+),\\s*[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+)(?=[^\\]\\r\\n]*])"
        )
        private val URL_PATTERN = Regex("(?i)\\bhttps?://[^\\s<>\\\"']+")
        private val MAP_HOST_PATTERN = Regex(
            "(?i)^https?://(?:(?:www\\.)?(?:google\\.com|waze\\.com|openstreetmap\\.org)|maps\\.(?:google|apple)\\.com)(?::\\d+)?(?=[/?#]|$)"
        )
        private val MAP_FRAGMENT_PATTERN = Regex(
            "(?i)(?<prefix>#map=)(?<zoom>[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+))/[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+)/[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+)"
        )
        private val MAP_QUERY_COORDINATE_PATTERN = Regex(
            "(?i)(?<prefix>[?&#](?:mlat|mlon)=)[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+)"
        )
        private val MAP_PAIR_PATTERN = Regex(
            "(?i)(?<prefix>[?&#](?:query|q|ll|sll|center|destination|origin)=|/maps/@)[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+)(?<separator>,|%2c)[+-]?(?:\\d{1,3}(?:\\.\\d+)?|\\.\\d+)(?=$|[&#/,)])"
        )
    }
}
