package com.bydcollector.collector.system

import android.app.Application
import android.content.ComponentName
import android.provider.Settings
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class AccessibilityAccessTest {
    private val context = RuntimeEnvironment.getApplication()
    private val ours = RecoveryAnchor.ACCESSIBILITY_SERVICE.component(context)
    private val hud = "com.bydhud.app/.NavAccessibilityService"
    private val cloud = "com.bydvpn.app/com.bydvpn.app.StartAnchorService"

    private fun save(list: String?) = Settings.Secure.putString(
        context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list)
    private fun row() = RequiredAccessChecker.check(context).single { it.key == "accessibility_service" }
    private fun grants() = RequiredAccessChecker.missingShellGrantCommands(context).count { "accessibility" in it }

    @Test fun ourServiceGoesLastAndOtherEntriesStayAsTheyWere() {
        val added = ours.flattenToString()
        for (empty in listOf(null, "", "null")) {
            assertEquals(added, RequiredAccessChecker.accessibilityListWith(empty, ours))
        }
        assertEquals("$hud:$cloud:$added", RequiredAccessChecker.accessibilityListWith("$hud:$cloud", ours))
        assertEquals("$hud:$added", RequiredAccessChecker.accessibilityListWith("$hud:", ours))
        // DiLink on Leopard 5 starts its list with a separator.
        assertEquals(":$hud:$added", RequiredAccessChecker.accessibilityListWith(":$hud", ours))
        assertEquals(added, RequiredAccessChecker.accessibilityListWith(":", ours))
        assertEquals(ours, ComponentName.unflattenFromString(added))
    }

    @Test fun anUnrecognizedListIsReportedAndNeverReplaced() {
        for (unknown in listOf("java.lang.SecurityException: denied", "$hud:broken", "a/b' ; reboot")) {
            assertNull(RequiredAccessChecker.accessibilityListWith(unknown, ours))
            save(unknown)
            assertFalse(row().enabled)
            assertTrue(unknown in row().detail)
            assertEquals(0, grants())
        }
    }

    @Test fun accessIsMissingUntilTheServiceIsListedInEitherForm() {
        save(null)
        assertFalse(row().enabled)
        assertEquals(1, grants())
        assertTrue(RequiredAccessChecker.hasMissingRequiredAccess(context))
        // Android rewrites the whole list in the short form.
        for (form in listOf(ours.flattenToString(), ours.flattenToShortString())) {
            save("$hud:$form:$cloud")
            assertTrue(row().enabled)
            assertEquals(0, grants())
        }
        save("$hud:$cloud")
        assertFalse(row().enabled)
        assertEquals(1, grants())
    }
}
