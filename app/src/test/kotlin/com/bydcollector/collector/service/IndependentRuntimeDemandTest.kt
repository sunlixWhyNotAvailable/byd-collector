package com.bydcollector.collector.service

import android.app.Application
import android.content.Context
import com.bydcollector.collector.data.direct.DirectHelperOwnerMode
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class IndependentRuntimeDemandTest {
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
            assertTrue(trips.requiresPersistentOwner)
            assertTrue(RuntimeRecoveryAction.BUSINESS in trips.recoveryActions())
            assertEquals(DirectHelperOwnerMode.APP_GAP_SPOOL, settings.mainHelperOwnerMode())
            settings.setTripHistoryEnabled(false)
            settings.setTelegramEnabled(true)
            assertTrue(CollectorSettings(context).runtimeDemand().business)
            settings.setTelegramEnabled(false)
            assertFalse(CollectorSettings(context).runtimeDemand().business)
            assertTrue(CollectorSettings(context).runtimeDemand().kpi)
            assertTrue(settings.setUserShutdownRequested(true))
            val stopped = CollectorSettings(context).runtimeDemand()
            assertFalse(stopped.any)
            assertFalse(stopped.business)
            assertFalse(stopped.kpi)
            assertTrue(stopped.recoveryActions().isEmpty())
        } finally { preferences.edit().clear().commit() }
    }
}
