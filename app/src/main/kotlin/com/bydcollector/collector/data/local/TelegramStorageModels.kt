package com.bydcollector.collector.data.local

data class TelegramOutboxEntry(
    val id: Long,
    val dedupeKey: String,
    val eventType: String,
    val payload: String,
    val attemptCount: Int,
    val nextAttemptAtMs: Long,
    val blocked: Boolean,
    val waitsForSummaryKey: String? = null,
    val createdAtMs: Long = 0L,
    val failureCount: Int = attemptCount,
    val lastError: String? = null,
    val occurredAtMs: Long? = null
)

/** Narrow durable delivery contract shared by the independent Telegram sender. */
public interface TelegramDeliveryStore {
    fun ensureDeliveryDurable()

    fun oldestDueTelegramMessage(nowMs: Long, eventType: String? = null): TelegramOutboxEntry?

    fun nextTelegramAttemptAtMs(eventType: String? = null): Long?

    fun telegramDestinationAllowed(entry: TelegramOutboxEntry, token: String, chat: String): Boolean = true

    fun telegramMessageByDedupeKey(dedupeKey: String): TelegramOutboxEntry?

    fun markTelegramRetry(
        id: Long,
        error: String,
        attemptedAtMs: Long,
        nextAttemptAtMs: Long
    )

    fun markTelegramBlocked(id: Long, error: String, attemptedAtMs: Long)

    fun telegramServerNotBefore(botScope: String): Long

    fun extendTelegramServerNotBefore(botScope: String, notBeforeMs: Long)

    fun expediteNetworkRetries(nowMs: Long, excludeIds: Set<Long> = emptySet()): Int

    fun activeTelegramDeliveryAttempt(): TelegramPersistedDeliveryAttempt?

    fun restoreConflictingTelegramAttempt(): TelegramPersistedDeliveryAttempt?

    fun reconcileTelegramDeliveryAttempt(
        attempt: TelegramPersistedDeliveryAttempt,
        outcome: com.bydcollector.collector.telegram.TelegramHelperOutcome,
        diagnostic: String
    ): TelegramPersistedDeliveryAttempt

    fun prepareTelegramDeliveryAttempt(
        entry: TelegramOutboxEntry,
        requestDigest: String,
        destinationDigest: String,
        dedupeRef: String,
        botScope: String,
        startedAtMs: Long
    ): TelegramPersistedDeliveryAttempt

    fun settleTelegramDeliverySuccess(
        attemptId: String,
        receipt: TelegramDeliveryReceipt,
        stateJson: String?
    ): Boolean

    fun settleTelegramDeliveryFailure(
        attemptId: String,
        error: String,
        attemptedAtMs: Long,
        nextAttemptAtMs: Long?,
        unconfirmed: Boolean = false
    ): Boolean

    fun acknowledgeTelegramDeliveryAttempt(attemptId: String): Boolean

    fun discardPreparedTelegramDeliveryAttempt(attemptId: String): Boolean

    fun protectedTelegramOutboxIds(): Set<Long>
}

/** Secret-free APP-side identity for the single serialized helper delivery lane. */
data class TelegramPersistedDeliveryAttempt(
    val ownerId: String,
    val attemptId: String,
    val sequence: Long,
    val outboxId: Long,
    val dedupeKey: String,
    val eventType: String,
    val requestDigest: String,
    val destinationDigest: String,
    val dedupeRef: String,
    val botScope: String,
    val startedAtMs: Long,
    val localSettled: Boolean,
    val reconciledOutcome: com.bydcollector.collector.telegram.TelegramHelperOutcome? = null
)

data class TelegramEnqueueResult(
    val inserted: Boolean,
    val expiredCount: Int,
    val overflowCount: Int,
    val orphanCount: Int = 0
)

internal data class TelegramBusinessRecovery(
    val pageKey: String,
    val pagePayload: String,
    val completionsJson: String,
    val beforeStateJson: String?,
    val sourcesJson: String?,
    val messagesJson: String?
)

internal class TelegramRecoveryCapacityException(val queued: Long, val additional: Int) :
    IllegalStateException("Archived Telegram work retained until outbox has capacity: queued=$queued additional=$additional")

data class TelegramOutboxMessage(
    val dedupeKey: String,
    val eventType: String,
    val payload: String,
    val waitsForSummaryKey: String? = null,
    val occurredAtMs: Long? = null
)

data class TelegramDeliveryReceipt(
    val dedupeKey: String,
    val eventType: String,
    val confirmedAtMs: Long,
    val telegramMessageId: Long? = null
)

