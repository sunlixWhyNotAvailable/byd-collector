package com.bydcollector.collector.ha

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicLong

enum class HaTransferPhase { IDLE, EXPORTING, BACKOFF }
enum class HaTransferEvent { SENDING, CONFIRMED, BACKOFF, EMPTY, SETTLED }

/** One serial exporter. Only visible transitions reach Dashboard, never individual rows. */
internal class HaTransferActivity(
    private val generation: AtomicLong,
    private val handler: Handler,
    private val publish: (HaTransferPhase) -> Unit
) {
    private var phase = HaTransferPhase.IDLE
    private var sending = false
    private var holdUntil = 0L
    private var expiry: Runnable? = null

    @Synchronized
    fun advance(): Long {
        val next = generation.incrementAndGet()
        clear(HaTransferPhase.IDLE)
        return next
    }

    fun observer(owner: Long): (HaTransferEvent) -> Unit = { event ->
        synchronized(this) {
            if (owner == generation.get()) when (event) {
                HaTransferEvent.SENDING -> {
                    sending = true
                    show(HaTransferPhase.EXPORTING)
                }
                HaTransferEvent.CONFIRMED -> {
                    sending = false
                    holdUntil = SystemClock.elapsedRealtime() + 2_000L
                    show(HaTransferPhase.EXPORTING)
                    checkExpiry()
                }
                HaTransferEvent.BACKOFF -> clear(HaTransferPhase.BACKOFF)
                HaTransferEvent.EMPTY -> if (phase == HaTransferPhase.BACKOFF) clear(HaTransferPhase.IDLE)
                HaTransferEvent.SETTLED -> if (sending) {
                    sending = false
                    checkExpiry()
                }
            }
        }
    }

    private fun checkExpiry() {
        val remaining = holdUntil - SystemClock.elapsedRealtime()
        if (remaining <= 0L) return clear(HaTransferPhase.IDLE)
        if (expiry != null) return
        val task = object : Runnable {
            override fun run() = synchronized(this@HaTransferActivity) {
                // Stop may have cancelled this callback after the looper dequeued it.
                if (expiry !== this) return@synchronized
                expiry = null
                if (!sending && phase == HaTransferPhase.EXPORTING) checkExpiry()
            }
        }
        if (handler.postDelayed(task, remaining)) expiry = task
    }

    private fun clear(next: HaTransferPhase) {
        expiry?.let(handler::removeCallbacks)
        expiry = null
        sending = false
        holdUntil = 0L
        show(next)
    }

    private fun show(next: HaTransferPhase) {
        if (phase == next) return
        try {
            publish(next)
            phase = next
        } catch (error: RuntimeException) {
            // A dashboard failure must never change the outcome of a confirmed write.
            Log.e("HaTransferActivity", "Failed to publish transfer phase $next", error)
        }
    }
}
