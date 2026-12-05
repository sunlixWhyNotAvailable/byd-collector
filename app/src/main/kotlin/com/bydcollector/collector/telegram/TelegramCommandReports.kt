package com.bydcollector.collector.telegram

import com.bydcollector.collector.data.normalized.StoredNormalizedState
import com.bydcollector.collector.service.TelegramLocationSnapshot
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Renders stored observations; no vehicle, detector or delivery side effects. */
internal object TelegramCommandReports {
    private val aliases = mapOf("soc" to "soc", "remaining_energy_kwh" to "battery_remaining_energy_kwh",
        "range_km" to "remaining_range_km", "battery_12v" to "aux_voltage_v", "soh" to "battery_soh_percent",
        "battery_voltage_v" to "hv_battery_voltage_v", "battery_current_a" to "charge_current_a",
        "battery_temp_min_c" to "battery_lowest_temp_raw", "battery_temp_max_c" to "battery_highest_temp_raw",
        "cell_voltage_min_v" to "battery_lowest_cell_voltage_raw", "cell_voltage_max_v" to "battery_highest_cell_voltage_raw")

    fun time(iso: String?): String = iso?.let { Instant.parse(it).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")) } ?: "n/a"
    fun number(value: Double?): String = value?.takeIf(Double::isFinite)?.let {
        String.format(Locale.ROOT, "%.3f", it).trimEnd('0').trimEnd('.')
    } ?: "n/a"
    fun usable(row: StoredNormalizedState?) = row != null && row.quality in setOf("OK", "STALE")

    fun render(command: TelegramCommand, saved: String?, language: TelegramTemplateLanguage,
        config: Map<TelegramCommand, TelegramCommandConfig>, observations: List<StoredNormalizedState>,
        trip: JSONObject?, charging: Map<String, String>, runtime: Map<String, String>,
        location: TelegramLocationSnapshot?, navigatorMask: Int): String {
        val uk = language == TelegramTemplateLanguage.UK
        val fields = observations.associateBy { it.fieldKey }
        fun numeric(key: String) = fields[key]?.takeIf(::usable)?.valueNumber
        val spec = TelegramCommands.spec(command, language)
        val values = spec.allowedVariables.associateWith { "n/a" }.toMutableMap()
        aliases.forEach { (variable, key) -> values[variable] = number(numeric(key)) }
        values["battery_current_a"] = number(numeric("charge_current_a")?.unaryMinus())
        values["cell_voltage_delta_v"] = number(numeric("battery_highest_cell_voltage_raw")?.let { high ->
            numeric("battery_lowest_cell_voltage_raw")?.let { high - it } })
        val usedKeys = spec.allowedVariables.mapNotNull(aliases::get).toSet() +
            if (command == TelegramCommand.CHARGING) setOf("soc", "battery_remaining_energy_kwh", "battery_charge_power_kw", "charge_gun_connected_raw") else emptySet()
        values["last_data_time"] = time(observations.filter { it.fieldKey in usedKeys && usable(it) }
            .minByOrNull { Instant.parse(it.observedAt) }?.observedAt)
        values["vehicle_state"] = runtime["vehicle_state"] ?: "n/a"
        if (command == TelegramCommand.CHARGING) {
            values.putAll(charging)
            values["battery_power_kw"] = number(numeric("battery_charge_power_kw"))
            values["soc"] = number(numeric("soc"))
            values["charge_type"] = fields["charging_type"]?.takeIf(::usable)?.valueText ?: "n/a"
            values["cable_status"] = when (fields["charge_gun_connected_raw"]?.takeIf(::usable)?.valueBool) {
                true -> if (uk) "підключено" else "connected"
                false -> if (uk) "відключено" else "disconnected"
                else -> "n/a"
            }
        }
        if (command == TelegramCommand.TRIP && trip != null) {
            val stored = trip.getJSONObject("variables")
            stored.keys().forEach { key -> values[key] = stored.getString(key) }
            values["trip_status"] = if (trip.optBoolean("completed")) {
                if (uk) "Остання завершена поїздка" else "Last completed trip"
            } else if (uk) "Поточна поїздка" else "Current trip"
        }
        values.putAll(runtime)
        if (uk) listOf("main_status", "secondary_status", "mqtt_status", "influx_status").forEach { key ->
            values[key] = when (values[key]) {
                "running" -> "працює"
                "starting" -> "запускається"
                "stopping" -> "зупиняється"
                "stopped" -> "зупинено"
                "error" -> "помилка"
                else -> values[key] ?: "n/a"
            }
        }
        if (command == TelegramCommand.TRIP && trip == null) values["trip_status"] =
            if (uk) "Дані про поїздку відсутні" else "Trip data unavailable"
        if (location != null) {
            val mask = navigatorMask.takeUnless { it == TelegramNavigatorMask.NONE } ?: TelegramNavigatorMask.GOOGLE
            values["location_links"] = buildList {
                if (mask and TelegramNavigatorMask.GOOGLE != 0) add("Google: ${location.googleUrl}")
                if (mask and TelegramNavigatorMask.WAZE != 0) add("Waze: ${location.wazeUrl}")
                if (mask and TelegramNavigatorMask.APPLE != 0) add("Apple: ${location.appleUrl}")
                if (mask and TelegramNavigatorMask.OSM != 0) add("OSM: ${location.osmUrl}")
            }.joinToString("\n")
            values["last_location_time"] = time(location.capturedAt)
        }
        val default = if (command == TelegramCommand.HELP) config.filterValues { it.enabled }.entries.joinToString("\n") {
            "/${it.value.name} — ${it.key.title(language)}"
        }.ifBlank { if (uk) "Команди вимкнено" else "Commands disabled" } else spec.defaultTemplate
        val selected = if (command == TelegramCommand.TRIP && trip?.optBoolean("omit_current") == true) {
            if (saved == null) "🚗 {trip_status}\n" + TelegramBuiltInTemplates.tripSummaryTemplate(language, false).substringAfter('\n')
            else TelegramTemplateCatalog.templateForRendering(TelegramEventType.TRIP_SUMMARY, saved, language, true)
        } else saved ?: default
        val rendered = TelegramTemplateRenderer.render(selected, values, spec.allowedVariables)
        checkNotNull(rendered.text) { "Command template cannot render: ${rendered.errors}" }
        return rendered.text
    }
}