/** A lossless copy of one row from the pre-sidecar Main database. */
data class TelegramLegacyOutboxRow(
    val id: Long,
    val dedupeKey: String,
    val eventType: String,
    val payload: String,
    val createdAtMs: Long,
    val nextAttemptAtMs: Long,
    val attemptCount: Int,
    val lastAttemptAtMs: Long?,
    val lastError: String?,
    val blocked: Boolean,
    val blockedCode: Int = if (blocked) 1 else 0
)

/**
 * Bounded, single-transaction snapshot of the two legacy Main Telegram tables.
 * runtimeStatePresent distinguishes an absent row from a malformed row with null columns.
 */
data class TelegramLegacySnapshot(
    val outbox: List<TelegramLegacyOutboxRow> = emptyList(),
    val runtimeStateJson: String? = null,
    val runtimeStateUpdatedAtMs: Long? = null,
    val runtimeStatePresent: Boolean = runtimeStateJson != null || runtimeStateUpdatedAtMs != null,
    val runtimeStateValid: Boolean = true,
    val truncated: Boolean = false,
    val readError: String? = null
) {
    val readUnknown: Boolean
        get() = readError != null

    val hasProvenLegacyData: Boolean
        get() = outbox.isNotEmpty() || runtimeStatePresent

    val validForImport: Boolean
        get() = readError == null && !truncated && runtimeStateValid

    val provenEmpty: Boolean
        get() = validForImport && !hasProvenLegacyData

    val requiresPreservation: Boolean
        get() = outbox.isNotEmpty() || runtimeStatePresent || !validForImport

    internal fun completedImportCleanupVerified(exactSidecarSnapshot: Boolean): Boolean =
        validForImport && (provenEmpty || exactSidecarSnapshot)

    internal fun migrationDecision(
        importAlreadyComplete: Boolean,
        migrationPreviouslyRequired: Boolean
    ): TelegramLegacyMigrationDecision = when {
        importAlreadyComplete -> TelegramLegacyMigrationDecision.VERIFY_COMPLETED_IMPORT
        hasProvenLegacyData -> TelegramLegacyMigrationDecision.IMPORT_PROVEN_DATA
        readUnknown -> TelegramLegacyMigrationDecision.RETRY_UNKNOWN_READ
        migrationPreviouslyRequired && provenEmpty -> TelegramLegacyMigrationDecision.FAIL_PROVEN_MISSING
        else -> TelegramLegacyMigrationDecision.IMPORT_EMPTY
    }
}

internal enum class TelegramLegacyMigrationDecision {
    VERIFY_COMPLETED_IMPORT,
    RETRY_UNKNOWN_READ,
    IMPORT_PROVEN_DATA,
    FAIL_PROVEN_MISSING,
    IMPORT_EMPTY
}

data class TelegramMigrationResult(
    val status: Status,
    val copiedOutboxCount: Int = 0,
    val expectedOutboxCount: Int = 0,
    val stateCopied: Boolean = false,
    val errorMessage: String? = null,
    val sidecarVerified: Boolean = status == Status.COMMITTED,
    val cleanupVerified: Boolean = sidecarVerified
) {
    enum class Status {
        COMMITTED,
        ALREADY_COMPLETE,
        SKIPPED_INVALID,
        FAILED
    }

    val committed: Boolean
        get() = status == Status.COMMITTED || (status == Status.ALREADY_COMPLETE && sidecarVerified)

    val alreadyComplete: Boolean
        get() = status == Status.ALREADY_COMPLETE

    val verified: Boolean
        get() = sidecarVerified
}

internal data class TelegramDiagnosticRow(
    val id: Long,
    val dedupeKey: String,
    val eventType: String,
    val createdAtMs: Long,
    val nextAttemptAtMs: Long,
    val attemptCount: Int,
    val blocked: Boolean,
    val waitsForSummaryKey: String?
)

internal data class TelegramDiagnosticSnapshot(
    val status: String,
    val runtimeStatePresent: Boolean,
    val runtimeStateValid: Boolean,
    val runtimeStateUpdatedAtMs: Long?,
    val pendingPowerOffLocationTripId: String?,
    val pendingPowerOffLocationPowerSessionId: String?,
    val pendingPowerOffLocationSummaryDelivered: Boolean,
    val outboxTotal: Long,
    val relevantRowsTotal: Long,
    val rows: List<TelegramDiagnosticRow>,
    val rowsTruncated: Boolean
)
