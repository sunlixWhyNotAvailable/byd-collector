package com.bydcollector.collector.adb

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec

internal class AdbKeyFailure(val code: String, cause: Throwable? = null) : IOException(code, cause)

/** All access is serialized by AdbLocalClient's process-wide auth gate. */
internal class AdbKeyStore(private val directory: File, private val cancellation: AdbCancellation) {
    private val privateFile = File(directory, "adb_key.priv")
    private val publicFile = File(directory, "adb_key.pub")
    private val legacy = directory.parentFile?.let { File(it, "bydhud_adb_private.pk8") }

    class Identity(val pair: KeyPair, val digest: ByteArray, val migrated: Boolean = false)

    /** Only a confirmed absence of both keys allows creation. A read-only check never writes. */
    fun load(readOnly: Boolean, verifiedDigest: ByteArray? = null): Identity? {
        cancellation.throwIfCancelled()
        val source = when {
            !missing(privateFile) -> privateFile
            legacy != null && !missing(legacy) -> legacy
            !missing(publicFile) -> throw AdbKeyFailure("adb_key_private_missing")
            readOnly -> return null
            else -> return create()
        }
        val privateBytes = stage("adb_key_private_read") { source.readBytes() }
        try {
            val storedPublic = if (missing(publicFile)) null else stage("adb_key_public_read") { publicFile.readBytes() }
            val factory = stage("adb_key_factory") { KeyFactory.getInstance("RSA") }
            val privateKey = stage("adb_key_private_decode") {
                factory.generatePrivate(PKCS8EncodedKeySpec(privateBytes))
            }
            val publicKey = if (storedPublic == null) recoverPublic(factory, privateKey) else {
                stage("adb_key_public_decode") {
                    factory.generatePublic(X509EncodedKeySpec(storedPublic)) as RSAPublicKey
                }
            }
            val publicBytes = storedPublic ?: publicKey.encoded
            val digest = identityDigest(privateBytes, publicBytes)
            // A retained session proves only this exact pair. Always prove a repair before writing.
            if (source != privateFile || storedPublic == null || !digest.contentEquals(verifiedDigest)) {
                verifyPair(privateKey, publicKey)
            }
            val migrate = !readOnly && source == legacy
            if (migrate) saveMissing(privateFile, privateBytes, "adb_key_private_migrate")
            if (!readOnly && storedPublic == null) saveMissing(publicFile, publicBytes, "adb_key_public_write")
            return Identity(KeyPair(publicKey, privateKey), digest, migrate)
        } finally {
            privateBytes.fill(0)
        }
    }

    private fun missing(file: File) = Files.notExists(file.toPath(), LinkOption.NOFOLLOW_LINKS)

    private fun create(): Identity {
        val pair = stage("adb_key_generate") {
            KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        }
        verifyPair(pair.private, pair.public as RSAPublicKey)
        val privateBytes = pair.private.encoded
        try {
            val publicBytes = pair.public.encoded
            saveMissing(privateFile, privateBytes, "adb_key_private_write")
            saveMissing(publicFile, publicBytes, "adb_key_public_write")
            return Identity(pair, identityDigest(privateBytes, publicBytes))
        } finally {
            privateBytes.fill(0)
        }
    }

    private fun identityDigest(privateBytes: ByteArray, publicBytes: ByteArray): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        sha.update(sha.digest(privateBytes))
        return sha.digest(publicBytes)
    }

    private fun recoverPublic(factory: KeyFactory, privateKey: PrivateKey): RSAPublicKey {
        if (privateKey !is RSAPrivateKey) throw AdbKeyFailure("adb_key_public_missing")
        return stage("adb_key_public_recovery") {
            // Some Android providers expose only the modulus. F4 is a candidate, never proof.
            val exponent = (privateKey as? RSAPrivateCrtKey)?.publicExponent ?: RSAKeyGenParameterSpec.F4
            factory.generatePublic(RSAPublicKeySpec(privateKey.modulus, exponent)) as RSAPublicKey
        }
    }

    private fun verifyPair(privateKey: PrivateKey, publicKey: RSAPublicKey) {
        if (publicKey.modulus.bitLength() != 2048 || publicKey.publicExponent.signum() <= 0 ||
            publicKey.publicExponent.bitLength() > 32) throw AdbKeyFailure("adb_key_public_invalid")
        val challenge = ByteArray(32)
        val proof = stage("adb_key_sign_failed") {
            SecureRandom().nextBytes(challenge)
            // Conscrypt's SHA256withRSA signer can reject a BC non-CRT key by re-encoding it.
            // Use the same raw RSA signer as ADB, but with SHA-256 for this local proof.
            Signature.getInstance("NONEwithRSA").run {
                initSign(privateKey)
                update(SHA256_DIGEST_INFO_PREFIX + MessageDigest.getInstance("SHA-256").digest(challenge))
                sign()
            }
        }
        val matches = stage("adb_key_verify_failed") {
            Signature.getInstance("SHA256withRSA").run {
                initVerify(publicKey)
                update(challenge)
                verify(proof)
            }
        }
        if (!matches) throw AdbKeyFailure("adb_key_pair_mismatch")
    }

    private fun saveMissing(target: File, bytes: ByteArray, code: String) {
        cancellation.throwIfCancelled()
        stage(code) {
            Files.createDirectories(directory.toPath())
            val temporary = File.createTempFile(".adb-", ".tmp", directory)
            try {
                temporary.outputStream().use { it.write(bytes); it.fd.sync() }
                cancellation.throwIfCancelled()
                // Same directory, no replacement if the destination appeared in the meantime.
                Files.move(temporary.toPath(), target.toPath())
            } catch (error: Exception) {
                try { Files.deleteIfExists(temporary.toPath()) } catch (cleanup: Exception) { error.addSuppressed(cleanup) }
                throw error
            }
        }
    }

    private inline fun <T> stage(code: String, action: () -> T): T = try {
        action()
    } catch (cancelled: AdbOperationCancelledException) {
        throw cancelled
    } catch (error: Exception) {
        throw AdbKeyFailure(code, error)
    }

    private companion object {
        // DER DigestInfo prefix for SHA-256, verified by the standard SHA256withRSA verifier.
        val SHA256_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, 0x86.toByte(), 0x48, 0x01,
            0x65, 0x03, 0x04, 0x02, 0x01, 0x05, 0x00, 0x04, 0x20
        )
    }
}
