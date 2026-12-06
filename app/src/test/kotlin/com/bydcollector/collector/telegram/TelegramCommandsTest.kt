package com.bydcollector.collector.telegram

import org.json.JSONObject
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class TelegramCommandsTest {
    @Test(timeout = 10_000) fun receiveWaitRetainsEarlyEdgesAndWakesAnActualWaitingThread() {
        val wait = TelegramReceiveRetryWait()
        val before = wait.revision()
        assertTrue(wait.networkRecovered(1))
        assertTrue(wait.await(before, 30 * 60_000L, true))
        assertFalse(wait.networkRecovered(1))
        assertFalse(wait.networkRecovered(0))
        val result = java.util.concurrent.FutureTask<Unit> {
            assertTrue(wait.await(1, 30 * 60_000L, true))
        }
        val thread = Thread(result)
        try {
            thread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (thread.state != Thread.State.TIMED_WAITING && !result.isDone && System.nanoTime() < deadline) Thread.yield()
            assertEquals(Thread.State.TIMED_WAITING, thread.state)
            assertTrue(wait.networkRecovered(2))
            result.get(5, TimeUnit.SECONDS)
            assertEquals(2L, wait.revision())
        } finally {
            wait.stop()
            thread.interrupt()
            thread.join(5_000)
        }
    }

    @Test(timeout = 10_000) fun receiveNetworkEdgesCannotShortenAProtectedDeadline() {
        val wait = TelegramReceiveRetryWait()
        val executor = Executors.newSingleThreadExecutor()
        try {
            assertTrue(wait.networkRecovered(1))
            val started = System.nanoTime()
            val result = executor.submit<Boolean> { wait.await(0, 250, false) }
            assertTrue(wait.networkRecovered(2))
            assertFalse(result.get(5, TimeUnit.SECONDS))
            assertTrue(System.nanoTime() - started >= TimeUnit.MILLISECONDS.toNanos(250))
        } finally {
            wait.stop()
            executor.shutdownNow()
        }
    }

    @Test(timeout = 10_000) fun stoppedReceiveOwnerCannotBeRevivedByANetworkEdge() {
        val wait = TelegramReceiveRetryWait()
        val result = java.util.concurrent.FutureTask<Boolean> {
            try { wait.await(0, 30 * 60_000L, true); false }
            catch (_: InterruptedException) { true }
        }
        val thread = Thread(result)
        try {
            thread.start()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (thread.state != Thread.State.TIMED_WAITING && !result.isDone && System.nanoTime() < deadline) Thread.yield()
            assertEquals(Thread.State.TIMED_WAITING, thread.state)
            wait.stop()
            assertFalse(wait.networkRecovered(1))
            assertTrue(result.get(5, TimeUnit.SECONDS))
            val replacement = TelegramReceiveRetryWait()
            assertEquals(0L, replacement.revision())
            assertFalse(replacement.await(0, 0, true))
        } finally {
            wait.stop()
            thread.interrupt()
            thread.join(5_000)
        }
    }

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
