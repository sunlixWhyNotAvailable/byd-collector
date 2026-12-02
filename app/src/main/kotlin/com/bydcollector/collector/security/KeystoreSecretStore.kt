package com.bydcollector.collector.security

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.bydcollector.collector.BuildConfig
import com.bydcollector.collector.BydCollectorApplication
import com.bydcollector.collector.util.diagnosticDetail
import com.bydcollector.collector.util.dispatchOperationalEvent
import com.bydcollector.collector.util.sharedOperationalEventExecutor
import java.io.IOException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SecretAccessException(
    val secretName: String,
    val operation: String,
    val originalType: String,
    val diagnostic: String,
    cause: Throwable? = null
) : IllegalStateException("Secret $operation unavailable ($secretName; $originalType)\n$diagnostic", cause)

/** A missing value is null; an unavailable value remains stored and raises a typed failure. */
class KeystoreSecretStore(private val context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)

    fun read(name: String): String? = access("read", name) {
        if (BuildConfig.RUNTIME_CLIENT) remote("read", name).getString("value")
        else synchronized(STORE_LOCK) { readLocked(name) }
    }

    fun contains(name: String): Boolean = access("contains", name) {
        if (BuildConfig.RUNTIME_CLIENT) remote("contains", name).getBoolean("present")
        else synchronized(STORE_LOCK) { preferences.contains(payloadKey(name)) }
    }

    fun write(name: String, value: String): Boolean = access("write", name) {
        if (BuildConfig.RUNTIME_CLIENT) remote("write", name, value).getBoolean("ok")
        else synchronized(STORE_LOCK) {
            val plaintext = value.toByteArray(Charsets.UTF_8)
            try {
                val payload = AesGcmSecretCipher.encrypt(keyForWriteLocked(), plaintext, name.toByteArray(Charsets.UTF_8))
                replacePayloadLocked(payloadKey(name), AesGcmSecretCipher.encode(payload))
            } finally { plaintext.fill(0) }
        }
    }

    fun clear(name: String): Boolean = access("clear", name) {
        if (BuildConfig.RUNTIME_CLIENT) remote("clear", name).getBoolean("ok")
        else synchronized(STORE_LOCK) { replacePayloadLocked(payloadKey(name), null) }
    }

    /** Only explicit callers may clear secrets; failures never call this operation. */
    fun clearAll(): Boolean = access("clear_all", "all") {
        check(!BuildConfig.RUNTIME_CLIENT) { "UI cannot clear all runtime secrets" }
        synchronized(STORE_LOCK) {
            check(preferences.edit().clear().commit()) { "Could not persist explicit secret clearing" }
            true
        }
    }

    private fun readLocked(name: String): String? {
        val encoded = preferences.getString(payloadKey(name), null) ?: return null
        val payload = AesGcmSecretCipher.decode(encoded)
            ?: throw IllegalArgumentException("Stored encrypted payload has an invalid format")
        val key = loadKeyStore().getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw UnrecoverableKeyException("Shared key is unavailable; encrypted payloads retained")
        val plaintext = AesGcmSecretCipher.decrypt(key, payload, name.toByteArray(Charsets.UTF_8))
        return try { plaintext.toString(Charsets.UTF_8) } finally { plaintext.fill(0) }
    }

    private fun keyForWriteLocked(): SecretKey {
        val keys = loadKeyStore()
        (keys.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        if (keys.containsAlias(KEY_ALIAS) || preferences.all.keys.any { it.startsWith(PAYLOAD_PREFIX) })
            throw UnrecoverableKeyException("Cannot replace shared key while encrypted payloads or an existing alias remain")
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }

    private fun replacePayloadLocked(key: String, encoded: String?): Boolean {
        val previous = preferences.getString(key, null)
        fun save(value: String?) = preferences.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.commit()
        try {
            if (!save(encoded)) throw IOException("Encrypted payload preference commit failed")
        } catch (error: Exception) {
            // SharedPreferences changes its memory before reporting a failed disk commit.
            try { if (!save(previous)) throw IOException("Encrypted payload rollback commit failed") }
            catch (rollback: Exception) { error.addSuppressed(rollback) }
            throw error
        }
        return true
    }

    private fun remote(operation: String, name: String, value: String? = null): Bundle {
        val result = com.bydcollector.collector.runtime.RuntimeEndpoint.call(context, "secret.$operation", Bundle().apply {
            putString("name", name)
            value?.let { putString("value", it) }
        })
        result.getString("secretErrorType")?.let { type ->
            throw SecretAccessException(name, operation, type, result.getString("secretErrorDetail").orEmpty())
        }
        return result
    }

    private inline fun <T> access(operation: String, name: String, action: () -> T): T {
        require(name.isNotBlank()) { "Secret name must not be blank" }
        val identity = "$operation:$name"
        return try {
            action().also { failures.remove(identity) }
        } catch (error: Exception) {
            val failure = error as? SecretAccessException ?: SecretAccessException(
                name, operation, error.javaClass.name, error.diagnosticDetail("operation=secret_$operation secret=$name"), error)
            if (failures.put(identity, failure.diagnostic) != failure.diagnostic) {
                try {
                    android.util.Log.e("CollectorKeystore", failure.diagnostic)
                    val app = context.applicationContext as? BydCollectorApplication
                    if (!BuildConfig.RUNTIME_CLIENT && app != null) {
                        val wall = Instant.now().toString()
                        val elapsed = SystemClock.elapsedRealtime()
                        dispatchOperationalEvent(sharedOperationalEventExecutor) {
                            app.operationalEventJournal.append(wall, elapsed, "keystore", "secret_access_failed", failure.diagnostic)
                        }
                    }
                } catch (logging: Exception) { failure.addSuppressed(logging) }
            }
            throw failure
        }
    }

    private fun payloadKey(name: String) = "$PAYLOAD_PREFIX$name"
    private fun loadKeyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
        const val KEY_ALIAS = "com.bydcollector.collector.secret_store.v1"
        const val PREFERENCES_NAME = "keystore_secret_payloads"
        const val PAYLOAD_PREFIX = "secret."
        val STORE_LOCK = Any()
        val failures = ConcurrentHashMap<String, String>()
    }
}
