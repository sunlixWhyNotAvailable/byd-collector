package com.bydcollector.collector.telegram

import com.bydcollector.collector.data.normalized.StoredNormalizedState
import org.json.JSONObject
import org.junit.Test
import kotlin.test.*

class TelegramCommandReportsTest {
    private fun observation(key: String, value: Double?, quality: String = "OK", time: String = "2026-12-05T08:00:00Z") =
        StoredNormalizedState(key, "battery", "number", null, value, null, quality, null, null, "source", time, time)

    @Test fun reportUsesStoredTimeAndSignedCurrentWithoutConvertingMissingValuesToZero() {
        val report = TelegramCommandReports.render(TelegramCommand.BATTERY, "{soc}|{soh}|{battery_current_a}|{last_data_time}",
            TelegramTemplateLanguage.UK, TelegramCommands.defaults(), listOf(observation("soc", 50.0),
                observation("charge_current_a", 0.8), observation("battery_soh_percent", 0.0, "INVALID")),
            null, emptyMap(), emptyMap(), null, 0)
        assertTrue(report.startsWith("50|n/a|-0.8|"))
        assertFalse(report.endsWith("n/a"))
    }

    @Test fun commandReportDoesNotDuplicateCurrentBlockForFirstReportAndHelpUsesEditedNames() {
        val values = TelegramCommands.spec(TelegramCommand.TRIP, TelegramTemplateLanguage.EN).allowedVariables.associateWith { "n/a" }
        val trip = JSONObject().put("variables", JSONObject(values)).put("omit_current", true).put("completed", true)
        val report = TelegramCommandReports.render(TelegramCommand.TRIP, null, TelegramTemplateLanguage.EN,
            TelegramCommands.defaults(), emptyList(), trip, emptyMap(), emptyMap(), null, 0)
        assertTrue(report.contains("Total statistics"))
        assertFalse(report.contains("Current statistics"))
        val commands = TelegramCommands.defaults() + (TelegramCommand.STATUS to TelegramCommandConfig(true, "car"))
        val help = TelegramCommandReports.render(TelegramCommand.HELP, null, TelegramTemplateLanguage.EN,
            commands, emptyList(), null, emptyMap(), emptyMap(), null, 0)
        assertEquals("/car — Vehicle status", help)
    }
}
