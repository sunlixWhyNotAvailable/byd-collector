package com.bydcollector.collector.direct

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import com.bydcollector.collector.direct.CollectorHelperProtocol as P

class BusinessStreamProtocolTest {
    @Test fun saturatedBusinessQueueConsumesSeedBudgetAndLeavesBoundaryOneShot() {
        val queue = TelemetryCallbackQueue(4, "boot", "generation", 7)
        fun offer(state: HelperCallbackController.AcquisitionState, at: Long, reason: String) {
            val value = TelemetryCallbackBatch.Event(at, 1009, 1145045000, 1, 558, null, at, at, null, "usable")
            assertEquals(false, state.offerBusinessSeed(queue, value, 3, TelemetryCallbackQueue.MAX_RETAINED_BYTES, reason))
        }
        val state = HelperCallbackController.AcquisitionState()
        offer(state, 100, "initial_seed")
        assertEquals(600L, state.nextDueElapsedMs)
        offer(state, 600, "initial_seed")
        assertEquals(2100L, state.nextDueElapsedMs)
        offer(state, 2100, "initial_seed")
        assertEquals(Long.MAX_VALUE, state.nextDueElapsedMs)
        assertEquals(3, state.seedAttempts)
        val boundary = HelperCallbackController.AcquisitionState()
        offer(boundary, 2200, "trip_boundary_seed")
        assertEquals(Long.MAX_VALUE, boundary.nextDueElapsedMs)
    }

    @Test fun measuredBusinessReadsHaveTheirOwnDiagnosticWindow() {
        // Clock values are calculation inputs; this checks stream accounting, not CPU measurement.
        val window = com.bydcollector.collector.diagnostics.BoundedProcessWindow({ 1000L }, { 0L })
        window.recordPollDuration(4, 3)
        window.recordPollDuration(4, 7)
        val snapshot = window.currentSnapshot()
        assertEquals(2L, snapshot.business().totalSamples())
        assertEquals(0L, snapshot.main().totalSamples())
        assertEquals(0L, snapshot.secondary().totalSamples())
        assertEquals(7L, snapshot.business().maxMs())
    }

    @Test fun recordingTogglesDoNotRevokeBusinessLeaseOrAutonomy() {
        val state = HelperStreamRuntimeState()
        val claim = state.claim("owner", P.STREAM_BUSINESS, 100)
        val token = claim.controllerToken
        val epoch = claim.businessEpoch
        assertEquals(P.STATUS_OK, state.setAutonomyAllowed(token, 4, epoch, 1, 101).status)
        assertEquals(P.STATUS_OK, state.renew(token, 4, epoch, 102).status)
        for (stream in listOf(1, 2)) {
            val before = state.snapshot(stream, 103)
            val recordingEpoch = if (stream == 1) before.mainEpoch else before.secondaryEpoch
            val start = state.setDesired(token, stream, recordingEpoch, 1, 104)
            assertEquals(P.STATUS_OK, start.status)
            val stopEpoch = if (stream == 1) start.mainEpoch else start.secondaryEpoch
            assertEquals(P.STATUS_OK, state.setDesired(token, stream, stopEpoch, 0, 105).status)
            assertEquals(P.STATUS_OK, state.authorizeLive(token, 4, epoch, 106))
        }
        assertTrue(state.callbackCaptureAllowed(4, 10_000))
        assertEquals(epoch, state.snapshot(4, 10_000).businessEpoch)
        state.setDesired(token, 4, epoch, 0, 10_001)
        assertEquals(false, state.callbackCaptureAllowed(4, 10_002))
    }

    @Test fun businessBatchRoundTripRetainsRawOrderAndIdentity() {
        val queue = TelemetryCallbackQueue(4, "boot", "generation", 7)
        val first = TelemetryCallbackBatch.Event(1, 1009, 1145045000, 1, 558, null,
            1000, 100, null, "usable")
        val second = TelemetryCallbackBatch.Event(2, 1009, 1145045016, 2,
            0.1f.toRawBits(), null, 1001, 101, null, "callback")
        assertTrue(queue.offer(first, 3))
        assertTrue(queue.offer(second, 3))
        val batch = assertNotNull(queue.drain())
        val decoded = TelemetryCallbackBatch.decode(batch.encode())
        assertEquals(4, decoded.stream)
        assertEquals(7, decoded.sourceEpoch)
        assertEquals(listOf(558, 0.1f.toRawBits()), decoded.events.map { it.rawBits })
        assertEquals(listOf(1L, 2L), decoded.events.map { it.sequence })
        assertEquals(batch.eventIdentity(first), decoded.eventIdentity(decoded.events.first()))
    }
}
