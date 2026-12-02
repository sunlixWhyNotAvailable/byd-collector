package com.bydcollector.collector.ha.tailscale

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.bydcollector.collector.util.DurableFiles
import com.bydcollector.collector.BuildConfig
import com.bydcollector.collector.security.AesGcmSecretCipher
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Unlike a missing login, an unreadable key must never silently create a new identity. */
internal object TailscaleStateKey {
    private const val ALIAS = "com.bydcollector.collector.tailscale.v1"
    private val aad = ALIAS.toByteArray(Charsets.UTF_8)

    @Synchronized fun readOrCreate(context: Context): ByteArray {
        check(!BuildConfig.RUNTIME_CLIENT && context.packageName == "com.bydcollector.collector")
        val root = File(context.noBackupFilesDir, "ha-tailscale")
        DurableFiles.ensureDirectory(root)
        val file = File(root, "wrapped-key")
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (DurableFiles.exists(file)) {
            val key = keys.getKey(ALIAS, null) as? SecretKey
                ?: error("Tailscale wrapping key is unavailable; encrypted identity retained")
            val payload = AesGcmSecretCipher.decode(DurableFiles.openRead(file).use { it.readBytes().toString(Charsets.UTF_8) })
                ?: error("Invalid encrypted Tailscale key envelope; identity retained")
            return AesGcmSecretCipher.decrypt(key, payload, aad).also {
                check(it.size == 32) { "Invalid decrypted Tailscale state key length" }
            }
        }
        check(File(root, "state").listFiles().orEmpty().none { it.extension == "state" }) {
            "Tailscale key envelope missing while encrypted state exists; identity retained"
        }
        val key = (keys.getKey(ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val encoded = AesGcmSecretCipher.encode(AesGcmSecretCipher.encrypt(key, bytes, aad))
        try {
            DurableFiles.write(file, encoded.toByteArray(Charsets.UTF_8))
        } catch (error: Throwable) {
            bytes.fill(0)
            throw error
        }
        return bytes
    }
}
