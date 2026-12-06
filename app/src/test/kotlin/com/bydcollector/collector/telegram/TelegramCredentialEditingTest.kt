package com.bydcollector.collector.telegram

import org.junit.Test
import kotlin.test.*

class TelegramCredentialEditingTest {
    @Test fun typingAndRefreshDoNotCompleteAnEditAndOnlyTheFinishedValueIsReturned() {
        var draft = TelegramCredentialDraft("", "123")
        draft = draft.editToken("7").editToken("71:").editToken("71:token")
        assertTrue(draft.tokenEdited)
        draft = draft.refresh("", "123")
        assertEquals("71:token", draft.token)
        val completed = draft.finish()
        assertEquals("71:token", completed.token)
        assertNull(completed.chat)
        assertNull(completed.draft.issue)
        assertFalse(completed.draft.finish().changed, "Done, blur and disposal cannot save the same edit twice")
    }

    @Test fun invalidCompletedInputRemainsEditableAndBlankTokenDoesNotEraseAMaskedSecret() {
        val rejected = TelegramCredentialDraft("", "123").editToken("not a token").finish()
        assertEquals("invalid_token", rejected.draft.issue)
        assertFalse(rejected.changed)
        assertEquals("not a token", rejected.draft.refresh("", "123").token)
        val corrected = rejected.draft.editToken(" 72:replacement ").finish()
        assertEquals("72:replacement", corrected.token)
        val blank = TelegramCredentialDraft("", "123").editToken(" ").finish()
        assertNull(blank.draft.issue)
        assertFalse(blank.changed)
        val clearedChat = TelegramCredentialDraft("", "123").editChat(" ").finish()
        assertEquals("", clearedChat.chat)
        assertNull(clearedChat.draft.issue)
    }

    @Test fun chatEditsAcceptGroupAndChannelDestinationsButRejectMalformedCompletedInput() {
        val original = TelegramCredentialDraft("", "123")
        assertEquals("-1001234567890", original.editChat("-1001234567890").finish().chat)
        assertEquals("@channel_name", original.editChat("@channel_name").finish().chat)
        assertEquals("invalid_chat", original.editChat("not a chat").finish().draft.issue)
        assertEquals("456", original.editChat("4").editChat("45").editChat("456").finish().chat)
        assertFalse(original.toString().contains("123"), "Draft diagnostics must not expose credentials")
    }
}
