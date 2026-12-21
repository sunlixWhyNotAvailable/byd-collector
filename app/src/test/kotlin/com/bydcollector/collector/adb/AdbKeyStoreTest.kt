package com.bydcollector.collector.adb

import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPrivateKey
import java.security.spec.RSAKeyGenParameterSpec
import java.security.spec.RSAPrivateKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AdbKeyStoreTest {
    @get:Rule val home = TemporaryFolder()
    private val directory get() = File(home.root, "adb_keys")
    private val privateFile get() = File(directory, "adb_key.priv")
    private val publicFile get() = File(directory, "adb_key.pub")
    private fun store() = AdbKeyStore(directory, AdbCancellation())

    @Test fun rejectedIdentitySurvivesReopenUntilTheSameKeyIsAcceptedAgain() {
        val fingerprint = AdbKeyHistory.fingerprint(requireNotNull(store().load(false)).pair.public)
        fun reopen() = AdbKeyHistory(directory, fingerprint)
        reopen().signatureRejected()
        assertFalse(reopen().rejected)
        reopen().connected(signed = true)
        val other = AdbKeyHistory(directory, AdbKeyHistory.fingerprint(rsa().public))
        other.connected(signed = false)
        other.signatureRejected()
        assertFalse(other.rejected)
        reopen().signatureRejected()
        val restored = reopen()
        assertTrue(restored.rejected)
        AdbReminder.observe(restored)
        val first = requireNotNull(AdbReminder.pending.value)
        assertTrue(AdbReminder.begin(manual = true, id = first))
        assertFalse(AdbReminder.begin(manual = true, id = first))
        AdbReminder.leftApplication() // System prompt obscures the caller.
        AdbReminder.end()
        AdbReminder.observe(reopen())
        assertEquals(null, AdbReminder.pending.value)
        AdbReminder.leftApplication()
        val next = requireNotNull(AdbReminder.pending.value)
        assertFalse(AdbReminder.begin(manual = true, id = first))
        assertTrue(AdbReminder.begin(manual = true, id = next))
        reopen().connected(signed = true)
        AdbReminder.observe(reopen())
        AdbReminder.end()
        assertFalse(reopen().rejected)
        assertFalse(AdbReminder.begin(manual = true, id = next))
        reopen().signatureRejected()
        AdbReminder.observe(reopen())
        assertEquals(null, AdbReminder.pending.value)
        AdbReminder.leftApplication()
        assertTrue(AdbReminder.begin(manual = true, id = requireNotNull(AdbReminder.pending.value)))
        AdbReminder.leftApplication(userInitiated = true)
        assertEquals(null, AdbReminder.pending.value)
        AdbReminder.end()
        assertTrue(AdbReminder.pending.value != null)
        reopen().connected(signed = false)
        AdbReminder.observe(reopen())
        assertFalse(reopen().rejected)
        assertEquals(null, AdbReminder.pending.value)
        reopen().signatureRejected()
        assertTrue(reopen().rejected)
    }

    @Test fun privateOnlyLegacyKeyWithoutCrtIsProvedBeforeMigration() {
        val pair = rsa()
        val legacy = File(home.root, "bydhud_adb_private.pk8")
        legacy.writeBytes(withoutCrt(pair.private as RSAPrivateKey))

        val inspected = requireNotNull(store().load(readOnly = true))
        assertFalse(inspected.pair.private is RSAPrivateCrtKey)
        assertContentEquals(pair.public.encoded, inspected.pair.public.encoded)
        assertFalse(directory.exists())

        val migrated = requireNotNull(store().load(readOnly = false))
        assertTrue(migrated.migrated)
        assertContentEquals(legacy.readBytes(), privateFile.readBytes())
        assertContentEquals(pair.public.encoded, publicFile.readBytes())
        assertContentEquals(inspected.digest, store().load(readOnly = true)?.digest)
    }

    @Test fun missingPublicKeyIsNeverRecreatedWithAnUnprovenExponent() {
        val pair = rsa(RSAKeyGenParameterSpec.F0)
        directory.mkdir()
        privateFile.writeBytes(withoutCrt(pair.private as RSAPrivateKey))
        val original = privateFile.readBytes()
        val failure = assertFailsWith<AdbKeyFailure> { store().load(readOnly = false) }
        assertEquals("adb_key_pair_mismatch", failure.code)
        assertFalse(publicFile.exists())
        assertContentEquals(original, privateFile.readBytes())

        publicFile.writeBytes(pair.public.encoded)
        assertContentEquals(pair.public.encoded, store().load(readOnly = false)?.pair?.public?.encoded)
    }

    @Test fun changedPairAndOrphanedPublicKeyArePreservedEvenAfterSuccessfulLoad() {
        val initial = requireNotNull(store().load(readOnly = false))
        val other = rsa().public.encoded
        publicFile.writeBytes(other)
        for (readOnly in listOf(true, false)) {
            val failure = assertFailsWith<AdbKeyFailure> { store().load(readOnly, initial.digest) }
            assertEquals("adb_key_pair_mismatch", failure.code)
            assertContentEquals(initial.pair.private.encoded, privateFile.readBytes())
            assertContentEquals(other, publicFile.readBytes())
        }
        assertTrue(privateFile.delete())
        val failure = assertFailsWith<AdbKeyFailure> { store().load(readOnly = false) }
        assertEquals("adb_key_private_missing", failure.code)
        assertFalse(privateFile.exists())
        assertContentEquals(other, publicFile.readBytes())
    }

    private fun rsa(exponent: BigInteger = RSAKeyGenParameterSpec.F4) =
        KeyPairGenerator.getInstance("RSA").apply {
            initialize(RSAKeyGenParameterSpec(2048, exponent))
        }.generateKeyPair()

    private fun withoutCrt(key: RSAPrivateKey) = KeyFactory.getInstance("RSA")
        .generatePrivate(RSAPrivateKeySpec(key.modulus, key.privateExponent)).encoded
}
