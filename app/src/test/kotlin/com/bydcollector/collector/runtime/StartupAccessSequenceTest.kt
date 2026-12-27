package com.bydcollector.collector.runtime

import com.bydcollector.collector.runtime.StartupAccessSequence.Step
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupAccessSequenceTest {
    @Test fun verifiedUpgradeCanOpenBeforeAnswerButNeverOverSettingsOrDuringAuthorization() {
        val owner = RuntimeAccessModel()
        owner.reset("startup", missingClient = false)
        owner.upgradeSetup = true
        assertTrue(owner.flow.begin(resumed = true, focused = true))
        owner.backgroundVisible = true
        assertFalse(owner.canHandOffUpgrade)
        owner.clientReady = true
        assertTrue(owner.canHandOffUpgrade)
        owner.backgroundVisible = false
        owner.backgroundSettingsOpen = true
        assertFalse(owner.canHandOffUpgrade)
        owner.backgroundSettingsOpen = false
        owner.complete(Step.BACKGROUND)
        assertTrue(owner.canHandOffUpgrade)
        assertTrue(owner.flow.begin(resumed = true, focused = true))
        assertFalse(owner.canHandOffUpgrade)
    }

    @Test fun manualRequestReplacesPendingRsaWithoutAdvancingOnItsLateResult() {
        val owner = RuntimeAccessModel()
        owner.reset("startup", missingClient = true)
        owner.complete(Step.BACKGROUND)
        val first = owner.flow
        assertFalse(first.begin(resumed = true, focused = false))
        assertTrue(first.begin(resumed = true, focused = true))
        assertTrue(owner.canRequestAccess)
        owner.retryAdb()
        assertTrue(owner.manualAdb)
        assertTrue(owner.flow.begin(resumed = true, focused = true))
        owner.completeAdb(first, authorized = true)
        assertFalse(owner.canLaunchClient)
        assertTrue(owner.flow.inFlight)
        owner.completeAdb(owner.flow, authorized = false)
        assertEquals(Step.OVERLAY, owner.flow.step)
        owner.complete(Step.OVERLAY)
        owner.complete(Step.INSTALL_SOURCE)
        owner.complete(Step.LOCATION)
        assertFalse(owner.canLaunchClient)
        assertTrue(owner.canRequestAccess)
        owner.retryAdb()
        assertTrue(owner.flow.begin(resumed = true, focused = true))
        owner.completeAdb(owner.flow, authorized = true)
        assertEquals(Step.OVERLAY, owner.flow.step)
        assertFalse(owner.canLaunchClient)
        owner.complete(Step.OVERLAY)
        owner.complete(Step.INSTALL_SOURCE)
        owner.complete(Step.LOCATION)
        assertTrue(owner.canLaunchClient)
        owner.authorizationLost()
        assertTrue(owner.canRequestAccess)
        assertFalse(owner.canLaunchClient)
        assertTrue(owner.beginReminder())
        assertFalse(owner.beginReminder())
        owner.completeReminder(owner.flow, authorized = false)
        assertTrue(owner.canRequestAccess)
        assertFalse(owner.canLaunchClient)
        assertTrue(owner.beginReminder())
        owner.completeReminder(owner.flow, authorized = true)
        assertTrue(owner.canLaunchClient)
    }

    @Test fun onlyNewVisibilityConfirmsFirstLaunchAndInstalledUiNeedsNoAdb() {
        val owner = RuntimeAccessModel()
        owner.reset("startup", missingClient = false)
        while (owner.flow.step != Step.COMPLETE) owner.complete(owner.flow.step)
        assertTrue(owner.canLaunchClient)
        assertFalse(owner.beginReminder()) // Installed UI presents its own reminder.
        assertFalse(owner.clientConfirmed(7))
        owner.awaitingClient = 7
        assertFalse(owner.clientConfirmed(7))
        assertTrue(owner.clientConfirmed(8))
    }

    @Test fun updateRequestAsksInstallSourceThenOverlayAndAdvancesOnDenial() {
        val flow = StartupAccessSequence("update")
        assertEquals(Step.INSTALL_SOURCE, flow.step)
        assertFalse(flow.begin(resumed = false, focused = true))
        assertTrue(flow.begin(resumed = true, focused = true))
        flow.complete(Step.OVERLAY) // a stale callback for another step does not advance
        assertEquals(Step.INSTALL_SOURCE, flow.step)
        flow.complete(Step.INSTALL_SOURCE) // returned from Settings, granted or not
        assertEquals(Step.OVERLAY, flow.step)
        assertTrue(flow.begin(resumed = true, focused = true))
        flow.complete(Step.OVERLAY)
        assertEquals(Step.COMPLETE, flow.step)
        assertFalse(flow.begin(resumed = true, focused = true))
    }

    @Test fun startupAsksInstallerAccessOnlyAfterAdbRsa() {
        val flow = StartupAccessSequence()
        val seen = mutableListOf(flow.step)
        while (flow.step != Step.COMPLETE) {
            flow.complete(flow.step)
            seen += flow.step
        }
        assertEquals(listOf(Step.BACKGROUND, Step.ADB, Step.OVERLAY, Step.INSTALL_SOURCE, Step.LOCATION, Step.COMPLETE), seen)
        assertEquals(Step.COMPLETE, StartupAccessSequence("overlay").apply { complete(Step.OVERLAY) }.step)
    }
}
