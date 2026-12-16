package com.bydcollector.collector.telegram

import com.bydcollector.collector.data.normalized.StoredNormalizedState
import com.bydcollector.collector.data.normalized.AuxVoltageSource
import com.bydcollector.collector.service.TelegramLocationSnapshot
import com.bydcollector.collector.ui.VehicleKpiMapper
import com.bydcollector.collector.data.energy.RemainingRangeResolver
import com.bydcollector.collector.data.energy.RangeSource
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
        ecMeanKwhPer100Km: Double? = null, auxVoltageSource: AuxVoltageSource = AuxVoltageSource.BATTERY,
        powerObservedAtMs: Long? = null, chargingObservedAtMs: Long? = null,
        forecast: ChargingEtaResult? = null, cellSourcesCompatible: Boolean = false): String {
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
        val deltaMv = if (cellSourcesCompatible) VehicleKpiMapper.cellDeltaMv(
            numeric("battery_highest_cell_voltage_raw"), numeric("battery_lowest_cell_voltage_raw")) else null
        values["cell_voltage_delta_mv"] = deltaMv?.toString() ?: "n/a"
        values["cell_voltage_delta_v"] = number(deltaMv?.div(1000.0))
        val range = RemainingRangeResolver.resolve(ecMeanKwhPer100Km, numeric("cumulative_energy_kwh"), numeric("odometer_km"),
            numeric("battery_remaining_energy_kwh"), numeric("remaining_range_km"))
        values["range_km"] = number(range.rangeKm)
        values["average_consumption_kwh_per_100km"] = number(range.averageKwhPer100Km)
        (1..3).forEach { index -> values["perfume_${index}_percent"] = number(numeric("perfume_${index}_remaining_percent")?.takeIf { it in 0.0..100.0 }) }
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
        if ("last_data_time" in spec.allowedVariables) {
            // The selected text includes only the sections emitted for this charging state.
            val visible = TelegramTemplateParser.parse(selected).tokens
                .filterIsInstance<TelegramTemplateToken.Variable>().map { it.name }.toSet()
            fun present(name: String) = values[name]?.let { it.isNotBlank() && it != "n/a" && it != "—" } == true
            val times = mutableListOf<Instant>()
            fun addTime(ms: Long?) { if (ms != null && ms > 0L) times += Instant.ofEpochMilli(ms) }
            fun addField(key: String) {
                val field = fields[key] ?: return
                if (field.quality == "OK") times += Instant.parse(field.observedAt)
            }
            fun addType() {
                if (type != ChargingType.AC && type != ChargingType.DC) return
                for (key in listOf("charging_type", "charging_gun_type")) {
                    val label = fields[key]?.valueText
                    val resolved = if (key == "charging_type") resolveTelegramChargingType(label, null)
                        else resolveTelegramChargingType(null, label)
                    if (resolved == type) addField(key)
                }
            }
            fun addProgress(prefix: String) {
                if (present("${prefix}_added_percent")) addField("soc")
                if (present("${prefix}_added_kwh")) addField("battery_remaining_energy_kwh")
                if (present("${prefix}_duration")) addTime(chargingObservedAtMs)
            }
            for (name in visible) {
                if (!present(name)) continue
                when (name) {
                    "vehicle_state" -> addTime(powerObservedAtMs)
                    "range_km", "average_consumption_kwh_per_100km" -> {
                        // EC is a historical mean. Its cache refresh is not a vehicle observation.
                        if (range.source == RangeSource.LIFETIME_COUNTERS) {
                            addField("cumulative_energy_kwh")
                            addField("odometer_km")
                        }
                        if (name == "range_km") addField(if (range.source == RangeSource.OEM)
                            "remaining_range_km" else "battery_remaining_energy_kwh")
                    }
                    "cell_voltage_delta_mv", "cell_voltage_delta_v" -> {
                        addField("battery_highest_cell_voltage_raw")
                        addField("battery_lowest_cell_voltage_raw")
                    }
                    "battery_power_signed_kw" -> addField(if ((numeric("battery_charge_power_kw") ?: 0.0) > 0.05)
                        "battery_charge_power_kw" else "battery_discharge_power_kw")
                    "charging_summary" -> {
                        addTime(chargingObservedAtMs)
                        if (chargingActive == true) {
                            addType()
                            if (numeric("battery_charge_power_kw")?.let { it >= 0.0 } == true) addField("battery_charge_power_kw")
                        }
                    }
                    "charging_status", "charge_duration", "charge_step_duration" -> addTime(chargingObservedAtMs)
                    "charge_type" -> addType()
                    "cable_status" -> addField("charge_gun_connected_raw")
                    "battery_power_kw" -> addField("battery_charge_power_kw")
                    "charge_step_added_percent", "charge_added_percent" -> addField("soc")
                    "charge_step_added_kwh", "charge_added_kwh" -> addField("battery_remaining_energy_kwh")
                    "charge_step_summary" -> addProgress("charge_step")
                    "charge_session_summary" -> addProgress("charge")
                    "charge_time_to_full" -> addTime(forecast?.sourceObservedAtWallMs ?: forecast?.measuredAtWallMs)
                    "charge_forecast", "charge_full_time" -> {
                        addTime(forecast?.sourceObservedAtWallMs)
                        addTime(forecast?.measuredAtWallMs)
                    }
                    else -> aliases[name]?.let(::addField)
                }
            }
            if (command == TelegramCommand.CHARGING && custom == null) addTime(chargingObservedAtMs)
            values["last_data_time"] = time(times.maxOrNull()?.toString())
        }
        val rendered = TelegramTemplateRenderer.render(selected, values, spec.allowedVariables)
        checkNotNull(rendered.text) { "Command template cannot render: ${rendered.errors}" }
        return rendered.text
    }
}
