package com.bydcollector.collector.telegram

import org.json.JSONObject
import org.junit.Test
import kotlin.test.*

class TelegramCommandsTest {
    @Test fun activationIntervalsExcludeEarlierMessagesAndDisabledGaps() {
        val periods = "[{\"start\":1000,\"end\":2000},{\"start\":3000}]"
        assertFalse(TelegramCommandActivation.allowed(periods, 999))
        assertTrue(TelegramCommandActivation.allowed(periods, 1000))
        assertFalse(TelegramCommandActivation.allowed(periods, 2000))
        assertFalse(TelegramCommandActivation.allowed(periods, 2999))
        assertTrue(TelegramCommandActivation.allowed(periods, 3000))
        assertEquals(3000L, TelegramCommandActivation.latestStart(periods))
        assertEquals(1000L, TelegramCommandActivation.firstStart(periods))
    }

    private val config = TelegramCommands.defaults().mapValues { (_, value) -> value.copy(enabled = true) }
    private fun message(text: String, chat: Long = 123, sender: Long = 123, type: String = "private") = JSONObject()
        .put("update_id", 7).put("message", JSONObject().put("text", text).put("date", 100)
            .put("chat", JSONObject().put("id", chat).put("type", type))
            .put("from", JSONObject().put("id", sender).put("is_bot", false)))

    @Test fun onlyConfiguredPrivateSenderAndExactEnabledCommandAreAccepted() {
        fun accept(update: JSONObject) = TelegramCommands.authorizedCommand(update, "123", "my_bot", config)
        assertEquals(TelegramCommand.STATUS, accept(message("/status")))
        assertEquals(TelegramCommand.STATUS_DETAILED, accept(message("/status_detailed")))
        assertEquals(TelegramCommand.STATUS, accept(message("/status@my_bot")))
        assertNull(accept(message("/status@other_bot")))
        assertNull(accept(message("/status", sender = 456)))
        assertNull(accept(message("/status", chat = 456)))
        assertNull(accept(message("/status", type = "group")))
        assertNull(accept(message("/status extra")))
        assertNull(accept(message("/unknown")))
        assertNull(TelegramCommands.authorizedCommand(message("/status"), "123", "my_bot", TelegramCommands.defaults()))
        assertNull(accept(JSONObject().put("edited_message", message("/status").getJSONObject("message"))))
    }

    @Test fun configurationRoundTripPreservesEditsAndRejectsAmbiguousRouting() {
        val edited = config + (TelegramCommand.STATUS to TelegramCommandConfig(true, "car", "SOC {soc}"))
        assertEquals(edited, TelegramCommands.decode(TelegramCommands.encode(edited)))
        assertEquals(TelegramCommand.STATUS, TelegramCommands.authorizedCommand(message("/car"), "123", "my_bot", edited))
        assertFalse(TelegramCommands.validate(edited + (TelegramCommand.BATTERY to edited.getValue(TelegramCommand.STATUS))))
        assertFalse(TelegramCommands.validate(edited + (TelegramCommand.STATUS to TelegramCommandConfig(true, "bad name"))))
        assertNotEquals(TelegramCommands.scope("123:token", "123"), TelegramCommands.scope("123:token", "456"))
    }
}
