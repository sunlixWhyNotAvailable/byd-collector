package com.bydcollector.collector.telegram

import com.bydcollector.collector.data.normalized.StoredNormalizedState
import com.bydcollector.collector.data.normalized.AuxVoltageSource
import com.bydcollector.collector.service.TelegramLocationSnapshot
import com.bydcollector.collector.ui.VehicleKpiMapper
import com.bydcollector.collector.data.energy.RemainingRangeResolver
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Renders stored observations; no vehicle, detector or delivery side effects. */
internal object TelegramCommandReports {
    private val fixedAliases = mapOf("soc" to "soc", "remaining_energy_kwh" to "battery_remaining_energy_kwh",
        "range_km" to "remaining_range_km", "soh" to "battery_soh_percent",
        "battery_voltage_v" to "hv_battery_voltage_v", "battery_current_a" to "charge_current_a",
        "battery_temp_min_c" to "battery_lowest_temp_raw", "battery_temp_max_c" to "battery_highest_temp_raw",
        "cell_voltage_min_v" to "battery_lowest_cell_voltage_raw", "cell_voltage_max_v" to "battery_highest_cell_voltage_raw",
        "battery_temp_c" to "battery_average_temp_raw", "cabin_temp_c" to "inside_temp_c_raw",
        "compressor_power_kw" to "ac_compressor_power_kw", "perfume_1_percent" to "perfume_1_remaining_percent",
        "perfume_2_percent" to "perfume_2_remaining_percent", "perfume_3_percent" to "perfume_3_remaining_percent")

    fun time(iso: String?): String = iso?.let { Instant.parse(it).atZone(ZoneId.systemDefault())
        .format(DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")) } ?: "n/a"
    fun number(value: Double?): String = value?.takeIf(Double::isFinite)?.let {
        String.format(Locale.ROOT, "%.3f", it).trimEnd('0').trimEnd('.')
    } ?: "n/a"
    fun usable(row: StoredNormalizedState?) = row != null && row.quality in setOf("OK", "STALE")

    fun render(command: TelegramCommand, saved: String?, language: TelegramTemplateLanguage,
        config: Map<TelegramCommand, TelegramCommandConfig>, observations: List<StoredNormalizedState>,
        trip: JSONObject?, charging: Map<String, String>, runtime: Map<String, String>,
        location: TelegramLocationSnapshot?, navigatorMask: Int, chargingActive: Boolean? = null,
        ecMeanKwhPer100Km: Double? = null, auxVoltageSource: AuxVoltageSource = AuxVoltageSource.BATTERY): String {
        val uk = language == TelegramTemplateLanguage.UK
        val aliases = fixedAliases + ("battery_12v" to auxVoltageSource.fieldKey)
        val fields = observations.associateBy { it.fieldKey }
        fun numeric(key: String) = fields[key]?.takeIf(::usable)?.valueNumber
        val spec = TelegramCommands.spec(command, language)
        val values = spec.allowedVariables.associateWith { "n/a" }.toMutableMap()
        aliases.forEach { (variable, key) -> values[variable] = number(numeric(key)) }
        fun signed(value: Double?) = number(value).let { if (value != null && value > 0.0) "+$it" else it }
        values["battery_current_a"] = signed(VehicleKpiMapper.signedBatteryCurrent(numeric("charge_current_a")))
        values["battery_power_signed_kw"] = signed(VehicleKpiMapper.signedBatteryPower(numeric("battery_charge_power_kw"), numeric("battery_discharge_power_kw")))
        values["compressor_power_kw"] = number(VehicleKpiMapper.signedCompressorPower(numeric("ac_compressor_power_kw")))
        values["cell_voltage_delta_mv"] = VehicleKpiMapper.cellDeltaMv(numeric("battery_highest_cell_voltage_raw"),
            numeric("battery_lowest_cell_voltage_raw"))?.toString() ?: "n/a"
        val range = RemainingRangeResolver.resolve(ecMeanKwhPer100Km, numeric("cumulative_energy_kwh"), numeric("odometer_km"),
            numeric("battery_remaining_energy_kwh"), numeric("remaining_range_km"))
        values["range_km"] = number(range.rangeKm)
        values["average_consumption_kwh_per_100km"] = number(range.averageKwhPer100Km)
        (1..3).forEach { index -> values["perfume_${index}_percent"] = number(numeric("perfume_${index}_remaining_percent")?.takeIf { it in 0.0..100.0 }) }
        values["cell_voltage_delta_v"] = number(numeric("battery_highest_cell_voltage_raw")?.let { high ->
            numeric("battery_lowest_cell_voltage_raw")?.let { high - it } })
        val usedKeys = spec.allowedVariables.mapNotNull(aliases::get).toSet() +
            (if ("charging_summary" in spec.allowedVariables) setOf("battery_charge_power_kw", "charging_type", "charging_gun_type", "charge_gun_connected_raw", "charging_battery_device_state") else emptySet()) +
            (if (command == TelegramCommand.CHARGING) setOf("battery_remaining_energy_kwh") else emptySet()) +
            (if ("battery_power_signed_kw" in spec.allowedVariables) setOf("battery_charge_power_kw", "battery_discharge_power_kw") else emptySet()) +
            (if ("range_km" in spec.allowedVariables) setOf("cumulative_energy_kwh", "odometer_km", "battery_remaining_energy_kwh") else emptySet())
        values["last_data_time"] = time(observations.filter { it.fieldKey in usedKeys && usable(it) }
            .minByOrNull { Instant.parse(it.observedAt) }?.observedAt)
        values["vehicle_state"] = runtime["vehicle_state"] ?: "n/a"
        val type = resolveTelegramChargingType(fields["charging_type"]?.takeIf(::usable)?.valueText,
            fields["charging_gun_type"]?.takeIf(::usable)?.valueText)
        values["charging_summary"] = when (chargingActive) {
            false -> if (uk) "🔌 Не заряджається" else "🔌 Not charging"
            true -> "${if (uk) "🔌 Заряджається" else "🔌 Charging"}: ${formatTelegramChargeType(type, language)}\n" +
                "${if (uk) "⚡ Потужність" else "⚡ Power"}: ${numeric("battery_charge_power_kw")?.takeIf { it >= 0.0 }?.let { "+${number(it)}" } ?: "n/a"} ${if (uk) "кВт" else "kW"}"
            null -> if (uk) "🔌 Стан заряджання: невідомий" else "🔌 Charging state: unknown"
        }
        if (command == TelegramCommand.CHARGING) {
            values.putAll(charging)
            listOf("charge_step_summary", "charge_session_summary", "charge_forecast").forEach { key ->
                values[key] = if (chargingActive == true) charging[key].orEmpty() else ""
            }
            values["battery_power_kw"] = number(numeric("battery_charge_power_kw"))
            values["soc"] = number(numeric("soc"))
            values["charge_type"] = formatTelegramChargeType(type, language)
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
        val custom = TelegramCommands.templateOverride(command, saved)
        val selected = when {
            custom != null -> custom
            command == TelegramCommand.CHARGING -> TelegramCommands.chargingTemplate(language, chargingActive, values)
            command == TelegramCommand.TRIP && trip != null -> "🚗 {trip_status}\n" + TelegramBuiltInTemplates.tripSummaryTemplate(
                language, !trip.optBoolean("omit_current"), values
            ).substringAfter('\n')
            else -> default
        }
        val rendered = TelegramTemplateRenderer.render(selected, values, spec.allowedVariables)
        checkNotNull(rendered.text) { "Command template cannot render: ${rendered.errors}" }
        return rendered.text
    }
}
