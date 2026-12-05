package com.bydcollector.collector.telegram

import org.json.JSONObject

enum class TelegramCommand(val defaultName: String, val uk: String, val en: String) {
    STATUS("status", "Стан авто", "Vehicle status"),
    BATTERY("battery", "Батарея", "Battery"),
    CHARGING("charging", "Заряджання", "Charging"),
    TRIP("trip", "Поїздка", "Trip"),
    LOCATION("location", "Місцезнаходження", "Location"),
    COLLECTOR("collector", "Робота Collector", "Collector runtime"),
    HELP("help", "Довідка", "Help");

    fun title(language: TelegramTemplateLanguage) = if (language == TelegramTemplateLanguage.UK) uk else en
}

data class TelegramCommandConfig(
    val enabled: Boolean = false,
    val name: String,
    val template: String? = null
)

object TelegramCommands {
    fun variableDescription(key: String, language: TelegramTemplateLanguage): String {
        val labels = when (key) {
            "vehicle_state" -> "Стан авто" to "Vehicle state"
            "soh" -> "Здоров’я батареї, %" to "Battery health, %"
            "battery_voltage_v" -> "Напруга ВВБ, В" to "HV battery voltage, V"
            "battery_current_a" -> "Струм ВВБ, А" to "HV battery current, A"
            "battery_temp_min_c" -> "Мінімальна температура батареї, °C" to "Minimum battery temperature, °C"
            "battery_temp_max_c" -> "Максимальна температура батареї, °C" to "Maximum battery temperature, °C"
            "cell_voltage_min_v" -> "Мінімальна напруга комірки, В" to "Minimum cell voltage, V"
            "cell_voltage_max_v" -> "Максимальна напруга комірки, В" to "Maximum cell voltage, V"
            "cell_voltage_delta_v" -> "Різниця напруг комірок, В" to "Cell voltage difference, V"
            "charging_status" -> "Поточний стан заряджання" to "Current charging state"
            "cable_status" -> "Стан зарядного кабелю" to "Charge cable state"
            "trip_status" -> "Поточна або завершена поїздка" to "Current or completed trip"
            "last_location_time" -> "Час останніх валідних координат" to "Last valid coordinate time"
            "app_version" -> "Версія Collector" to "Collector version"
            "main_status" -> "Стан основного збору" to "Main collection state"
            "secondary_status" -> "Стан вторинного збору" to "Secondary collection state"
            "mqtt_status" -> "Стан MQTT" to "MQTT state"
            "influx_status" -> "Стан InfluxDB" to "InfluxDB state"
            "telegram_queue" -> "Повідомлень у черзі Telegram" to "Messages in the Telegram queue"
            else -> key to key
        }
        return if (language == TelegramTemplateLanguage.UK) labels.first else labels.second
    }

    private val namePattern = Regex("[a-z0-9_]{1,32}")
    fun defaults() = TelegramCommand.entries.associateWith { TelegramCommandConfig(name = it.defaultName) }
    fun validate(config: Map<TelegramCommand, TelegramCommandConfig>): Boolean =
        config.size == TelegramCommand.entries.size && config.values.all { namePattern.matches(it.name) } &&
            config.values.map { it.name }.distinct().size == config.size

    fun encode(config: Map<TelegramCommand, TelegramCommandConfig>): String {
        require(validate(config)) { "Invalid or duplicate Telegram command name" }
        return JSONObject().apply { config.forEach { (key, value) ->
            put(key.name, JSONObject().put("enabled", value.enabled).put("name", value.name)
                .put("template", value.template ?: JSONObject.NULL))
        } }.toString()
    }

    fun decode(json: String?): Map<TelegramCommand, TelegramCommandConfig> {
        if (json == null) return defaults()
        val root = JSONObject(json)
        return TelegramCommand.entries.associateWith { key ->
            val item = root.getJSONObject(key.name)
            TelegramCommandConfig(item.getBoolean("enabled"), item.getString("name"),
                if (item.isNull("template")) null else item.getString("template"))
        }.also { require(validate(it)) { "Stored Telegram command configuration is invalid" } }
    }

    fun scope(token: String, chat: String): String = com.bydcollector.collector.diagnostics.diagnosticSha256("$token\n$chat")
    fun botScope(token: String): String = com.bydcollector.collector.diagnostics.diagnosticSha256(token.substringBefore(':'))

