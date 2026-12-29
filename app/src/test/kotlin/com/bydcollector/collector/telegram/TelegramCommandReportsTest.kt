package com.bydcollector.collector.telegram

import com.bydcollector.collector.data.normalized.StoredNormalizedState
import com.bydcollector.collector.data.normalized.AuxVoltageSource
import org.json.JSONObject
import org.junit.Test
import kotlin.test.*

class TelegramCommandReportsTest {
    @Test fun reportAndTimestampFollowOnlyTheSelectedAuxInput() {
        val battery = observation("aux_voltage_v", 13.52)
        val supply = observation("aux_supply_voltage_v", 13.3, time = "2026-12-05T08:05:00Z")
        for (command in listOf(TelegramCommand.STATUS, TelegramCommand.STATUS_DETAILED, TelegramCommand.BATTERY)) {
            fun render(source: AuxVoltageSource, rows: List<StoredNormalizedState>) =
                TelegramCommandReports.render(command, "{battery_12v}|{last_data_time}", TelegramTemplateLanguage.EN,
                    TelegramCommands.defaults(), rows, null, emptyMap(), emptyMap(), null, 0, auxVoltageSource = source)
            val both = listOf(battery, supply)
            assertEquals("13.52|${TelegramCommandReports.time(battery.observedAt)}", render(AuxVoltageSource.BATTERY, both))
            assertEquals("13.3|${TelegramCommandReports.time(supply.observedAt)}", render(AuxVoltageSource.SUPPLY, both))
            assertEquals("n/a|n/a", render(AuxVoltageSource.SUPPLY, listOf(battery)))
        }
    }

    @Test fun detailedReportUsesKpiSignsCellDeltaAndConsumptionRangeInsteadOfRawOemRange() {
        val rows = mapOf("soc" to 77.0, "battery_soh_percent" to 98.0, "battery_remaining_energy_kwh" to 60.0,
            "battery_average_temp_raw" to 25.0, "inside_temp_c_raw" to 22.0,
            "battery_charge_power_kw" to 0.0, "battery_discharge_power_kw" to 2.0,
            "hv_battery_voltage_v" to 558.0, "charge_current_a" to 1.0, "ac_compressor_power_kw" to 0.9,
            "remaining_range_km" to 999.0, "battery_lowest_cell_voltage_raw" to 3.30,
            "battery_highest_cell_voltage_raw" to 3.32, "aux_voltage_v" to 13.1,
            "perfume_1_remaining_percent" to 90.0, "perfume_2_remaining_percent" to 80.0,
            "perfume_3_remaining_percent" to 70.0).map { (key, value) -> observation(key, value) }
        val report = TelegramCommandReports.render(TelegramCommand.STATUS_DETAILED, null, TelegramTemplateLanguage.EN,
            TelegramCommands.defaults(), rows, null, emptyMap(), emptyMap(), null, 0,
            chargingActive = false, ecMeanKwhPer100Km = 20.0, cellSourcesCompatible = true)
        assertTrue(report.contains("HV battery power: -2 kW"))
        assertTrue(report.contains("558 V / -1 A"))
        assertTrue(report.contains("Compressor: -0.9 kW"))
        assertTrue(report.contains("20 mV"))
        assertTrue(report.contains("20 kWh/100 km"))
        assertTrue(report.contains("300 km"))
        assertTrue(report.contains("90% / 80% / 70%"))
        assertFalse(report.contains("999"))
        val received = rows.filterNot { it.fieldKey in setOf("charge_current_a", "battery_charge_power_kw") } +
            observation("charge_current_a", -2.0) + observation("battery_charge_power_kw", 7.2)
        val positive = TelegramCommandReports.render(TelegramCommand.STATUS_DETAILED,
            "{battery_power_signed_kw}|{battery_current_a}|{compressor_power_kw}", TelegramTemplateLanguage.UK,
            TelegramCommands.defaults(), received, null, emptyMap(), emptyMap(), null, 0, chargingActive = true)
        assertEquals("+7.2|+2|-0.9", positive)
    }

    @Test fun chargingSummaryDistinguishesInactiveUnknownAndActiveWithoutInventingSections() {
        fun report(active: Boolean?, language: TelegramTemplateLanguage = TelegramTemplateLanguage.UK) =
            TelegramCommandReports.render(TelegramCommand.CHARGING, null, language, TelegramCommands.defaults(),
                listOf(observation("soc", 77.0), observation("battery_charge_power_kw", 7.2),
                    observation("charging_type", null).copy(valueText = "ac")),
                null, emptyMap(), emptyMap(), null, 0, chargingActive = active)
        val inactive = report(false)
        assertTrue(inactive.contains("Не заряджається"))
        assertFalse(inactive.contains("За крок"))
        assertFalse(inactive.contains("За сесію"))
        assertFalse(inactive.contains("Заряд до 100%"))
        assertFalse(inactive.contains("default"))
        assertFalse(inactive.contains("\n\n\n"))
        assertTrue(report(null).contains("невідомий"))
        val active = report(true)
        assertTrue(active.contains("AC (повільний)"))
        assertTrue(active.contains("+7.2 кВт"))
        assertTrue(report(true, TelegramTemplateLanguage.EN).contains("AC (slow)"))
        val custom = "Мій текст\n\n\n{charging_status}|{charge_type}|{charge_duration}"
        val renderedCustom = TelegramCommandReports.render(TelegramCommand.CHARGING, custom, TelegramTemplateLanguage.UK,
            TelegramCommands.defaults(), emptyList(), null, emptyMap(), emptyMap(), null, 0, chargingActive = false)
        assertTrue(renderedCustom.startsWith("Мій текст\n\n\n"))
        val soc = observation("soc", 77.0, time = "2026-12-05T08:02:00Z")
        val power = observation("battery_charge_power_kw", 7.2, time = "2026-12-05T08:03:00Z")
        val energy = observation("battery_remaining_energy_kwh", 60.0, time = "2026-12-05T08:04:00Z")
        fun timed(active: Boolean, template: String? = null) =
            TelegramCommandReports.render(TelegramCommand.CHARGING, template, TelegramTemplateLanguage.EN,
                TelegramCommands.defaults(), listOf(soc, power, energy), null, emptyMap(), emptyMap(), null, 0,
                chargingActive = active).substringAfterLast("Data as of: ")
        assertEquals(TelegramCommandReports.time(power.observedAt), timed(true))
        assertEquals(TelegramCommandReports.time(soc.observedAt), timed(false))
        assertEquals("77|" + TelegramCommandReports.time(soc.observedAt), timed(true, "{soc}|{last_data_time}"))
        assertEquals("n/a", timed(true, "{last_data_time}"))
    }

