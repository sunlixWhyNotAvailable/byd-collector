package com.bydcollector.collector.update

import android.content.pm.PackageManager
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UpdateApkVerifierTest {
    @Suppress("DEPRECATION")
    @Test fun archiveSignersAreRequestedWithLegacyFlagOnEveryApiLevel() {
        // Android 9-10 parse archive certificates only when GET_SIGNATURES is present.
        assertEquals(PackageManager.GET_SIGNATURES, UpdateApkVerifier.archiveSignatureFlags(26))
        for (sdk in listOf(28, 29, 30, 33)) {
            val flags = UpdateApkVerifier.archiveSignatureFlags(sdk)
            assertTrue(flags and PackageManager.GET_SIGNATURES != 0, "sdk=$sdk")
            assertTrue(flags and PackageManager.GET_SIGNING_CERTIFICATES != 0, "sdk=$sdk")
        }
    }

    @Test fun unreadableArchiveSignerIsNotReportedAsMismatch() {
        val installed = setOf("bb", "aa")
        assertNull(UpdateApkVerifier.signerFailure(29, setOf("aa", "bb"), installed))
        assertEquals("APK signer unavailable: sdk=29 archive_signers=0 installed=[aa, bb]",
            UpdateApkVerifier.signerFailure(29, emptySet(), installed))
        assertEquals("APK signing certificate mismatch: archive=[cc] installed=[aa, bb]",
            UpdateApkVerifier.signerFailure(30, setOf("cc"), installed))
    }
}
