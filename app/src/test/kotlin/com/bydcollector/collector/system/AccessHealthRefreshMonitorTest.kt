package com.bydcollector.collector.system

import android.app.Application
import android.os.Looper
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class AccessHealthRefreshMonitorTest {
    @Test fun accessChecksRunWhileEitherServiceIsConnected() {
        val context = RuntimeEnvironment.getApplication()
        val listener = RecoveryAnchor.NOTIFICATION_LISTENER
        val accessibility = RecoveryAnchor.ACCESSIBILITY_SERVICE
        fun scheduled() = !shadowOf(Looper.getMainLooper()).isIdle
        AccessHealthRefreshMonitor.start(context, listener)
        AccessHealthRefreshMonitor.start(context, accessibility)
        assertTrue(scheduled())
        AccessHealthRefreshMonitor.pause(listener)
        assertTrue(scheduled())
        AccessHealthRefreshMonitor.stop(listener)
        assertTrue(scheduled())
        AccessHealthRefreshMonitor.stop(accessibility)
        assertFalse(scheduled())
    }
}
