package com.bydcollector.collector.data.normalized

import com.bydcollector.collector.direct.GbBatteryFrame

interface BatteryFrameCatalog {
    fun batteryFrameFields(includeHistory: Boolean): List<NormalizedFieldDefinition> = emptyList()
}

/** Separate from the scalar catalog: no GETs, BUSINESS dependencies or empty HA entities. */
internal object GbBatteryFields {
    private val voltages = List(GbBatteryFrame.MAX_COUNT) { index ->
        field("cell_voltage_" + (index + 1).toString().padStart(3, '0'),
            "Cell voltage " + (index + 1), "V", "voltage", "gb_43d_mv_to_v")
    }
    private val probes = List(GbBatteryFrame.MAX_COUNT) { index ->
        field("probe_temperature_" + (index + 1).toString().padStart(2, '0'),
            "Probe temperature " + (index + 1), "°C", "temperature", "gb_43c_minus_40")
    }
    val byKey = (voltages + probes).associateBy { it.fieldKey }

    private fun field(key: String, name: String, unit: String, deviceClass: String, normalizer: String) =
        NormalizedFieldDefinition(key, NormalizedCategory.BATTERY, NormalizedValueType.NUMBER,
            unit, name, deviceClass, "measurement", "sensor", listOf("gb_1039_9900001f_$key"), normalizer)

    fun fields(cells: Int, sensors: Int) = voltages.take(cells) + probes.take(sensors)

    fun decode(
        bytes: ByteArray, voltage: Boolean, count: Int, stamp: NormalizedSourceStamp,
        destination: MutableList<NormalizedObservation>
    ): String? {
        val group = GbBatteryFrame.payload(bytes, 0)
        val slots = if (voltage) 3 else 6
        val first = group * slots
        if (first >= count) return "group_out_of_range"
        val observed = normalizedIsoTime(stamp.wallMs)
        var invalid = 0
        for (slot in 0 until minOf(slots, count - first)) {
            val raw = if (voltage) GbBatteryFrame.millivolts(bytes, slot)
                else GbBatteryFrame.payload(bytes, 1 + slot)
            val field = if (voltage) voltages[first + slot] else probes[first + slot]
            val valid = if (voltage) raw < 0xfffe else raw < 0xfe
            if (!valid) invalid = invalid or (1 shl slot)
            val number = when {
                !valid -> null
                voltage -> raw / 1000.0
                else -> (raw - 40).toDouble()
            }
            destination += NormalizedObservation(field, NormalizedValue(NormalizedValueType.NUMBER, number = number),
                if (valid) NormalizedQuality.OK else NormalizedQuality.INVALID, null, field.sourceKeys.single(),
                observed, if (valid) null else "gb_invalid_raw_$raw", stamp)
        }
        return if (invalid == 0) null else "invalid_slot_mask_$invalid"
    }
}
