package com.bydcollector.collector.direct

import android.app.Application
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.io.File
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import com.bydcollector.collector.direct.CollectorHelperProtocol as P
import com.bydcollector.collector.data.callback.CallbackQueueStatusTracker
import com.bydcollector.collector.data.callback.CallbackQueuePhase

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = Application::class)
class CallbackBatchWakeTest {
    @Test fun pendingCaptureReservesOneRetryAndActualDrainAllowsEarlierEvaluation() {
        val queue = TelemetryCallbackQueue(1, "boot", "helper")
        val retry = com.bydcollector.collector.service.CallbackEvaluationRetry()
        val event = batch(1, 1).events.single()
        assertTrue(queue.offer(event, 1))
        val acquired = event.receivedElapsedMs
        assertNull(queue.drainDue(acquired))
        retry.awaitProgress(acquired)
        // Repeated wakes, including an expired detector deadline, cannot bypass the reservation.
        for (offset in 1L..499L) {
            assertFalse(retry.isDue(acquired + offset))
            assertEquals(1000L - offset, retry.delayMs(0, acquired + offset))
        }
        val flushed = assertNotNull(queue.drainDue(acquired + TelemetryCallbackBatch.FLUSH_MS))
        assertEquals(event.sequence, flushed.events.single().sequence)
        retry.clear() // the same actual journal-progress boundary used by CollectorService
        assertTrue(retry.isDue(acquired + 500))
        retry.awaitProgress(acquired + 500)
        assertTrue(retry.isDue(acquired + 1500))
        retry.clear() // stop/rebuild cancels the reservation
        assertTrue(retry.isDue(acquired + 501))
    }

    @Test
    fun actualEmptySpoolWaitStaysHealthyAndDeliveryEndsTheIdleWindow() = withTransport { transport ->
        var elapsed = 0L
        val tracker = CallbackQueueStatusTracker(monotonicMs = { elapsed }, wallTimeMs = { 10_000L + elapsed })
        tracker.start()
        assertNull(transport.spool(1).oldest())
        tracker.confirmedEmpty()
        val wakes = LinkedBlockingQueue<Unit>()
        val ready = listener { tracker.idleWaitEnded(); wakes.add(Unit) }
        assertFalse(waitAction(transport, P.TX_CALLBACK_AWAIT, 1, ready))
        tracker.idleWaitStarted(30_000L)
        elapsed = 29_000L
        assertEquals(CallbackQueuePhase.HEALTHY, tracker.snapshot().phase)
        elapsed = 35_001L
        assertEquals(CallbackQueuePhase.WAITING, tracker.snapshot().phase)
        assertEquals(CallbackSpool.AppendResult.SUCCESS, transport.deliver(batch(1, 1), false))
        assertNotNull(wakes.poll(2, TimeUnit.SECONDS))
        tracker.downloadStarted()
        val descriptor = assertNotNull(transport.spool(1).oldest())
        tracker.pendingBatchObserved(10_001L)
        elapsed += 6_000L
        assertEquals(CallbackQueuePhase.WAITING, tracker.snapshot().phase)
        assertEquals(CallbackSpool.AckResult.RELEASED, transport.spool(1).acknowledge(descriptor))
        tracker.pendingBatchCompleted()
        assertNull(transport.spool(1).oldest())
        tracker.confirmedEmpty()
        assertFalse(waitAction(transport, P.TX_CALLBACK_AWAIT, 1, ready))
        tracker.idleWaitStarted(30_000L)
        elapsed += 2_000L
        assertEquals(CallbackQueuePhase.HEALTHY, tracker.snapshot().phase)
        waitAction(transport, P.TX_CALLBACK_CANCEL_WAIT, 1, ready)
        tracker.idleWaitEnded()
        tracker.stop()
        assertEquals(CallbackQueuePhase.UNKNOWN, tracker.snapshot().phase)
    }

    @Test
    fun armRechecksDiskBacklogAndOldCancellationCannotCancelAnotherStreamOrNewWaiter() = withTransport { transport ->
        val wakes = LinkedBlockingQueue<String>()
        val old = listener { wakes.add("old") }
        val current = listener { wakes.add("current") }
        val secondary = listener { wakes.add("secondary") }
        assertFalse(waitAction(transport, P.TX_CALLBACK_AWAIT, 1, old))
        assertFalse(waitAction(transport, P.TX_CALLBACK_AWAIT, 1, current))
        assertFalse(waitAction(transport, P.TX_CALLBACK_AWAIT, 2, secondary))
        waitAction(transport, P.TX_CALLBACK_CANCEL_WAIT, 1, old)
        assertEquals(CallbackSpool.AppendResult.SUCCESS, transport.deliver(batch(1, 1), false))
        assertEquals("current", wakes.poll(2, TimeUnit.SECONDS))
        assertNull(wakes.poll())
        // The arrival happened before this arm; no further producer event is needed to drain it.
        assertTrue(waitAction(transport, P.TX_CALLBACK_AWAIT, 1, old))
        assertEquals(CallbackSpool.AppendResult.SUCCESS, transport.deliver(batch(2, 2), true))
        assertEquals("secondary", wakes.poll(2, TimeUnit.SECONDS))
        assertNull(wakes.poll())
    }

    private fun listener(wake: () -> Unit) = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            assertEquals(P.CALLBACK_TX_READY, code)
            data.enforceInterface(P.CALLBACK_LISTENER_DESCRIPTOR)
            assertEquals(0, data.dataAvail())
            assertEquals(IBinder.FLAG_ONEWAY, flags)
            wake()
            return true
        }
    }

    private fun waitAction(transport: CallbackSpoolBinder, code: Int, stream: Int, listener: IBinder): Boolean {
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeStrongBinder(listener)
            dispatch(transport, code, stream, data, reply)
            assertEquals(P.STATUS_OK, reply.readInt()); assertNull(reply.readString())
            val ready = reply.readInt()
            assertEquals("test-boot", reply.readString())
            assertEquals("test-generation", reply.readString())
            assertEquals(0, reply.dataAvail())
            return ready == 1
        } finally { data.recycle(); reply.recycle() }
    }

    private fun dispatch(transport: CallbackSpoolBinder, code: Int, stream: Int, data: Parcel, reply: Parcel) {
        data.setDataPosition(0)
        assertTrue(transport.onTransact(code, stream, data, reply))
        reply.setDataPosition(0)
    }

    private fun batch(stream: Int, sequence: Int) = TelemetryCallbackBatch("boot", "helper", stream, 1, sequence.toLong(),
        listOf(TelemetryCallbackBatch.Event(sequence.toLong(), 1001, 42, TelemetryCallbackBatch.TYPE_INT,
            sequence, null, 10_000L + sequence, 2_000L + sequence, null, "callback")))

    private fun withTransport(block: (CallbackSpoolBinder) -> Unit) {
        val root = Files.createTempDirectory("batch-wake").toFile()
        try {
            CallbackSpoolBinder(CallbackSpool.openForTest(File(root, "main"), 8L * 1024 * 1024),
                CallbackSpool.openForTest(File(root, "secondary"), 8L * 1024 * 1024)).use(block)
        } finally { root.deleteRecursively() }
    }
}
