package com.bydcollector.collector.security

import android.content.Context
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class KeystoreRetentionTest {
    @Test fun malformedPayloadRemainsStoredAndDistinctFromAbsent() {
        val context = RuntimeEnvironment.getApplication()
        val prefs = context.getSharedPreferences("keystore_secret_payloads", Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().putString("secret.telegram_bot_token", "invalid-envelope")
            .putString("secret.mqtt_password", "independent-envelope").commit())
        repeat(2) {
            val store = KeystoreSecretStore(context)
            assertTrue(store.contains("telegram_bot_token"))
            assertNull(store.read("absent"))
            val error = assertThrows(SecretAccessException::class.java) { store.read("telegram_bot_token") }
            assertTrue(error.cause is IllegalArgumentException)
            assertEquals("invalid-envelope", prefs.getString("secret.telegram_bot_token", null))
            assertEquals("independent-envelope", prefs.getString("secret.mqtt_password", null))
        }
    }
}