    @Test fun editedNamesDoNotTurnExactStockTextIntoACustomTemplate() {
        assertEquals("", TelegramCommands.templateOverride(TelegramCommand.STATUS_DETAILED, ""))
        assertEquals("", TelegramCommands.templateOverride(TelegramCommand.HELP, ""))
        val old = "🚗 Vehicle: {vehicle_state}\n🔋 SOC: {soc}%\n⚡ Remaining energy: {remaining_energy_kwh} kWh\n🛣️ Range: {range_km} km\n🔌 12 V battery: {battery_12v} V\n🕒 Data as of: {last_data_time}"
        val changed = TelegramCommands.defaults() + (TelegramCommand.STATUS to TelegramCommandConfig(true, "my_car", old))
        val migrated = TelegramCommands.decode(TelegramCommands.encode(changed))
        assertEquals("my_car", migrated.getValue(TelegramCommand.STATUS).name)
        assertNull(migrated.getValue(TelegramCommand.STATUS).template)
        val custom = old + " "
        val preserved = TelegramCommands.decode(TelegramCommands.encode(changed +
            (TelegramCommand.STATUS to TelegramCommandConfig(true, "my_car", custom))))
        assertEquals(custom, preserved.getValue(TelegramCommand.STATUS).template)
        val rendered = TelegramCommandReports.render(TelegramCommand.STATUS, old, TelegramTemplateLanguage.UK,
            migrated, emptyList(), null, emptyMap(), emptyMap(), null, 0, chargingActive = false)
        assertTrue(rendered.contains("Не заряджається"))
    }

    private fun observation(key: String, value: Double?, quality: String = "OK", time: String = "2026-12-05T08:00:00Z") =
        StoredNormalizedState(key, "battery", "number", null, value, null, quality, null, null, "source", time, time)

    @Test fun reportUsesStoredTimeAndSignedCurrentWithoutConvertingMissingValuesToZero() {
        val report = TelegramCommandReports.render(TelegramCommand.BATTERY, "{soc}|{soh}|{battery_current_a}|{last_data_time}",
            TelegramTemplateLanguage.UK, TelegramCommands.defaults(), listOf(observation("soc", 50.0),
                observation("charge_current_a", 0.8, time = "2026-12-05T08:03:00Z"),
                observation("battery_soh_percent", 0.0, "INVALID", "2026-12-05T08:06:00Z")),
            null, emptyMap(), emptyMap(), null, 0)
        assertTrue(report.startsWith("50|n/a|-0.8|"))
        assertEquals(TelegramCommandReports.time("2026-12-05T08:03:00Z"), report.substringAfterLast('|'))
    }

    @Test fun commandReportDoesNotDuplicateCurrentBlockForFirstReportAndHelpUsesEditedNames() {
        val values = TelegramCommands.spec(TelegramCommand.TRIP, TelegramTemplateLanguage.EN).allowedVariables.associateWith { "n/a" }
        val trip = JSONObject().put("variables", JSONObject(values)).put("omit_current", true).put("completed", true)
        val report = TelegramCommandReports.render(TelegramCommand.TRIP, null, TelegramTemplateLanguage.EN,
            TelegramCommands.defaults(), emptyList(), trip, emptyMap(), emptyMap(), null, 0)
        assertTrue(report.contains("Entire trip"))
        assertFalse(report.contains("Current stop"))
        assertFalse(report.contains("incl."))
        assertFalse(TelegramCommandReports.render(TelegramCommand.TRIP, null, TelegramTemplateLanguage.EN,
            TelegramCommands.defaults(), emptyList(), null, emptyMap(), emptyMap(), null, 0).contains("incl."))
        val custom = TelegramBuiltInTemplates.defaultTemplate(TelegramEventType.TRIP_SUMMARY, TelegramTemplateLanguage.EN) + " "
        val customReport = TelegramCommandReports.render(TelegramCommand.TRIP, custom, TelegramTemplateLanguage.EN,
            TelegramCommands.defaults(), emptyList(), trip, emptyMap(), emptyMap(), null, 0)
        assertTrue(customReport.contains("Current stop"))
        assertTrue(customReport.endsWith(" "))
        val commands = TelegramCommands.defaults() + (TelegramCommand.STATUS to TelegramCommandConfig(true, "car"))
        val help = TelegramCommandReports.render(TelegramCommand.HELP, null, TelegramTemplateLanguage.EN,
            commands, emptyList(), null, emptyMap(), emptyMap(), null, 0)
        assertEquals("/car — Vehicle status", help)
    }
}