    /** Only new private messages from the configured person may enter the inbox. */
    fun authorizedCommand(update: JSONObject, chat: String, username: String,
        config: Map<TelegramCommand, TelegramCommandConfig>): TelegramCommand? {
        val message = update.optJSONObject("message") ?: return null
        val from = message.optJSONObject("from") ?: return null
        val peer = message.optJSONObject("chat") ?: return null
        val id = chat.toLongOrNull()?.takeIf { it > 0 } ?: return null
        if (peer.optString("type") != "private" || peer.optLong("id") != id ||
            from.optLong("id") != id || from.optBoolean("is_bot")) return null
        val text = message.optString("text").trim()
        if (!text.startsWith('/') || text.any(Char::isWhitespace)) return null
        val parts = text.drop(1).split('@')
        if (parts.size > 2 || parts.size == 2 && !parts[1].equals(username, true)) return null
        return config.entries.firstOrNull { it.value.enabled && it.value.name == parts[0] }?.key
    }

    fun spec(command: TelegramCommand, language: TelegramTemplateLanguage): TelegramTemplateSpec {
        val uk = language == TelegramTemplateLanguage.UK
        val text = when (command) {
            TelegramCommand.STATUS -> if (uk) "🚗 Авто: {vehicle_state}\n🔋 SOC: {soc}%\n⚡ Залишок: {remaining_energy_kwh} кВт·год\n🛣️ Запас ходу: {range_km} км\n🔌 АКБ 12 В: {battery_12v} В\n🕒 Дані станом на: {last_data_time}" else "🚗 Vehicle: {vehicle_state}\n🔋 SOC: {soc}%\n⚡ Remaining energy: {remaining_energy_kwh} kWh\n🛣️ Range: {range_km} km\n🔌 12 V battery: {battery_12v} V\n🕒 Data as of: {last_data_time}"
            TelegramCommand.BATTERY -> if (uk) "🔋 SOC: {soc}% / SOH: {soh}%\n⚡ ВВБ: {battery_voltage_v} В / {battery_current_a} А\n🌡️ Температура: {battery_temp_min_c}–{battery_temp_max_c} °C\n🔬 Комірки: {cell_voltage_min_v}–{cell_voltage_max_v} В\n↔️ Дельта: {cell_voltage_delta_v} В\n🔌 АКБ 12 В: {battery_12v} В\n🕒 Дані станом на: {last_data_time}" else "🔋 SOC: {soc}% / SOH: {soh}%\n⚡ HV battery: {battery_voltage_v} V / {battery_current_a} A\n🌡️ Temperature: {battery_temp_min_c}–{battery_temp_max_c} °C\n🔬 Cells: {cell_voltage_min_v}–{cell_voltage_max_v} V\n↔️ Delta: {cell_voltage_delta_v} V\n🔌 12 V battery: {battery_12v} V\n🕒 Data as of: {last_data_time}"
            TelegramCommand.CHARGING -> (if (uk) "🔌 Заряджання: {charging_status}; кабель: {cable_status}\n" else "🔌 Charging: {charging_status}; cable: {cable_status}\n") +
                TelegramTemplateCatalog.defaultTemplate(TelegramEventType.CHARGING_PROGRESS, language).replace("{time}", "{last_data_time}")
            TelegramCommand.TRIP -> (if (uk) "🚗 {trip_status}\n" else "🚗 {trip_status}\n") +
                TelegramTemplateCatalog.defaultTemplate(TelegramEventType.TRIP_SUMMARY, language).substringAfter('\n')
            TelegramCommand.LOCATION -> if (uk) "📍 Останнє відоме місцезнаходження\n{location_links}\n🕒 Координати станом на: {last_location_time}" else "📍 Last known location\n{location_links}\n🕒 Coordinates as of: {last_location_time}"
            TelegramCommand.COLLECTOR -> if (uk) "📱 Collector: {app_version}\n📊 Основний збір: {main_status}\n📋 Вторинний збір: {secondary_status}\n📡 MQTT: {mqtt_status}\n📤 InfluxDB: {influx_status}\n✉️ Черга Telegram: {telegram_queue}\n🕒 Час: {time}" else "📱 Collector: {app_version}\n📊 Main collection: {main_status}\n📋 Secondary collection: {secondary_status}\n📡 MQTT: {mqtt_status}\n📤 InfluxDB: {influx_status}\n✉️ Telegram queue: {telegram_queue}\n🕒 Time: {time}"
            TelegramCommand.HELP -> ""
        }
        return TelegramTemplateSpec(text, TelegramTemplateParser.parse(text).tokens
            .filterIsInstance<TelegramTemplateToken.Variable>().map { it.name }.toSet())
    }
}
