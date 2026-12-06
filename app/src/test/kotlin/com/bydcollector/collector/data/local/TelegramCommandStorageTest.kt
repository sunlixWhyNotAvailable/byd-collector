package com.bydcollector.collector.data.local

import android.app.Application
import com.bydcollector.collector.telegram.TelegramCommand
import com.bydcollector.collector.telegram.TelegramCommands
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class TelegramCommandStorageTest {
    @Test fun oldCommandPreferencesUpgradeWithoutChangingNamesCustomTextOrActivation() {
        val context = RuntimeEnvironment.getApplication()
        val custom = "  Мій SOC: {soc}%\n\n"
        val before = TelegramCommands.defaults() +
            (TelegramCommand.STATUS to com.bydcollector.collector.telegram.TelegramCommandConfig(true, "status_detailed", custom)) +
            (TelegramCommand.BATTERY to com.bydcollector.collector.telegram.TelegramCommandConfig(true, "status_detailed_2")) +
            (TelegramCommand.STATUS_DETAILED to com.bydcollector.collector.telegram.TelegramCommandConfig(false, "absent_in_old_settings"))
        val old = org.json.JSONObject(TelegramCommands.encode(before)).apply { remove("STATUS_DETAILED") }.toString()
        val prefs = com.bydcollector.collector.runtime.RuntimePreferences.get(context)
        assertTrue(prefs.edit().putString("telegramCommandConfig", old).commit())
        val settings = com.bydcollector.collector.service.CollectorSettings(context)
        val upgraded = settings.telegramCommandConfig()
        assertEquals(before.getValue(TelegramCommand.STATUS), upgraded.getValue(TelegramCommand.STATUS))
        assertEquals(before.getValue(TelegramCommand.BATTERY), upgraded.getValue(TelegramCommand.BATTERY))
        assertEquals("status_detailed_3", upgraded.getValue(TelegramCommand.STATUS_DETAILED).name)
        assertFalse(upgraded.getValue(TelegramCommand.STATUS_DETAILED).enabled)
        settings.setTelegramCommandConfig(upgraded)
        val reopened = com.bydcollector.collector.service.CollectorSettings(context).telegramCommandConfig()
        assertEquals(upgraded, reopened)
        assertEquals(custom, reopened.getValue(TelegramCommand.STATUS).template)
    }

    @Test fun consecutiveCredentialEditsPersistDistinctReceiverRevisions() {
        val context = RuntimeEnvironment.getApplication()
        val settings = com.bydcollector.collector.service.CollectorSettings(context)
        val original = settings.telegramCommandCredentialRevision()
        settings.setTelegramChatId("123")
        assertEquals(original + 1, settings.telegramCommandCredentialRevision())
        settings.setTelegramChatId("456")
        val reopened = com.bydcollector.collector.service.CollectorSettings(context)
        assertEquals(original + 2, reopened.telegramCommandCredentialRevision())
        assertEquals("456", reopened.telegramChatId())
    }

    @Test fun unfinishedAndRejectedCredentialDraftsDoNotChangeThePersistedDestination() {
        val context = RuntimeEnvironment.getApplication()
        val settings = com.bydcollector.collector.service.CollectorSettings(context)
        settings.setTelegramChatId("123")
        val revision = settings.telegramCommandCredentialRevision()
        val draft = com.bydcollector.collector.telegram.TelegramCredentialDraft("", "123")
            .editChat("not a chat")
        assertEquals("123", com.bydcollector.collector.service.CollectorSettings(context).telegramChatId())
        assertFalse(draft.finish().changed)
        assertEquals(revision, settings.telegramCommandCredentialRevision())
        val finished = draft.editChat("-100456").finish()
        assertTrue(settings.applyTelegramCredentials(chatId = finished.chat))
        val reopened = com.bydcollector.collector.service.CollectorSettings(context)
        assertEquals("-100456", reopened.telegramChatId())
        assertEquals(revision + 1, reopened.telegramCommandCredentialRevision())
        assertTrue(reopened.applyTelegramCredentials(chatId = "-100456"))
        assertEquals(revision + 1, reopened.telegramCommandCredentialRevision(), "An unchanged value is not a new owner")
    }

    @Test fun aPreparedCommandCannotEvictAutomaticMessagesWhileItsHttpSlotIsProtected() {
        val context = RuntimeEnvironment.getApplication()
        val name = "command_prepared_${System.nanoTime()}.db"
        val request = TelegramCommandRequest("scope", 11, TelegramCommand.STATUS, 100, null, null)
        try {
            TelegramStore(context, TelegramDatabaseHelper(context, name)).use { store ->
                store.commands.accept("bot", 12, listOf(request))
                store.commands.freeze(request, "prepared command reply")
                store.enqueueCommand(assertNotNull(store.commands.pending("scope")))
                val entry = assertNotNull(store.telegramMessageByDedupeKey(request.dedupeKey))
                val send = com.bydcollector.collector.telegram.TelegramSendMessage("123:token", "123", entry.payload)
                val protocol = com.bydcollector.collector.telegram.TelegramHelperProtocol
                store.prepareTelegramDeliveryAttempt(entry, protocol.requestDigest(send), protocol.destinationDigest(send),
                    protocol.dedupeReference(entry.dedupeKey), "bot", 100)
                store.commitTelegramEvents((1..1000).map { TelegramOutboxMessage("auto:$it", "event", "automatic $it") }, null)
                assertEquals(1001L, store.commands.queueSize())
                assertNotNull(store.telegramMessageByDedupeKey("auto:1"))
                assertNotNull(store.telegramMessageByDedupeKey("auto:1000"))
                assertNotNull(store.activeTelegramDeliveryAttempt())
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun changedCredentialsCannotCommitAnOldReceiversCursorOrDiscardAcceptedWork() {
        val context = RuntimeEnvironment.getApplication()
        val settings = com.bydcollector.collector.service.CollectorSettings(context)
        settings.setTelegramChatId("123")
        val revision = settings.telegramCommandCredentialRevision()
        val name = "credential_cursor_${System.nanoTime()}.db"
        val request = TelegramCommandRequest("scope", 10, TelegramCommand.STATUS, 100, null, null)
        try {
            TelegramStore(context, TelegramDatabaseHelper(context, name)).use { store ->
                assertTrue(com.bydcollector.collector.telegram.TelegramCredentials.commitIfCurrent(settings, revision) {
                    store.commands.accept("bot", 11, listOf(request))
                })
                settings.setTelegramChatId("456")
                assertFalse(com.bydcollector.collector.telegram.TelegramCredentials.commitIfCurrent(settings, revision) {
                    store.commands.accept("bot", 12, emptyList())
                })
            }
            TelegramStore(context, TelegramDatabaseHelper(context, name)).use { reopened ->
                assertEquals(11L, reopened.commands.offset("bot"))
                assertEquals(request, reopened.commands.pending("scope"))
                assertEquals("456", com.bydcollector.collector.service.CollectorSettings(context).telegramChatId())
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun automaticWorkReclaimsACommandSlotWithoutLosingTheFrozenReply() {
        val context = RuntimeEnvironment.getApplication()
        val name = "command_capacity_${System.nanoTime()}.db"
        val request = TelegramCommandRequest("scope", 10, TelegramCommand.STATUS, 100, null, null)
        try {
            TelegramStore(context, TelegramDatabaseHelper(context, name)).use { store ->
                store.commands.accept("bot", 11, listOf(request))
                store.commands.freeze(request, "frozen command reply")
                assertTrue(store.enqueueCommand(assertNotNull(store.commands.pending("scope"))))
                store.commitTelegramEvents((1..1000).map { TelegramOutboxMessage("event:$it", "event", "event payload $it") }, null)
                assertEquals(1000L, store.commands.queueSize())
                assertNotNull(store.telegramMessageByDedupeKey("event:1"))
                assertNotNull(store.telegramMessageByDedupeKey("event:1000"))
                val retained = assertNotNull(store.commands.pending("scope"))
                assertEquals("frozen command reply", retained.payload)
                assertFalse(store.enqueueCommand(retained))
                assertEquals(retained, store.commands.pending("scope"))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun acceptedUpdateAndFrozenReplySurviveReopenAndCannotChangeDestination() {
        val context = RuntimeEnvironment.getApplication()
        val name = "command_${System.nanoTime()}.db"
        val scope = TelegramCommands.scope("123:token", "123")
        val request = TelegramCommandRequest(scope, 10, TelegramCommand.STATUS, 100, null, null)
        fun open() = TelegramStore(context, TelegramDatabaseHelper(context, name))
        try {
            open().use { store ->
                store.commands.accept("bot", 11, listOf(request))
                store.commands.accept("bot", 11, listOf(request))
                assertEquals(11L, store.commands.offset("bot"))
                store.commands.freeze(request, "SOC 50; observed 10:00")
                store.commands.freeze(request, "must not replace frozen payload")
            }
            open().use { store ->
                val saved = assertNotNull(store.commands.pending(scope))
                assertEquals("SOC 50; observed 10:00", saved.payload)
                assertTrue(store.enqueueCommand(saved))
                assertNull(store.commands.pending(scope))
                val row = assertNotNull(store.telegramMessageByDedupeKey(saved.dedupeKey))
                assertTrue(store.telegramDestinationAllowed(row, "123:token", "123"))
                assertFalse(store.telegramDestinationAllowed(row, "123:token", "456"))
                assertEquals(11L, store.commands.offset("bot"))
            }
        } finally { context.deleteDatabase(name) }
    }

    @Test fun migrationRetainsExistingOutboxAndInitializesIndependentCommandTables() {
        val context = RuntimeEnvironment.getApplication()
        val name = "command_migration_${System.nanoTime()}.db"
        try {
            TelegramDatabaseHelper(context, name).use { helper ->
                val db = helper.writableDatabase
                db.execSQL("INSERT INTO telegram_outbox(dedupe_key,event_type,payload,created_at_ms,next_attempt_at_ms) VALUES('kept','event','original',1,1)")
                listOf("telegram_command_cursor", "telegram_command_scope", "telegram_command_inbox").forEach {
                    db.execSQL("DROP TABLE $it")
                }
                db.version = 10
            }
            TelegramStore(context, TelegramDatabaseHelper(context, name)).use { store ->
                assertEquals("original", assertNotNull(store.telegramMessageByDedupeKey("kept")).payload)
                assertEquals(0L, store.commands.offset("new"))
                store.commands.accept("new", 2, emptyList())
                assertEquals(2L, store.commands.offset("new"))
            }
        } finally { context.deleteDatabase(name) }
    }
}
