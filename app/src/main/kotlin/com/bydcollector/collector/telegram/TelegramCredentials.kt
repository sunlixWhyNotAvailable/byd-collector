package com.bydcollector.collector.telegram

import com.bydcollector.collector.service.CollectorSettings

/** APP-owned credential replacement and readers share this boundary, including the inbox commit. */
internal object TelegramCredentials {
    val lock = Any()
    private val tokenPattern = Regex("[0-9]+:[A-Za-z0-9_-]+")

    fun tokenValid(value: String): Boolean = tokenPattern.matches(value)
    fun chatValid(value: String): Boolean = value.toLongOrNull() != null ||
        (value.startsWith("@") && value.length > 1 && value.none(Char::isWhitespace))

    fun snapshot(settings: CollectorSettings): Snapshot = synchronized(lock) {
        Snapshot(settings.telegramBotToken(), settings.telegramChatId(), settings.telegramCommandCredentialRevision())
    }

    /** Keep the fence until the SQLite transaction and its durability barrier have completed. */
    fun commitIfCurrent(settings: CollectorSettings, revision: Long, commit: () -> Unit): Boolean = synchronized(lock) {
        if (settings.telegramCommandCredentialRevision() != revision) false
        else { commit(); true }
    }

    class Snapshot(val token: String, val chatId: String, val revision: Long)
}

/** Only unfinished text lives here; it never enters saved-instance state or runtime settings. */
internal data class TelegramCredentialDraft(
    val token: String,
    val chat: String,
    val tokenEdited: Boolean = false,
    val chatEdited: Boolean = false,
    val issue: String? = null
) {
    fun editToken(value: String) = copy(token = value, tokenEdited = true, issue = null)
    fun editChat(value: String) = copy(chat = value, chatEdited = true, issue = null)
    fun refresh(token: String, chat: String) = copy(
        token = if (tokenEdited) this.token else token,
        chat = if (chatEdited) this.chat else chat
    )

    fun finish(): Completion {
        val nextToken = token.trim()
        val nextChat = chat.trim()
        val error = when {
            tokenEdited && nextToken.isNotEmpty() && !TelegramCredentials.tokenValid(nextToken) -> "invalid_token"
            chatEdited && nextChat.isNotEmpty() && !TelegramCredentials.chatValid(nextChat) -> "invalid_chat"
            else -> null
        }
        if (error != null) return Completion(copy(issue = error), null, null)
        return Completion(copy(token = nextToken, chat = nextChat, tokenEdited = false, chatEdited = false, issue = null),
            nextToken.takeIf { tokenEdited && it.isNotEmpty() }, nextChat.takeIf { chatEdited })
    }

    override fun toString() = "TelegramCredentialDraft([REDACTED])"
    class Completion(val draft: TelegramCredentialDraft, val token: String?, val chat: String?) {
        val changed get() = token != null || chat != null
    }
}
