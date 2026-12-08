package com.bydcollector.collector.runtime

import com.bydcollector.collector.runtime.StartupAccessSequence.Step
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupAccessSequenceTest {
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
