package com.bydcollector.collector.adb

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.PublicKey

/** Only the owner writes this record, under the same lock as the ADB handshake. */
internal class AdbKeyHistory(val directory: File, val fingerprint: String) {
    private val file = File(directory, "authorization")
    private var persisted = try {
        if (Files.notExists(file.toPath())) "" else file.readText()
    } catch (error: Exception) {
        AdbReminder.reportFailure("read", error)
        ""
    }

    private var record = persisted
    val rejected get() = record == "rejected:$fingerprint"
    private val previouslyAccepted get() = rejected || record == "accepted:$fingerprint"

    fun connected(signed: Boolean) {
        // An open daemon clears a refusal but cannot establish trust in an unknown key.
        if (signed || previouslyAccepted) save("accepted:$fingerprint")
    }

    fun signatureRejected() {
        if (previouslyAccepted) save("rejected:$fingerprint")
    }

    private fun save(value: String) {
        record = value
        if (value == persisted) return
        try {
            Files.createDirectories(directory.toPath())
            val temp = File(directory, "authorization.tmp")
            temp.writeText(value)
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            persisted = value
        } catch (error: Exception) {
            // Keep the observed handshake valid for this process even when storage fails.
            AdbReminder.reportFailure("write", error)
        }
    }

    companion object {
        fun fingerprint(key: PublicKey): String = MessageDigest.getInstance("SHA-256")
            .digest(key.encoded).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
