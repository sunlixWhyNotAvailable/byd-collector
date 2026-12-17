package com.bydcollector.collector.telegram

import org.json.JSONObject

enum class TelegramCommand(val defaultName: String, val uk: String, val en: String) {
    STATUS("status", "Стан авто", "Vehicle status"),
    STATUS_DETAILED("status_detailed", "Детальний стан авто", "Detailed vehicle status"),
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
    private val legacyChargingDefaults = setOf(
        "{charging_summary}\n🔗 Кабель: {cable_status}\n🔋 SOC: {soc}%\n\n{charge_step_summary}\n{charge_session_summary}\n{charge_forecast}\n🕒 Дані станом на: {last_data_time}",
        "{charging_summary}\n🔗 Cable: {cable_status}\n🔋 SOC: {soc}%\n\n{charge_step_summary}\n{charge_session_summary}\n{charge_forecast}\n🕒 Data as of: {last_data_time}"
    )
    private val legacyChargingVariables = setOf(
        "charging_summary", "charge_step_summary", "charge_session_summary", "charge_forecast"
    )

    fun pickerVariables(command: TelegramCommand, spec: TelegramTemplateSpec): Set<String> =
        if (command == TelegramCommand.CHARGING) spec.allowedVariables - legacyChargingVariables
        else spec.allowedVariables

