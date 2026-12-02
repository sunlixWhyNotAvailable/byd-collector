package com.bydcollector.collector.maintenance

import com.bydcollector.collector.data.debug.DirectDebugDatabaseHelper
import com.bydcollector.collector.data.local.TelemetryDatabaseHelper
import com.bydcollector.collector.data.trips.TripDatabaseHelper
import com.bydcollector.collector.util.sqliteFootprintBytes
import com.bydcollector.collector.util.diagnosticDetail
import com.bydcollector.collector.util.DurableFiles
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ArchiveStorageManager(
    private val archiveRoot: File,
    private val mainDatabaseFile: File,
    private val debugDatabaseFile: File,
    private val tripsDatabaseFile: File = File(mainDatabaseFile.parentFile, TripDatabaseHelper.DATABASE_NAME),
    private val debugDatabaseFileProvider: () -> File = { debugDatabaseFile },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val isRetentionProtected: (String) -> Boolean = { false },
    private val archivedDatabaseVerifier: (String, File, File) -> String? = { family, databaseFile, archiveDirectory ->
        val archivedDatabase = File(archiveDirectory, databaseFile.name)
        StorageFormatCutoverCoordinator.verifyArchivedDatabaseOrThrow(family, archivedDatabase)
        null
    },
    private val isArchiveInUse: (String) -> Boolean = { false },
    private val usableSpaceBytes: () -> Long = { archiveRoot.usableSpace }
) {
    fun snapshot(limitBytes: Long): ArchiveStorageSnapshot {
        check(archiveRoot.isDirectory || archiveRoot.mkdirs() || archiveRoot.isDirectory) { "Cannot open archive directory" }
        val entries = checkNotNull(archiveRoot.listFiles()) { "Cannot list archives" }
            .mapNotNull(::entryFor)
            .sortedWith(compareByDescending<ArchiveStorageEntry> { it.createdAtMs }.thenBy { it.id })
        return ArchiveStorageSnapshot(
            archiveRootPath = archiveRoot.absolutePath,
            mainDatabaseSizeBytes = sqliteFootprintBytes(mainDatabaseFile),
            debugDatabaseSizeBytes = sqliteFootprintBytes(debugDatabaseFileProvider()),
            tripsDatabaseSizeBytes = sqliteFootprintBytes(tripsDatabaseFile),
            archiveBytes = entries.filter { it.completed }.sumOf { it.sizeBytes },
            archiveLimitBytes = limitBytes,
            entries = entries
        )
    }

    fun compressRawArchiveDirectory(
        directory: File,
        onStatus: (ArchiveStorageJobStatus) -> Unit = {}
    ): Boolean {
        archiveRoot.mkdirs()
        if (!isDirectArchiveChild(directory) || !directory.isDirectory || !isArchiveName(directory.name) ||
            isArchiveInUse(directory.name)
        ) return false
        val target = File(archiveRoot, "${directory.name}.zip")
        val tmp = File(archiveRoot, "${directory.name}.zip.tmp")
        var verifying = true
        var stage = ArchiveStorageItemPhase.VERIFYING_DATABASE
        fun publish(value: ArchiveStorageJobStatus) { stage = value.phase ?: stage; onStatus(value) }
        return try {
            if (!target.exists()) {
                publish(status(ArchiveStorageJobMode.COMPRESS, 1, 4,
                    "Перевіряємо базу даних архіву", "Verifying archived database", directory.name,
                    phase = ArchiveStorageItemPhase.VERIFYING_DATABASE))
                auditRawArchive(directory)
            }
            verifying = false
            check(!isArchiveInUse(directory.name)) { "archive_in_use" }
            check(!Thread.currentThread().isInterrupted) { "archive_compression_interrupted" }

            if (target.exists()) {
                publish(status(
                    ArchiveStorageJobMode.COMPRESS,
                    3,
                    4,
                    "Перевіряємо готовий ZIP",
                    "Verifying existing ZIP",
                    directory.name,
                    phase = ArchiveStorageItemPhase.VERIFYING_ZIP
                ))
                check(!isArchiveInUse(directory.name)) { "archive_in_use" }
                check(verifyStandaloneArchiveZip(target)) { "archive_zip_invalid" }
                check(zipMatchesRawDirectory(target, directory, allowMissingRaw = true)) { "archive_zip_mismatch" }
            } else {
                tmp.delete()
                checkCompressionSpace()
                publish(status(
                    ArchiveStorageJobMode.COMPRESS, 2, 4,
                    "Готуємо архів", "Preparing archive", directory.name,
                    phase = ArchiveStorageItemPhase.CREATING_ZIP
                ))
                check(!isArchiveInUse(directory.name)) { "archive_in_use" }
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tmp))).use { zip ->
                    zipDirectory(directory, zip)
                }
                publish(status(
                    ArchiveStorageJobMode.COMPRESS, 3, 4,
                    "Перевіряємо ZIP", "Verifying ZIP", directory.name,
                    phase = ArchiveStorageItemPhase.VERIFYING_ZIP
                ))
                check(tmp.length() > 0L) { "Archive ZIP is empty" }
                check(zipMatchesRawDirectory(tmp, directory)) { "archive_zip_verify_failed" }
                check(!isArchiveInUse(directory.name)) { "archive_in_use" }
                DurableFiles.syncFile(tmp)
                DurableFiles.move(tmp, target)
            }
            // Existing ZIP recovery must cross the same durability boundary before raw deletion.
            DurableFiles.syncFile(target)
            DurableFiles.syncDirectory(archiveRoot)
            check(!isArchiveInUse(directory.name)) { "archive_in_use" }
            check(!Thread.currentThread().isInterrupted) { "archive_compression_interrupted" }
            publish(status(
                ArchiveStorageJobMode.COMPRESS, 4, 4,
                "Видаляємо raw архів", "Deleting raw archive", directory.name,
                phase = ArchiveStorageItemPhase.FINALIZING
            ))
            check(!isArchiveInUse(directory.name)) { "archive_in_use" }
            check(!Thread.currentThread().isInterrupted) { "archive_compression_interrupted" }
            check(directory.deleteRecursively() && !directory.exists()) { "Cannot delete raw archive directory" }
            DurableFiles.syncDirectory(archiveRoot)
            publish(status(
                ArchiveStorageJobMode.COMPRESS, 4, 4,
                "Архів готовий", "Archive ready", directory.name,
                phase = ArchiveStorageItemPhase.READY
            ))
            true
        } catch (error: Throwable) {
            if (error is InterruptedException) Thread.currentThread().interrupt()
            tmp.delete()
            val errorCode = when {
                error is InterruptedException || error is java.util.concurrent.CancellationException ->
                    if (verifying) "archive_verification_interrupted" else "archive_compression_interrupted"
                Thread.currentThread().isInterrupted -> "archive_compression_interrupted"
                verifying -> "archive_verification_unavailable:${error::class.java.simpleName}"
                else -> error.message?.takeIf { it.startsWith("archive_") }
                    ?: "archive_compression_failed:${error::class.java.simpleName}"
            }
            onStatus(verificationFailureStatus(directory.name, errorCode).copy(errorDetail = error.diagnosticDetail("stage=$stage archive=${directory.name}")))
            false
        }
    }

    fun compressPendingRawArchives(
        onStatus: (ArchiveStorageJobStatus) -> Unit = {},
        excludedArchiveIds: Set<String> = emptySet()
    ): Int {
        cleanupTmpFiles()
        return archiveRoot.listFiles()
            .orEmpty()
            .filter { it.isDirectory && isArchiveName(it.name) && it.name !in excludedArchiveIds }
            .sortedBy { it.lastModified() }
            .count { compressRawArchiveDirectory(it, onStatus) }
    }

    fun pendingRawArchiveIds(): List<String>? {
        if (!archiveRoot.isDirectory && !archiveRoot.mkdirs() && !archiveRoot.isDirectory) return null
        return (archiveRoot.listFiles() ?: return null)
            .filter { it.isDirectory && isDirectArchiveChild(it) && isArchiveName(it.name) }
            .map { it.name }
    }

    fun deferredRetryArchiveIds(states: List<ArchiveStorageItemState>): Set<String> {
        val now = clock()
        return states.filter {
            it.phase == ArchiveStorageItemPhase.FAILED && !ArchiveStorageRetryPolicy.isAutomaticRetryDue(it, now)
        }.mapTo(mutableSetOf()) { it.archiveId }
    }

    fun reconcilePersistedItems(persisted: List<ArchiveStorageItemState>): ArchiveStorageItemsReconciliation {
        if (!archiveRoot.isDirectory && !archiveRoot.mkdirs() && !archiveRoot.isDirectory) {
            return ArchiveStorageItemsReconciliation(
                persisted, emptySet(), scanSucceeded = false, sourceItemStates = persisted
            )
        }
        val files = archiveRoot.listFiles()
            ?: return ArchiveStorageItemsReconciliation(
                persisted, emptySet(), scanSucceeded = false, sourceItemStates = persisted
            )
        val currentIds = files.mapNotNull(::logicalArchiveId).toSet()
        val reconciled = persisted.asSequence()
            .filter { it.archiveId in currentIds }
            .map { state ->
                val raw = File(archiveRoot, state.archiveId).takeIf { it.isDirectory }
                val zip = File(archiveRoot, "${state.archiveId}.zip").takeIf { it.isFile }
                if (isArchiveInUse(state.archiveId)) return@map state
                // A previously completed archive is not interrupted work. Do not rescan GB of ZIP
                // contents on every state reconciliation; verify only unfinished/inconsistent states.
                if (state.phase == ArchiveStorageItemPhase.READY && raw == null && zip != null) return@map state
                try {
                    if (zip != null && state.phase in setOf(ArchiveStorageItemPhase.FINALIZING,
                            ArchiveStorageItemPhase.FAILED, ArchiveStorageItemPhase.READY)) {
                        check(verifyStandaloneArchiveZip(zip)) { "archive_restart_zip_invalid" }
                        if (raw == null) {
                            // No further deletion; a checked ZIP is the completed representation.
                            state.copy(phase = ArchiveStorageItemPhase.READY, updatedAtMs = clock(), completedAtMs = clock(),
                                error = null, errorDetail = null, automaticRetryCount = 0, automaticRetryAtMs = null)
                        } else {
                            check(zipMatchesRawDirectory(zip, raw, allowMissingRaw = true)) { "archive_restart_raw_mismatch" }
                            state.copy(phase = ArchiveStorageItemPhase.FINALIZING, updatedAtMs = clock(),
                                completedAtMs = null, error = null, errorDetail = null, automaticRetryAtMs = null)
                        }
                    } else when {
                        state.phase == ArchiveStorageItemPhase.READY -> state.interrupted(clock(), "archive_ready_representation_inconsistent")
                        state.phase.inProgress -> state.interrupted(clock(),
                            if (raw != null) "archive_operation_interrupted:raw_retained" else "archive_operation_interrupted:archive_unverified")
                        state.phase == ArchiveStorageItemPhase.DELETED -> state.interrupted(clock(), "archive_delete_interrupted:archive_reappeared")
                        else -> state
                    }
                } catch (error: Exception) {
                    state.interrupted(clock(), "archive_restart_verification_failed").copy(
                        errorDetail = error.diagnosticDetail("stage=reconcile archive=${state.archiveId}"))
                }
            }
            .toList()
        return ArchiveStorageItemsReconciliation(
            itemStates = reconciled,
            knownArchiveIds = currentIds,
            scanSucceeded = true,
            sourceItemStates = persisted
        )
    }

    fun enforceRetention(
        limitBytes: Long,
        onStatus: (ArchiveStorageJobStatus) -> Unit = {}
    ): Int {
        val entries = snapshot(limitBytes).entries.filter { it.completed && it.deletable }
        val candidates = entries.filter {
            it.status == ArchiveEntryStatus.COMPRESSED_ZIP && !isArchiveInUse(archiveBaseName(it.id))
        }
        val protectedIds = candidates
            .groupBy { archiveFamily(it.id) }
            .filterKeys { it != null }
            .values
            .mapNotNull { familyEntries ->
                familyEntries.maxWithOrNull(compareBy<ArchiveStorageEntry> { it.createdAtMs }.thenBy { it.id })?.id
            }
            .toSet()
        var total = entries.sumOf { it.sizeBytes }
        var deleted = 0
        candidates
            .filter { it.id !in protectedIds && !isRetentionProtected(it.id) }
            .sortedBy { it.createdAtMs }
            .forEach { entry ->
                if (total <= limitBytes) return@forEach
                onStatus(status(
                    ArchiveStorageJobMode.RETENTION, deleted + 1, entries.size,
                    "Видаляємо старий архів", "Deleting old archive", entry.id,
                    phase = ArchiveStorageItemPhase.RETENTION
                ))
                if (!isRetentionProtected(entry.id) && deleteArchiveFile(entry.id)) {
                    total -= entry.sizeBytes
                    deleted += 1
                    onStatus(status(
                        ArchiveStorageJobMode.RETENTION, deleted, entries.size,
                        "Старий архів видалено", "Old archive deleted", entry.id,
                        phase = ArchiveStorageItemPhase.DELETED
                    ))
                } else {
                    onStatus(status(
                        ArchiveStorageJobMode.RETENTION, deleted + 1, entries.size,
                        "Не вдалося видалити старий архів", "Old archive deletion failed", entry.id,
                        error = "archive_retention_delete_failed",
                        phase = ArchiveStorageItemPhase.FAILED
                    ))
                }
            }
        return deleted
    }

    fun resolveShareZipFiles(ids: List<String>): List<File>? {
        if (ids.isEmpty() || ids.size != ids.toSet().size) return null
        return ids.map { id ->
            val target = archiveChild(id) ?: return null
            target.takeIf(::isShareableZip) ?: return null
        }
    }

    fun deleteArchiveIds(
        ids: List<String>,
        onStatus: (ArchiveStorageJobStatus) -> Unit = {}
    ): Int {
        var deleted = 0
        val safeIds = ids.distinct()
        onStatus(
            status(
                mode = ArchiveStorageJobMode.DELETE,
                stepIndex = 0,
                stepCount = safeIds.size,
                messageUk = "Готуємо видалення",
                messageEn = "Preparing archive deletion",
                itemId = null,
                running = true,
                phase = ArchiveStorageItemPhase.DELETING
            )
        )
        safeIds.forEachIndexed { index, id ->
            onStatus(
                status(
                    ArchiveStorageJobMode.DELETE,
                    index,
                    safeIds.size,
                    "Видаляємо архів",
                    "Deleting archive",
                    id,
                    running = true,
                    phase = ArchiveStorageItemPhase.DELETING
                )
            )
            val outcome = deleteArchiveFileOutcome(id)
            if (outcome.success) {
                deleted += 1
                onStatus(
                    status(
                        ArchiveStorageJobMode.DELETE,
                        index + 1,
                        safeIds.size,
                        "Архів видалено",
                        "Archive deleted",
                        id,
                        running = true,
                        phase = ArchiveStorageItemPhase.DELETED
                    )
                )
            } else {
                onStatus(
                    status(
                        ArchiveStorageJobMode.DELETE,
                        index + 1,
                        safeIds.size,
                        "Не вдалося видалити архів",
                        "Archive deletion failed",
                        id,
                        error = outcome.error,
                        running = true,
                        phase = ArchiveStorageItemPhase.FAILED
                    )
                )
            }
        }
        return deleted
    }

    private fun deleteArchiveFile(id: String): Boolean {
        return deleteArchiveFileOutcome(id).success
    }

    private fun deleteArchiveFileOutcome(id: String): DeleteOutcome {
        val target = archiveChild(id) ?: return DeleteOutcome(false, "archive_id_rejected")
        if (!target.exists()) return DeleteOutcome(false, "archive_missing")
        if (isArchiveInUse(archiveBaseName(target.name))) return DeleteOutcome(false, "archive_in_use")
        if (!isDeletableArchive(target)) return DeleteOutcome(false, "archive_not_deletable")
        if (isArchiveInUse(archiveBaseName(target.name))) return DeleteOutcome(false, "archive_in_use")
        val deleted = if (target.isDirectory) target.deleteRecursively() else target.delete()
        return if (deleted && !target.exists()) {
            DeleteOutcome(true, null)
        } else {
            DeleteOutcome(false, "archive_delete_verify_failed")
        }
    }

    private fun entryFor(file: File): ArchiveStorageEntry? {
        val status = when {
            file.isDirectory && isArchiveName(file.name) -> ArchiveEntryStatus.RAW_DIRECTORY
            file.isFile && file.name.endsWith(".zip") && isArchiveName(file.name.removeSuffix(".zip")) -> ArchiveEntryStatus.COMPRESSED_ZIP
            file.isFile && file.name.endsWith(".zip.tmp") && isArchiveName(file.name.removeSuffix(".zip.tmp")) -> ArchiveEntryStatus.TMP
            else -> return null
        }
        val id = file.name
        return ArchiveStorageEntry(
            id = id,
            displayName = id.removeSuffix(".zip").removeSuffix(".zip.tmp"),
            path = file.absolutePath,
            createdAtMs = file.lastModified().takeIf { it > 0L } ?: clock(),
            sizeBytes = sizeOf(file),
            status = status,
            deletable = isDeletableArchive(file),
            // Rename follows ZIP verification; raw cleanup completes the operation.
            // State-free historical ZIPs keep their existing treatment.
            completed = status == ArchiveEntryStatus.COMPRESSED_ZIP &&
                !File(archiveRoot, archiveBaseName(id)).exists() &&
                !File(archiveRoot, "$id.tmp").exists()
        )
    }

    private fun isDeletableArchive(file: File): Boolean {
        return isDirectArchiveChild(file) &&
            ((file.isDirectory && isArchiveName(file.name)) ||
                (file.isFile && file.name.endsWith(".zip") && isArchiveName(file.name.removeSuffix(".zip"))))
    }

    private fun isShareableZip(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L || !file.name.endsWith(".zip")) return false
        if (!isArchiveName(file.name.removeSuffix(".zip"))) return false
        return runCatching { ZipFile(file).use { } }.isSuccess
    }

    private fun cleanupTmpFiles() {
        archiveRoot.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(".zip.tmp") && isDirectArchiveChild(it) }
            .filter { tmp ->
                val archiveId = logicalArchiveId(tmp) ?: return@filter false
                val raw = File(archiveRoot, archiveId)
                raw.isDirectory && isDirectArchiveChild(raw)
            }
            .forEach { it.delete() }
    }

    private fun logicalArchiveId(file: File): String? {
        if (!isDirectArchiveChild(file)) return null
        val archiveId = when {
            file.isDirectory -> file.name
            file.isFile && file.name.endsWith(".zip.tmp") -> file.name.removeSuffix(".zip.tmp")
            file.isFile && file.name.endsWith(".zip") -> file.name.removeSuffix(".zip")
            else -> return null
        }
        return archiveId.takeIf(::isArchiveName)
    }

    /** Restart proof for the narrow crash window after raw deletion during FINALIZING. */
    private fun verifyStandaloneArchiveZip(zipFile: File): Boolean = run {
        if (!isDirectArchiveChild(zipFile) || !zipFile.isFile || zipFile.length() <= 0L) return@run false
        val archiveId = zipFile.name.removeSuffix(".zip")
        val database = archiveDatabaseFor(File(archiveRoot, archiveId)) ?: return@run false
        val allowedNames = DatabaseArchiveManager.sidecarFiles(database.databaseFile)
            .mapTo(mutableSetOf()) { it.name } + ARCHIVE_VERIFICATION_MARKER
        var databaseSeen = false
        var passedMarkerSeen = false
        val entriesValid = ZipFile(zipFile).use { archive ->
            val seenNames = mutableSetOf<String>()
            val enumeration = archive.entries()
            val buffer = ByteArray(8 * 1024)
            while (enumeration.hasMoreElements()) {
                val entry = enumeration.nextElement()
                if (entry.isDirectory || entry.name.contains('/') || entry.name.contains('\\') ||
                    !seenNames.add(entry.name) || entry.name !in allowedNames
                ) error("archive_zip_invalid_entry:${entry.name}")
                if (entry.name == ARCHIVE_VERIFICATION_MARKER) {
                    check(entry.size in 1L..MAX_VERIFICATION_MARKER_BYTES && entry.crc >= 0L) { "archive_zip_invalid_marker_header" }
                    val markerBytes = java.io.ByteArrayOutputStream()
                    var markerLength = 0L
                    val markerCrc = CRC32()
                    var markerWithinBound = true
                    archive.getInputStream(entry).use { input ->
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            markerLength += count
                            if (markerLength > MAX_VERIFICATION_MARKER_BYTES) {
                                markerWithinBound = false
                                break
                            }
                            markerBytes.write(buffer, 0, count)
                            markerCrc.update(buffer, 0, count)
                        }
                    }
                    check(markerWithinBound && markerLength == entry.size && markerCrc.value == entry.crc) { "archive_zip_marker_crc_or_length_mismatch" }
                    val marker = markerBytes.toString(Charsets.UTF_8.name())
                    check(marker.lineSequence().firstOrNull() == "state=PASSED") { "archive_zip_marker_not_passed" }
                    passedMarkerSeen = true
                } else {
                    check(entry.size >= 0L && entry.crc >= 0L) { "archive_zip_invalid_entry_header:${entry.name}" }
                    if (entry.name == database.databaseFile.name) databaseSeen = entry.size > 0L
                    val crc = CRC32()
                    var entryLength = 0L
                    archive.getInputStream(entry).use { input ->
                        while (true) {
                            check(!Thread.currentThread().isInterrupted) { "archive_restart_verification_interrupted" }
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue
                            entryLength += count
                            crc.update(buffer, 0, count)
                        }
                    }
                    check(entryLength == entry.size && crc.value == entry.crc) { "archive_zip_crc_or_length_mismatch:${entry.name}" }
                }
            }
            true
        }
        check(databaseSeen && passedMarkerSeen) { "archive_zip_missing_database_or_marker" }
        entriesValid
    }

    private fun auditRawArchive(directory: File) {
        check(!isArchiveInUse(directory.name)) { "archive_in_use" }
        writeVerificationMarker(directory, "IN_PROGRESS")
        try {
            check(!Thread.currentThread().isInterrupted) { "archive_verification_interrupted" }
            val database = archiveDatabaseFor(directory) ?: error("archive_verification_unavailable:database_name")
            check(hasExactDatabaseFileSet(directory, database.databaseFile)) { "archive_verification_failed:file_set" }
            archivedDatabaseVerifier(database.family, database.databaseFile, directory)?.let { error(it) }
            check(!Thread.currentThread().isInterrupted) { "archive_verification_interrupted" }
            writeVerificationMarker(directory, "PASSED")
        } catch (error: Exception) {
            try { writeVerificationMarker(directory, "FAILED", error.javaClass.name) }
            catch (markerError: Exception) { error.addSuppressed(markerError) }
            throw error
        }
    }

    private fun writeVerificationMarker(directory: File, state: String, error: String? = null) {
        val marker = File(directory.canonicalFile, ARCHIVE_VERIFICATION_MARKER)
        check(marker.canonicalFile == marker.absoluteFile) { "Archive verification marker is not a regular child" }
        val content = buildString {
            append("state=").append(state).append('\n')
            append("updated_at_ms=").append(clock()).append('\n')
            error?.let { append("error=").append(it.replace('\n', ' ').replace('\r', ' ').take(160)).append('\n') }
        }
        marker.writeText(content, Charsets.UTF_8)
        check(marker.isFile && marker.readText(Charsets.UTF_8) == content) { "Archive marker write did not persist expected content" }
    }
    private fun hasExactDatabaseFileSet(directory: File, databaseFile: File): Boolean {
        val allowedNames = DatabaseArchiveManager.sidecarFiles(databaseFile).mapTo(mutableSetOf()) { it.name }
        val files = directory.listFiles() ?: return false
        if (files.none { it.name == databaseFile.name && it.isFile }) return false
        return files.all { file ->
            file.name == ARCHIVE_VERIFICATION_MARKER || file.name in allowedNames
        } && files.all { file ->
            file.isFile && runCatching {
                file.canonicalFile == file.absoluteFile && file.canonicalFile.parentFile == directory.canonicalFile
            }.getOrDefault(false)
        }
    }

    private fun archiveDatabaseFor(directory: File): ArchiveDatabase? = when {
        directory.name.startsWith(MAIN_ARCHIVE_PREFIX) -> ArchiveDatabase(
            TelemetryDatabaseHelper.SCHEMA_FAMILY,
            mainDatabaseFile
        )
        directory.name.startsWith(DEBUG_ARCHIVE_PREFIX) -> ArchiveDatabase(
            DirectDebugDatabaseHelper.SCHEMA_FAMILY,
            File(checkNotNull(debugDatabaseFile.parentFile), DirectDebugDatabaseHelper.DATABASE_NAME)
        )
        directory.name.startsWith(LEGACY_DEBUG_ARCHIVE_PREFIX) -> ArchiveDatabase(
            DirectDebugDatabaseHelper.SCHEMA_FAMILY,
            File(checkNotNull(debugDatabaseFile.parentFile), DirectDebugDatabaseHelper.LEGACY_DATABASE_NAME)
        )
        else -> null
    }

    private fun zipMatchesRawDirectory(zipFile: File, directory: File, allowMissingRaw: Boolean = false): Boolean = run {
        if (!isDirectArchiveChild(zipFile) || !zipFile.isFile || zipFile.canonicalFile != zipFile.absoluteFile) {
            return@run false
        }
        val rawFiles = directory.walkTopDown().filter { it != directory }.toList()
        check(rawFiles.all { it.isFile && it.canonicalFile == it.absoluteFile && it.parentFile.canonicalFile == directory.canonicalFile }) { "archive_raw_unsafe_entry" }
        val expectedEntries = rawFiles.associateBy { file ->
            val relative = directory.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
            if (file.isDirectory) "$relative/" else relative
        }
        if (expectedEntries.size != rawFiles.size) return@run false
        ZipFile(zipFile).use { archive ->
            val actualEntries = mutableMapOf<String, ZipEntry>()
            val enumeration = archive.entries()
            while (enumeration.hasMoreElements()) {
                val entry = enumeration.nextElement()
                if (actualEntries.put(entry.name, entry) != null) return@use false
            }
            if (allowMissingRaw) {
                if (!actualEntries.keys.containsAll(expectedEntries.keys)) return@use false
            } else if (actualEntries.keys != expectedEntries.keys) return@use false
            expectedEntries.all { (name, rawFile) ->
                val zipEntry = actualEntries[name] ?: return@all false
                when {
                    rawFile.isDirectory -> zipEntry.isDirectory
                    rawFile.name == ARCHIVE_VERIFICATION_MARKER ->
                        !zipEntry.isDirectory && zipMarkerPassed(archive, zipEntry)
                    rawFile.isFile && !zipEntry.isDirectory -> sameContent(rawFile, archive, zipEntry)
                    else -> false
                }
            }
        }
    }

    private fun zipMarkerPassed(archive: ZipFile, entry: ZipEntry): Boolean =
        run {
            if (entry.size !in 1L..MAX_VERIFICATION_MARKER_BYTES) return@run false
            archive.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readLine() == "state=PASSED" }
        }

    private fun sameContent(rawFile: File, archive: ZipFile, entry: ZipEntry): Boolean = run {
        val rawDigest = MessageDigest.getInstance("SHA-256")
        FileInputStream(rawFile).use { digestInto(it, rawDigest) }
        val zipDigest = MessageDigest.getInstance("SHA-256")
        archive.getInputStream(entry).use { digestInto(it, zipDigest) }
        rawDigest.digest().contentEquals(zipDigest.digest())
    }

    private fun digestInto(input: java.io.InputStream, digest: MessageDigest) {
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return
            digest.update(buffer, 0, count)
        }
    }

    private fun archiveBaseName(id: String): String = id.removeSuffix(".zip")

    private fun zipDirectory(directory: File, zip: ZipOutputStream) {
        val buffer = ByteArray(64 * 1024)
        var bytesUntilSpaceCheck = 0L
        directory.walkTopDown()
            .filter { it != directory }
            .sortedBy { it.absolutePath }
            .forEach { file ->
                val entryName = directory.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
                if (file.isDirectory) {
                    zip.putNextEntry(ZipEntry("$entryName/"))
                    zip.closeEntry()
                } else {
                    zip.putNextEntry(ZipEntry(entryName))
                    BufferedInputStream(FileInputStream(file)).use { input ->
                        while (true) {
                            check(!Thread.currentThread().isInterrupted) { "archive_compression_interrupted" }
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (bytesUntilSpaceCheck <= 0L) {
                                checkCompressionSpace()
                                bytesUntilSpaceCheck = 1024L * 1024L
                            }
                            zip.write(buffer, 0, count)
                            bytesUntilSpaceCheck -= count
                        }
                    }
                    zip.closeEntry()
                }
            }
    }

    private fun checkCompressionSpace() {
        check(usableSpaceBytes() >= COMPRESSION_FREE_SPACE_RESERVE_BYTES) { "archive_insufficient_space" }
    }

    private fun archiveChild(id: String): File? {
        if (id.isBlank() || id.contains('/') || id.contains('\\') || id.contains("..")) return null
        val child = File(archiveRoot, id)
        return if (isDirectArchiveChild(child)) child else null
    }

    private fun isDirectArchiveChild(file: File): Boolean {
        return runCatching {
            file.canonicalFile.parentFile == archiveRoot.canonicalFile
        }.getOrDefault(false)
    }

    private fun isArchiveName(name: String): Boolean = archiveFamily(name) != null

    private fun archiveFamily(name: String): String? = when {
        name.startsWith(MAIN_ARCHIVE_PREFIX) -> MAIN_ARCHIVE_PREFIX
        isSecondaryArchiveName(name) -> DEBUG_ARCHIVE_FAMILY
        else -> null
    }

    private fun sizeOf(file: File): Long {
        return when {
            file.isFile -> file.length()
            file.isDirectory -> file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            else -> 0L
        }
    }

    private fun status(
        mode: ArchiveStorageJobMode,
        stepIndex: Int,
        stepCount: Int,
        messageUk: String,
        messageEn: String,
        itemId: String?,
        phase: ArchiveStorageItemPhase? = null,
        error: String? = null,
        running: Boolean = error == null
    ): ArchiveStorageJobStatus {
        return ArchiveStorageJobStatus(
            mode = mode,
            running = running,
            stepIndex = stepIndex,
            stepCount = stepCount,
            messageUk = messageUk,
            messageEn = messageEn,
            itemId = itemId,
            phase = phase,
            error = error,
            updatedAtMs = clock()
        )
    }

    private data class DeleteOutcome(
        val success: Boolean,
        val error: String?
    )

    private data class ArchiveDatabase(
        val family: String,
        val databaseFile: File
    )

    private fun verificationFailureStatus(itemId: String, error: String): ArchiveStorageJobStatus {
        val verificationFailed = error.startsWith("archive_verification_")
        return status(
            mode = ArchiveStorageJobMode.COMPRESS,
            stepIndex = 0,
            stepCount = 4,
            messageUk = when {
                error == "archive_insufficient_space" -> "Недостатньо вільного місця; вихідну базу збережено"
                verificationFailed -> "Перевірку не завершено; raw архів збережено"
                else -> "Архівацію не завершено; наявні файли збережено"
            },
            messageEn = when {
                error == "archive_insufficient_space" -> "Not enough free space; source database retained"
                verificationFailed -> "Archive verification failed; raw retained"
                else -> "Archiving did not finish; existing files retained"
            },
            itemId = itemId,
            phase = ArchiveStorageItemPhase.FAILED,
            error = error,
            running = false
        )
    }

    companion object {
        const val MAIN_ARCHIVE_PREFIX = "bydcollector_telemetry_"
        const val DEBUG_ARCHIVE_PREFIX = "bydcollector_secondary_"
        const val LEGACY_DEBUG_ARCHIVE_PREFIX = "bydcollector_debug_round_robin_"
        private const val DEBUG_ARCHIVE_FAMILY = "bydcollector_secondary"
        private const val MAX_VERIFICATION_MARKER_BYTES = 256L
        const val ARCHIVE_VERIFICATION_MARKER = ".archive-verification"
        internal const val COMPRESSION_FREE_SPACE_RESERVE_BYTES = 16L * 1024L * 1024L

        fun isSecondaryArchiveName(name: String): Boolean =
            name.startsWith(DEBUG_ARCHIVE_PREFIX) || name.startsWith(LEGACY_DEBUG_ARCHIVE_PREFIX)
    }
}

private fun ArchiveStorageItemState.interrupted(nowMs: Long, errorCode: String): ArchiveStorageItemState = copy(
    phase = ArchiveStorageItemPhase.FAILED,
    updatedAtMs = nowMs,
    completedAtMs = nowMs,
    error = errorCode,
    automaticRetryAtMs = if (operationMode == ArchiveStorageJobMode.COMPRESS) {
        ArchiveStorageRetryPolicy.deadlineAfterFailure(nowMs, automaticRetryCount)
    } else null
)
