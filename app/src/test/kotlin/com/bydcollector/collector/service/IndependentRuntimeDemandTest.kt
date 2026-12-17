package com.bydcollector.collector.service

import android.app.Application
import android.content.Context
import com.bydcollector.collector.data.direct.DirectHelperOwnerMode
import com.bydcollector.collector.data.remote.DirectTelemetryClient
import com.bydcollector.collector.ui.RuntimeActionStatus
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class IndependentRuntimeDemandTest {
    @Test fun startupFailureRespectsTheLatestPersistedMainRequest() {
        val context = RuntimeEnvironment.getApplication()
        val settings = CollectorSettings(context)
        fun status() = CollectorSettings(context).mainStatusAfterInitFailure()
        settings.setAutoStartEnabled(false)
        settings.setTripHistoryEnabled(true)
        assertEquals(RuntimeActionStatus.STOPPED, status())
        settings.setPollingEnabled(true)
        assertEquals(RuntimeActionStatus.ERROR, status())
        settings.setMainManuallyStopped(true)
        settings.setPollingEnabled(false)
        settings.setAutoStartEnabled(true)
        assertEquals(RuntimeActionStatus.STOPPED, status())
        settings.setMainManuallyStopped(false)
        assertEquals(RuntimeActionStatus.ERROR, status())
        assertTrue(settings.setUserShutdownRequested(true))
        assertEquals(RuntimeActionStatus.STOPPED, status())
    }

    @Test fun featureDemandAndShutdownPersistIndependentlyOfRecordingSwitches() {
        val context = RuntimeEnvironment.getApplication()
        val preferences = context.getSharedPreferences(CollectorSettings.PREFS_NAME, Context.MODE_PRIVATE)
        preferences.edit().clear().commit()
        try {
            var settings = CollectorSettings(context)
            settings.setAutoStartEnabled(false)
            settings.setDebugAutoStartEnabled(false)
            settings.setMainManuallyStopped(true)
            settings.setDebugManuallyStopped(true)
            settings.setTripHistoryEnabled(true)
            settings.setTelegramEnabled(false)
            settings = CollectorSettings(context)
            val trips = settings.runtimeDemand()
            assertFalse(trips.main); assertFalse(trips.debug)
            assertTrue(trips.business); assertTrue(trips.kpi)
            assertTrue(settings.helperReplacementAllowed())
            assertTrue(trips.requiresPersistentOwner)
            assertTrue(RuntimeRecoveryAction.BUSINESS in trips.recoveryActions())
            assertEquals(DirectHelperOwnerMode.APP_GAP_SPOOL, settings.mainHelperOwnerMode())
            settings.setTripHistoryEnabled(false)
            settings.setTelegramEnabled(true)
            assertTrue(CollectorSettings(context).runtimeDemand().business)
            assertTrue(CollectorSettings(context).helperReplacementAllowed())
            settings.setTelegramEnabled(false)
            assertFalse(CollectorSettings(context).runtimeDemand().business)
            assertTrue(CollectorSettings(context).runtimeDemand().kpi)
            assertTrue(CollectorSettings(context).helperReplacementAllowed())
            assertTrue(settings.setUserShutdownRequested(true))
            val stopped = CollectorSettings(context).runtimeDemand()
            assertFalse(stopped.any)
            assertFalse(stopped.business)
            assertFalse(stopped.kpi)
            assertFalse(CollectorSettings(context).helperReplacementAllowed())
            assertTrue(stopped.recoveryActions().isEmpty())
            // Actual Shutdown rejection occurs before any shell/vehicle call; no helper response is substituted.
            assertTrue(settings.markHelperReplacementPending())
            val launcher = DirectTelemetryClient(context)
            assertEquals("helper_launch_failed", assertNotNull(launcher.ensureHelperReady()).category)
            assertEquals("helper_launch_backoff", assertNotNull(launcher.ensureHelperReady()).category)
        } finally { preferences.edit().clear().commit() }
    }
}