    fun variableDescription(key: String, language: TelegramTemplateLanguage): String {
        val labels = when (key) {
            "vehicle_state" -> "Стан авто" to "Vehicle state"
            "soh" -> "Здоров’я батареї, %" to "Battery health, %"
            "battery_temp_c" -> "Середня температура батареї, °C" to "Average battery temperature, °C"
            "cabin_temp_c" -> "Температура салону, °C" to "Cabin temperature, °C"
            "battery_power_signed_kw" -> "Потужність ВВБ: − витрата, + прийом, кВт" to "HV power: − consumption, + reception, kW"
            "compressor_power_kw" -> "Потужність компресора зі знаком −, кВт" to "Compressor consumption with a negative sign, kW"
            "average_consumption_kwh_per_100km" -> "Середня витрата, кВт·год/100 км" to "Average consumption, kWh/100 km"
            "cell_voltage_delta_mv" -> "Різниця напруг комірок, мВ" to "Cell voltage difference, mV"
            "perfume_1_percent" -> "Залишок ароматизатора 1, %" to "Fragrance 1 remaining, %"
            "perfume_2_percent" -> "Залишок ароматизатора 2, %" to "Fragrance 2 remaining, %"
            "perfume_3_percent" -> "Залишок ароматизатора 3, %" to "Fragrance 3 remaining, %"
            "battery_voltage_v" -> "Напруга ВВБ, В" to "HV battery voltage, V"
            "battery_current_a" -> "Струм ВВБ, А" to "HV battery current, A"
            "battery_temp_min_c" -> "Мінімальна температура батареї, °C" to "Minimum battery temperature, °C"
            "battery_temp_max_c" -> "Максимальна температура батареї, °C" to "Maximum battery temperature, °C"
            "cell_voltage_min_v" -> "Мінімальна напруга комірки, В" to "Minimum cell voltage, V"
            "cell_voltage_max_v" -> "Максимальна напруга комірки, В" to "Maximum cell voltage, V"
            "cell_voltage_delta_v" -> "Різниця напруг комірок, В" to "Cell voltage difference, V"
            "charging_status" -> "Поточний стан заряджання" to "Current charging state"
            "charging_summary" -> "Стан заряджання; під час заряджання також тип AC (повільний) / DC (швидкий) і потужність прийому зі знаком +" to "Charging state; while charging, includes AC (slow) / DC (fast) and positive charging power"
            "charge_step_summary" -> "Дані кроку заряджання; порожньо, якщо крок відсутній або заряджання не триває" to "Charging step; empty when unavailable or not charging"
            "charge_session_summary" -> "Дані сесії заряджання; порожньо, якщо сесія відсутня або заряджання не триває" to "Charging session; empty when unavailable or not charging"
            "charge_forecast" -> "Заряд до 100% і повний заряд об; порожньо, якщо прогноз відсутній або заряджання не триває" to "Time to 100% and full charge at; empty when unavailable or not charging"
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
            if (key == TelegramCommand.STATUS_DETAILED && !root.has(key.name)) {
                val usedNames = root.keys().asSequence().mapNotNull { root.optJSONObject(it)?.optString("name") }.toSet()
                var name = key.defaultName
                var suffix = 2
                while (name in usedNames) name = "${key.defaultName}_${suffix++}"
                TelegramCommandConfig(name = name)
            } else {
                val item = root.getJSONObject(key.name)
                TelegramCommandConfig(item.getBoolean("enabled"), item.getString("name"),
                    templateOverride(key, if (item.isNull("template")) null else item.getString("template")))
            }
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
        val previous = previousSpec(command, language)
        val uk = language == TelegramTemplateLanguage.UK
        val text = when (command) {
            TelegramCommand.STATUS -> previous.defaultTemplate.replaceFirst("\n", "\n{charging_summary}\n")
            TelegramCommand.STATUS_DETAILED -> if (uk)
                "🚗 Авто: {vehicle_state}\n{charging_summary}\n\n🔋 SOC: {soc}% / SOH: {soh}%\n⚡ Залишок: {remaining_energy_kwh} кВт·год\n🌡️ Батарея: {battery_temp_c} °C / салон: {cabin_temp_c} °C\n\n⚡ Потужність ВВБ: {battery_power_signed_kw} кВт\n🔌 ВВБ: {battery_voltage_v} В / {battery_current_a} А\n❄️ Компресор: {compressor_power_kw} кВт\n\n📊 Сер. витрата: {average_consumption_kwh_per_100km} кВт·год/100 км\n🛣️ Запас ходу: {range_km} км\n\n🔬 Комірки мін/макс: {cell_voltage_min_v} / {cell_voltage_max_v} В\n↔️ Дельта: {cell_voltage_delta_mv} мВ\n🔌 АКБ 12 В: {battery_12v} В\n🌸 Ароматизатори 1/2/3: {perfume_1_percent}% / {perfume_2_percent}% / {perfume_3_percent}%\n\n🕒 Дані станом на: {last_data_time}"
                else "🚗 Vehicle: {vehicle_state}\n{charging_summary}\n\n🔋 SOC: {soc}% / SOH: {soh}%\n⚡ Remaining energy: {remaining_energy_kwh} kWh\n🌡️ Battery: {battery_temp_c} °C / cabin: {cabin_temp_c} °C\n\n⚡ HV battery power: {battery_power_signed_kw} kW\n🔌 HV battery: {battery_voltage_v} V / {battery_current_a} A\n❄️ Compressor: {compressor_power_kw} kW\n\n📊 Avg. consumption: {average_consumption_kwh_per_100km} kWh/100 km\n🛣️ Range: {range_km} km\n\n🔬 Cell min/max: {cell_voltage_min_v} / {cell_voltage_max_v} V\n↔️ Delta: {cell_voltage_delta_mv} mV\n🔌 12 V battery: {battery_12v} V\n🌸 Fragrances 1/2/3: {perfume_1_percent}% / {perfume_2_percent}% / {perfume_3_percent}%\n\n🕒 Data as of: {last_data_time}"
            TelegramCommand.BATTERY -> "{charging_summary}\n" + previous.defaultTemplate
            TelegramCommand.CHARGING -> chargingTemplate(language)
            TelegramCommand.TRIP -> tripCommandTemplate(TelegramBuiltInTemplates.defaultTemplate(TelegramEventType.TRIP_SUMMARY, language))
            else -> previous.defaultTemplate
        }
        // Previous variables remain valid in exact custom templates.
        val variables = TelegramTemplateParser.parse(text).tokens
            .filterIsInstance<TelegramTemplateToken.Variable>().map { it.name }
        val allowed = if (command == TelegramCommand.CHARGING)
            variables.toSet() + previous.allowedVariables + legacyChargingVariables
        else previous.allowedVariables + variables
        return TelegramTemplateSpec(text, allowed)
    }

    fun templateOverride(command: TelegramCommand, template: String?): String? = template?.takeUnless { saved ->
        (command == TelegramCommand.CHARGING && saved in legacyChargingDefaults) ||
        TelegramTemplateLanguage.entries.any { language ->
            val current = spec(command, language).defaultTemplate
            val previous = previousSpec(command, language).defaultTemplate
            (current.isNotBlank() && saved == current) || (previous.isNotBlank() && saved == previous)
        }
    }

    // The editor shows every field. Only stock replies omit missing data and the first step.
    internal fun chargingTemplate(language: TelegramTemplateLanguage, active: Boolean? = true,
        values: Map<String, String>? = null): String {
        val uk = language == TelegramTemplateLanguage.UK
        fun present(key: String) = values == null || values[key]?.let {
            it.isNotBlank() && it != "n/a" && it != "—"
        } == true
        fun progress(label: String, durationLabel: String, prefix: String): String {
            val percent = "${prefix}_added_percent"
            val energy = "${prefix}_added_kwh"
            val duration = "${prefix}_duration"
            val added = buildList {
                if (present(percent)) add("+{$percent}%")
                if (present(energy)) add("+{$energy} ${if (uk) "кВт·год" else "kWh"}")
            }
            return buildList {
                if (added.isNotEmpty()) add("$label: ${added.joinToString(" / ")}")
                if (present(duration)) add("$durationLabel: {$duration}")
            }.joinToString("\n")
        }
        val header = buildList {
            add(when (active) {
                true -> if (uk) "🔌 Тип заряджання: {charge_type}" else "🔌 Charging type: {charge_type}"
                false -> if (uk) "🔌 Не заряджається" else "🔌 Not charging"
                null -> if (uk) "🔌 Стан заряджання: невідомий" else "🔌 Charging state: unknown"
            })
            add(if (uk) "🔗 Кабель: {cable_status}" else "🔗 Cable: {cable_status}")
            add(if (uk) "🔋 Заряд: {soc}%" else "🔋 Charge: {soc}%")
            if (active == true && (values == null || (values["battery_power_kw"]?.toDoubleOrNull() ?: -1.0) >= 0.0))
                add(if (uk) "⚡ Потужність: +{battery_power_kw} кВт" else "⚡ Power: +{battery_power_kw} kW")
        }
        val timing = buildList {
            if (active == true && present("charge_time_to_full") && present("charge_full_time")) {
                add(if (uk) "⏳ Заряд до 100%: {charge_time_to_full}" else "⏳ Time to 100%: {charge_time_to_full}")
                add(if (uk) "🏁 Повний заряд об: {charge_full_time}" else "🏁 Full charge at: {charge_full_time}")
            }
            add(if (uk) "🕒 Дані станом на: {last_data_time}" else "🕒 Data as of: {last_data_time}")
        }
        return buildList {
            add(header.joinToString("\n"))
            if (active == true) {
                if (values?.get("omit_current") != "true") {
                    add(progress(if (uk) "📈 За крок" else "📈 This step", if (uk) "⏱️ Час кроку" else "⏱️ Step time", "charge_step"))
                }
                add(progress(if (uk) "📊 За сесію" else "📊 Session total", if (uk) "⏱️ Час сесії" else "⏱️ Session time", "charge"))
            }
            add(timing.joinToString("\n"))
        }.filter { it.isNotEmpty() }.joinToString("\n\n")
    }

    private fun tripCommandTemplate(summary: String) = "🚗 {trip_status}\n" + summary.substringAfter('\n')

    private fun previousSpec(command: TelegramCommand, language: TelegramTemplateLanguage): TelegramTemplateSpec {
        val uk = language == TelegramTemplateLanguage.UK
        val text = when (command) {
            TelegramCommand.STATUS -> if (uk) "🚗 Авто: {vehicle_state}\n🔋 SOC: {soc}%\n⚡ Залишок: {remaining_energy_kwh} кВт·год\n🛣️ Запас ходу: {range_km} км\n🔌 АКБ 12 В: {battery_12v} В\n🕒 Дані станом на: {last_data_time}" else "🚗 Vehicle: {vehicle_state}\n🔋 SOC: {soc}%\n⚡ Remaining energy: {remaining_energy_kwh} kWh\n🛣️ Range: {range_km} km\n🔌 12 V battery: {battery_12v} V\n🕒 Data as of: {last_data_time}"
            TelegramCommand.BATTERY -> if (uk) "🔋 SOC: {soc}% / SOH: {soh}%\n⚡ ВВБ: {battery_voltage_v} В / {battery_current_a} А\n🌡️ Температура: {battery_temp_min_c}–{battery_temp_max_c} °C\n🔬 Комірки: {cell_voltage_min_v}–{cell_voltage_max_v} В\n↔️ Дельта: {cell_voltage_delta_v} В\n🔌 АКБ 12 В: {battery_12v} В\n🕒 Дані станом на: {last_data_time}" else "🔋 SOC: {soc}% / SOH: {soh}%\n⚡ HV battery: {battery_voltage_v} V / {battery_current_a} A\n🌡️ Temperature: {battery_temp_min_c}–{battery_temp_max_c} °C\n🔬 Cells: {cell_voltage_min_v}–{cell_voltage_max_v} V\n↔️ Delta: {cell_voltage_delta_v} V\n🔌 12 V battery: {battery_12v} V\n🕒 Data as of: {last_data_time}"
            TelegramCommand.CHARGING -> (if (uk) "🔌 Заряджання: {charging_status}; кабель: {cable_status}\n" else "🔌 Charging: {charging_status}; cable: {cable_status}\n") +
                TelegramTemplateCatalog.defaultTemplate(TelegramEventType.CHARGING_PROGRESS, language).replace("{time}", "{last_data_time}")
            TelegramCommand.TRIP -> tripCommandTemplate(
                if (uk) TelegramBuiltInTemplates.PREVIOUS_TRIP_SUMMARY_UK else TelegramBuiltInTemplates.PREVIOUS_TRIP_SUMMARY_EN
            )
            TelegramCommand.LOCATION -> if (uk) "📍 Останнє відоме місцезнаходження\n{location_links}\n🕒 Координати станом на: {last_location_time}" else "📍 Last known location\n{location_links}\n🕒 Coordinates as of: {last_location_time}"
            TelegramCommand.COLLECTOR -> if (uk) "📱 Collector: {app_version}\n📊 Основний збір: {main_status}\n📋 Вторинний збір: {secondary_status}\n📡 MQTT: {mqtt_status}\n📤 InfluxDB: {influx_status}\n✉️ Черга Telegram: {telegram_queue}\n🕒 Час: {time}" else "📱 Collector: {app_version}\n📊 Main collection: {main_status}\n📋 Secondary collection: {secondary_status}\n📡 MQTT: {mqtt_status}\n📤 InfluxDB: {influx_status}\n✉️ Telegram queue: {telegram_queue}\n🕒 Time: {time}"
            TelegramCommand.HELP -> ""
            TelegramCommand.STATUS_DETAILED -> ""
        }
        return TelegramTemplateSpec(text, TelegramTemplateParser.parse(text).tokens
            .filterIsInstance<TelegramTemplateToken.Variable>().map { it.name }.toSet())
    }
}
