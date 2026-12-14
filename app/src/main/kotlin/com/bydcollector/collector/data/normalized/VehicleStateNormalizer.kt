package com.bydcollector.collector.data.normalized

import com.bydcollector.collector.data.direct.DirectFidRegistry
import com.bydcollector.collector.data.direct.DirectValueDecoders
import com.bydcollector.collector.data.local.PollReading
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.Locale

//converts raw BYD collector readings into stable semantic fields for dashboard, mqtt, and influx
class VehicleStateNormalizer(
    private val catalog: List<NormalizedFieldDefinition> = NormalizedFieldCatalog.fields,
    private val directFloatSourceKeys: Set<String> = DirectFidRegistry.entries
        .filter { it.tx == DirectFidRegistry.TX_GET_FLOAT }
        .map { it.key }
        .toSet()
) {
    private val telemetryFields = catalog.filter {
        it.category != NormalizedCategory.LOCATION && it.normalizerId != "power_session_energy"
    }
    private val fieldIndicesBySource = buildMap<String, MutableList<Int>> {
        telemetryFields.forEachIndexed { index, field ->
            field.sourceKeys.forEach { source -> getOrPut(source) { mutableListOf() }.add(index) }
        }
    }

    fun normalize(
        pollId: Long,
        observedAt: String,
        readings: List<PollReading>
    ): List<NormalizedObservation> {
        val byKey = readings.associateBy { it.rawKey }
        return telemetryFields.map { field ->
            normalizeField(field, byKey, pollId, observedAt)
        }
    }

    private fun normalizeField(
        field: NormalizedFieldDefinition,
        byKey: Map<String, PollReading>,
        pollId: Long,
        observedAt: String
    ): NormalizedObservation {
        if (field.normalizerId == "charging_time_remaining_hh_mm_ss") {
            val result = normalizeChargingTimeRemaining(field, byKey)
            return observation(
                field = field,
                pollId = pollId,
                observedAt = observedAt,
                sourceKey = field.sourceKeys.joinToString("+"),
                quality = result.quality,
                value = result.value
            )
        }
        if (field.normalizerId in DERIVED_HV_POWER_NORMALIZERS) {
            //derives hv power from voltage/current because the charge-power source does not represent discharge
            val result = when (field.normalizerId) {
                "derived_signed_hv_power_kw" -> normalizeDerivedHvPower(byKey, split = null)
                "derived_hv_charge_power_kw" -> normalizeDerivedHvPower(byKey, split = "charge")
                "derived_hv_discharge_power_kw" -> normalizeDerivedHvPower(byKey, split = "discharge")
                else -> NormalizedResult(NormalizedQuality.UNSUPPORTED, emptyValue(field.valueType))
            }
            return observation(
                field = field,
                pollId = pollId,
                observedAt = observedAt,
                sourceKey = DERIVED_HV_POWER_SOURCE_KEY,
                quality = result.quality,
                value = result.value,
                reason = result.reason
            )
        }

        var firstPresentObservation: NormalizedObservation? = null

        for (sourceKey in field.sourceKeys) {
            if (!byKey.containsKey(sourceKey)) {
                continue
            }

            val (quality, value) = normalizeValue(field, byKey[sourceKey])
            val candidate = observation(
                field = field,
                pollId = pollId,
                observedAt = observedAt,
                sourceKey = sourceKey,
                quality = quality,
                value = value
            )
            if (quality == NormalizedQuality.OK) {
                return candidate
            }
            //preserves the first present bad source so diagnostics can distinguish invalid from missing
            if (firstPresentObservation == null) {
                firstPresentObservation = candidate
            }
        }

        return firstPresentObservation ?: observation(
            field = field,
            pollId = pollId,
            observedAt = observedAt,
            sourceKey = null,
            quality = NormalizedQuality.MISSING,
            value = emptyValue(field.valueType)
        )
    }

    private fun normalizeValue(
        field: NormalizedFieldDefinition,
        reading: PollReading?
    ): Pair<NormalizedQuality, NormalizedValue> {
        if (reading == null) {
            return NormalizedQuality.MISSING to emptyValue(field.valueType)
        }
        if (field.fieldKey == "max_discharge_power_allow_kw" && reading.rawValue != null) {
            val raw = parseInteger(reading.rawValue)
            val source = DirectFidRegistry.entries.first { it.key == "statistic_1014_877658120_5" }
            // Keep the legacy raw field untouched, but never scale known native error sentinels into kW.
            if (raw == null || DirectValueDecoders.decode(source, raw) == null) {
                return NormalizedQuality.INVALID to emptyValue(field.valueType)
            }
        }
        if (field.fieldKey == "ac_compressor_power_kw" && reading.rawValue != null) {
            val raw = parseInteger(reading.rawValue)
            val source = DirectFidRegistry.entries.first { it.key == "power_compressor_consume_power" }
            if (raw == null || DirectValueDecoders.decode(source, raw) == null) {
                return NormalizedQuality.INVALID to emptyValue(field.valueType)
            }
        }
        return when (field.normalizerId) {
            "percent_0_100" -> normalizeNumber(field, rawOnly(reading)) { it in 0.0..100.0 }
            "number_non_negative" -> normalizeNumber(field, rawOnly(reading)) { it >= 0.0 }
            "number_raw" -> normalizeNumber(field, rawOnly(reading)) { true }
            "decoded_percent_0_100" -> normalizeDecodedNumber(field, reading) { it in 0.0..100.0 }
            "decoded_speed_kmh" -> normalizeDecodedNumber(field, reading) { it in 0.0..350.0 }
            "decoded_current_a" -> normalizeDecodedNumber(field, reading, isValid = ::validHvCurrent)
            "decoded_voltage_v" -> normalizeDecodedNumber(field, reading, isValid = ::validHvVoltage)
            "decoded_number_non_negative" -> normalizeDecodedNumber(field, reading) { it >= 0.0 }
            "ac_wind_level_0_7" -> normalizeDecodedNumber(field, reading) { it in 0.0..7.0 && it == it.toInt().toDouble() }
            "decoded_number_deci_non_negative" -> normalizeDecodedNumber(field, reading, scale = 0.1) { it >= 0.0 }
            "decoded_number_raw" -> normalizeDecodedNumber(field, reading) { true }
            "raw_number_deci_non_negative" -> normalizeNumber(field, rawOnly(reading), scale = 0.1) { it >= 0.0 }
            "raw_number_milli_non_negative" -> normalizeNumber(field, rawOnly(reading), scale = 0.001) { it >= 0.0 }
            "raw_number_kpa_non_negative" -> normalizeNumber(field, rawOnly(reading)) { it in 0.0..1000.0 }
            "raw_integer_enum_0_1_2_4" -> normalizeRawIntegerEnum(rawOnly(reading), SUNROOF_POSITION_CODES)
            "raw_temperature_c" -> normalizeNumber(field, rawOnly(reading)) { it in -50.0..100.0 }
            "raw_temp_c_offset_40" -> normalizeNumber(field, rawOnly(reading), offset = -40.0) { it in -50.0..100.0 }
            "zero_closed_nonzero_open",
            "zero_false_nonzero_true",
            "nonzero_true" -> normalizeBoolean(field, rawOnly(reading))
            "door_lock_state_locked" -> normalizeDoorLockState(rawOnly(reading))
            "charging_gun_connected_openapi" -> normalizeMappedBoolean(rawOnly(reading), CHARGING_GUN_CONNECTED)
            "charging_gun_type_openapi" -> normalizeEnumText(rawOnly(reading), CHARGING_GUN_TYPE)
            "charging_type_openapi" -> normalizeEnumText(rawOnly(reading), CHARGING_TYPE)
            "charging_battery_device_state_openapi" -> normalizeEnumText(rawOnly(reading), CHARGING_BATTERY_DEVICE_STATE)
            "strict_binary_flag" -> normalizeMappedBoolean(rawOnly(reading), STRICT_BINARY_FLAG)
            "charger_connected_openapi" -> normalizeMappedBoolean(rawOnly(reading), CHARGER_CONNECTED)
            "gearbox_auto_mode_openapi" -> normalizeEnumText(rawOnly(reading), GEARBOX_AUTO_MODE)
            "tyre_pressure_state_openapi" -> normalizeEnumText(rawOnly(reading), TYRE_PRESSURE_STATE)
            "decoded_bool_nonzero_true",
            "decoded_zero_false_nonzero_true" -> normalizeBoolean(field, decodedPreferred(reading))
            else -> NormalizedQuality.UNSUPPORTED to emptyValue(field.valueType)
        }
    }

    private fun validHvCurrent(value: Double) = value.isFinite() && value in -1000.0..1000.0
    private fun validHvVoltage(value: Double) = value.isFinite() && value in 0.0..1000.0

    private fun normalizeDerivedHvPower(
        byKey: Map<String, PollReading>,
        split: String?
    ): NormalizedResult {
        val voltageReading = byKey[HV_BATTERY_VOLTAGE_SOURCE_KEY]
        val currentReading = byKey[HV_BATTERY_CURRENT_SOURCE_KEY]
        if (voltageReading == null || currentReading == null) {
            return NormalizedResult(NormalizedQuality.MISSING, emptyValue(NormalizedValueType.NUMBER))
        }
        if (hasRawWithoutDecodedFloat(voltageReading) || hasRawWithoutDecodedFloat(currentReading)) {
            return NormalizedResult(
                NormalizedQuality.INVALID,
                emptyValue(NormalizedValueType.NUMBER),
                "raw_float_without_decoded_desc"
            )
        }

        val voltage = parseNumber(decodedPreferred(voltageReading))
        val current = parseNumber(decodedPreferred(currentReading))
        if (voltage == null || !validHvVoltage(voltage) || current == null || !validHvCurrent(current)) {
            return NormalizedResult(NormalizedQuality.INVALID, emptyValue(NormalizedValueType.NUMBER),
                if (voltage == null || !validHvVoltage(voltage)) "invalid_hv_voltage" else "invalid_hv_current")
        }

        val signed = stableDouble(voltage * current / 1000.0)
        val number = when (split) {
            "charge" -> maxOf(0.0, -signed)
            "discharge" -> maxOf(0.0, signed)
            else -> signed
        }
        return NormalizedResult(
            quality = NormalizedQuality.OK,
            value = NormalizedValue(
                type = NormalizedValueType.NUMBER,
                number = stableDouble(number)
            )
        )
    }

    private fun normalizeDoorLockState(rawValue: String?): Pair<NormalizedQuality, NormalizedValue> {
        if (rawValue == null) {
            return NormalizedQuality.MISSING to emptyValue(NormalizedValueType.BOOLEAN)
        }
        val state = parseInteger(rawValue)
        if (state == null) {
            return NormalizedQuality.INVALID to emptyValue(NormalizedValueType.BOOLEAN)
        }
        return when (state) {
            1 -> NormalizedQuality.OK to NormalizedValue(
                type = NormalizedValueType.BOOLEAN,
                bool = false
            )
            2 -> NormalizedQuality.OK to NormalizedValue(
                type = NormalizedValueType.BOOLEAN,
                bool = true
            )
            0 -> NormalizedQuality.MISSING to emptyValue(NormalizedValueType.BOOLEAN)
            else -> NormalizedQuality.INVALID to emptyValue(NormalizedValueType.BOOLEAN)
        }
    }

    fun normalizeSparse(
        inputs: Map<String, NormalizedSourceInput>,
        affectedSourceKeys: Set<String>
    ): List<NormalizedObservation> {
        if (affectedSourceKeys.isEmpty()) return emptyList()
        val affectedFields = affectedSourceKeys.asSequence()
            .flatMap { fieldIndicesBySource[it].orEmpty().asSequence() }
            .distinct().sorted().map(telemetryFields::get).toList()
        val readings = buildMap {
            affectedFields.forEach { field -> field.sourceKeys.forEach { key ->
                inputs[key]?.let { put(key, it.reading) }
            } }
        }
        return affectedFields.asSequence()
            .mapNotNull { field ->
                val composite = field.normalizerId == "charging_time_remaining_hh_mm_ss" ||
                    field.normalizerId in DERIVED_HV_POWER_NORMALIZERS
                if (composite && field.sourceKeys.any { it !in inputs }) return@mapNotNull null
                val provisional = normalizeField(field, readings, 0L, Instant.EPOCH.toString())
                val contributorKeys = if (composite) {
                    field.sourceKeys
                } else {
                    listOfNotNull(provisional.sourceKey)
                }
                val contributors = contributorKeys.mapNotNull(inputs::get)
                if (contributors.size != contributorKeys.size || contributors.isEmpty()) return@mapNotNull null
                if (composite && contributors.any { it.stamp.bootId != contributors.first().stamp.bootId }) {
                    return@mapNotNull null
                }
                val latest = contributors.maxWith(compareBy<NormalizedSourceInput> { it.stamp.elapsedMs }
                    .thenBy { it.stamp.wallMs }).stamp
                val stamp = if (composite) {
                    val sources = contributorKeys.associateWith { inputs.getValue(it).stamp }
                    latest.copy(
                        identity = buildString {
                            append("derived:${field.fieldKey}:")
                            sources.forEach { (key, source) ->
                                append("${key.length}:$key:${source.identity.length}:${source.identity};")
                            }
                        },
                        generatorId = null,
                        sequence = null,
                        sourceEpoch = null,
                        contributors = sources
                    )
                } else latest
                val pollIds = contributors.mapNotNull { it.sourcePollId }.distinct()
                val result = if (composite && contributors.any {
                        !it.stamp.compatibleContributor(contributors.first().stamp)
                    }) provisional.copy(value = emptyValue(field.valueType), quality = NormalizedQuality.MISSING,
                        reason = "incompatible_source_owner") else provisional
                result.copy(
                    sourcePollId = pollIds.singleOrNull()
                        ?.takeIf { contributors.all { input -> input.sourcePollId == it } },
                    observedAt = Instant.ofEpochMilli(stamp.wallMs).toString(),
                    sourceStamp = stamp
                )
            }
            .toList()
    }

    private fun normalizeChargingTimeRemaining(
        field: NormalizedFieldDefinition,
        byKey: Map<String, PollReading>
    ): NormalizedResult {
        val hourReading = byKey[field.sourceKeys[0]]
        val minuteReading = byKey[field.sourceKeys[1]]
        if (hourReading?.rawValue == null || minuteReading?.rawValue == null) {
            return NormalizedResult(NormalizedQuality.MISSING, emptyValue(field.valueType))
        }
        val hours = parseInteger(hourReading.rawValue)?.takeIf { it in 0..254 }
        val minutes = parseInteger(minuteReading.rawValue)?.takeIf { it in 0..59 }
        if (hours == null || minutes == null) {
            return NormalizedResult(NormalizedQuality.INVALID, emptyValue(field.valueType))
        }
        return NormalizedResult(
            NormalizedQuality.OK,
            NormalizedValue(
                type = NormalizedValueType.TEXT,
                text = String.format(Locale.US, "%02d:%02d:00", hours, minutes)
            )
        )
    }

    private fun normalizeMappedBoolean(
        rawValue: String?,
        mapping: Map<Int, Boolean>
    ): Pair<NormalizedQuality, NormalizedValue> {
        if (rawValue == null) {
            return NormalizedQuality.MISSING to emptyValue(NormalizedValueType.BOOLEAN)
        }
        val value = parseInteger(rawValue)?.let(mapping::get)
            ?: return NormalizedQuality.INVALID to emptyValue(NormalizedValueType.BOOLEAN)
        return NormalizedQuality.OK to NormalizedValue(
            type = NormalizedValueType.BOOLEAN,
            bool = value
        )
    }

    private fun normalizeEnumText(
        rawValue: String?,
        mapping: Map<Int, String>
    ): Pair<NormalizedQuality, NormalizedValue> {
        if (rawValue == null) {
            return NormalizedQuality.MISSING to emptyValue(NormalizedValueType.TEXT)
        }
        val value = parseInteger(rawValue)?.let(mapping::get)
            ?: return NormalizedQuality.INVALID to emptyValue(NormalizedValueType.TEXT)
        return NormalizedQuality.OK to NormalizedValue(
            type = NormalizedValueType.TEXT,
            text = value
        )
    }

    private fun normalizeRawIntegerEnum(
        rawValue: String?,
        accepted: Set<Int>
    ): Pair<NormalizedQuality, NormalizedValue> {
        if (rawValue == null) {
            return NormalizedQuality.MISSING to emptyValue(NormalizedValueType.NUMBER)
        }
        val value = parseInteger(rawValue)?.takeIf(accepted::contains)
            ?: return NormalizedQuality.INVALID to emptyValue(NormalizedValueType.NUMBER)
        return NormalizedQuality.OK to NormalizedValue(
            type = NormalizedValueType.NUMBER,
            number = value.toDouble()
        )
    }

    private fun normalizeDecodedNumber(
        field: NormalizedFieldDefinition,
        reading: PollReading?,
        scale: Double = 1.0,
        isValid: (Double) -> Boolean
    ): Pair<NormalizedQuality, NormalizedValue> {
        //rejects float raw-only values because direct float reads are meaningful only after helper decoding
        if (hasRawWithoutDecodedFloat(reading)) {
            return NormalizedQuality.INVALID to emptyValue(field.valueType)
        }
        return normalizeNumber(field, decodedPreferred(reading), scale = scale, isValid = isValid)
    }

    private fun decodedPreferred(reading: PollReading?): String? {
        return reading?.descValue?.trim()?.takeIf { it.isNotEmpty() }
            ?: reading?.rawValue?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun rawOnly(reading: PollReading?): String? {
        return reading?.rawValue
    }

    private fun hasRawWithoutDecodedFloat(reading: PollReading?): Boolean {
        if (reading == null) return false
        val hasRaw = reading.rawValue?.trim()?.isNotEmpty() == true
        val hasDecoded = reading.descValue?.trim()?.isNotEmpty() == true
        return hasRaw && !hasDecoded && reading.rawKey in directFloatSourceKeys
    }

    private fun normalizeNumber(
        field: NormalizedFieldDefinition,
        rawValue: String?,
        scale: Double = 1.0,
        offset: Double = 0.0,
        isValid: (Double) -> Boolean
    ): Pair<NormalizedQuality, NormalizedValue> {
        if (rawValue == null) {
            return NormalizedQuality.MISSING to emptyValue(field.valueType)
        }
        val number = parseNumber(rawValue)?.let { stableDouble(it * scale + offset) }
        if (number == null || !isValid(number)) {
            return NormalizedQuality.INVALID to emptyValue(field.valueType)
        }
        return NormalizedQuality.OK to NormalizedValue(
            type = NormalizedValueType.NUMBER,
            number = stableDouble(number)
        )
    }

    private fun normalizeBoolean(
        field: NormalizedFieldDefinition,
        rawValue: String?
    ): Pair<NormalizedQuality, NormalizedValue> {
        if (rawValue == null) {
            return NormalizedQuality.MISSING to emptyValue(field.valueType)
        }
        val number = parseNumber(rawValue)
        if (number == null) {
            return NormalizedQuality.INVALID to emptyValue(field.valueType)
        }
        return NormalizedQuality.OK to NormalizedValue(
            type = NormalizedValueType.BOOLEAN,
            bool = number != 0.0
        )
    }

    private fun parseNumber(rawValue: String?): Double? {
        val parsed = rawValue
            ?.trim()
            ?.replace(',', '.')
            ?.takeIf { it.isNotEmpty() }
            ?.toDoubleOrNull()
            ?: return null
        return parsed.takeIf { !it.isNaN() && !it.isInfinite() }
    }

    private fun parseInteger(rawValue: String?): Int? {
        val number = parseNumber(rawValue) ?: return null
        val integer = number.toInt()
        return integer.takeIf { number == integer.toDouble() }
    }

    private fun stableDouble(value: Double): Double {
        if (!value.isFinite()) return value
        val rounded = BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP).toDouble()
        // Preserve Formatter's signed zero without its string allocation/parse cycle.
        return if (rounded == 0.0) Math.copySign(0.0, value) else rounded
    }

    private fun observation(
        field: NormalizedFieldDefinition,
        pollId: Long,
        observedAt: String,
        sourceKey: String?,
        quality: NormalizedQuality,
        value: NormalizedValue,
        reason: String? = null
    ): NormalizedObservation {
        return NormalizedObservation(
            field = field,
            value = value,
            quality = quality,
            sourcePollId = pollId,
            sourceKey = sourceKey,
            observedAt = observedAt,
            reason = reason
        )
    }

    private fun emptyValue(type: NormalizedValueType): NormalizedValue {
        return NormalizedValue(type = type)
    }

    private data class NormalizedResult(
        val quality: NormalizedQuality,
        val value: NormalizedValue,
        val reason: String? = null
    )

    private companion object {
        const val HV_BATTERY_VOLTAGE_SOURCE_KEY = "charging_charge_battery_volt"
        const val HV_BATTERY_CURRENT_SOURCE_KEY = "charging_charge_current"
        const val DERIVED_HV_POWER_SOURCE_KEY =
            "$HV_BATTERY_VOLTAGE_SOURCE_KEY+$HV_BATTERY_CURRENT_SOURCE_KEY"
        val DERIVED_HV_POWER_NORMALIZERS = setOf(
            "derived_signed_hv_power_kw",
            "derived_hv_charge_power_kw",
            "derived_hv_discharge_power_kw"
        )
        val GEARBOX_AUTO_MODE = mapOf(
            1 to "P",
            2 to "R",
            3 to "N",
            4 to "D",
            5 to "M",
            6 to "S"
        )
        val SUNROOF_POSITION_CODES = setOf(0, 1, 2, 4)
        val TYRE_PRESSURE_STATE = mapOf(
            0 to "normal",
            1 to "overpressure",
            2 to "underpressure"
        )
        val CHARGING_GUN_CONNECTED = mapOf(
            1 to false,
            2 to true,
            3 to true,
            4 to true,
            5 to true
        )
        val CHARGING_GUN_TYPE = mapOf(
            1 to "none",
            2 to "ac",
            3 to "dc",
            4 to "ac_dc",
            5 to "vtol"
        )
        val CHARGING_TYPE = mapOf(
            1 to "default",
            2 to "ac",
            3 to "vtog",
            4 to "gb_dc",
            5 to "gb_non_dc"
        )
        val CHARGING_BATTERY_DEVICE_STATE = mapOf(
            0 to "ready",
            1 to "charging",
            2 to "finished",
            3 to "discharg",
            4 to "charg_terminate",
            5 to "breakdown_c10",
            6 to "breakdown_charging_gun",
            7 to "breakdown_charger",
            8 to "breakdown_ac",
            9 to "schedule",
            10 to "discharg_cbu",
            11 to "timeout",
            12 to "discharg_finish",
            13 to "charging_pause"
        )
        val STRICT_BINARY_FLAG = mapOf(0 to false, 1 to true)
        val CHARGER_CONNECTED = mapOf(0 to false, 1 to true)
    }
}
