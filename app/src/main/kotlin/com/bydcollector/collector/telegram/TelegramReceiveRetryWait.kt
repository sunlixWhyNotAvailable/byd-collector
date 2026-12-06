package com.bydcollector.collector.telegram

import java.util.concurrent.TimeUnit

/** One receiver generation owns this wait; network signals cannot revive a stopped owner. */
internal class TelegramReceiveRetryWait {
    private val lock = Object()
    private var revision = 0L
    private var stopped = false

    fun revision(): Long = synchronized(lock) { revision }

    fun networkRecovered(nextRevision: Long): Boolean = synchronized(lock) {
        if (stopped || nextRevision <= revision) return@synchronized false
        revision = nextRevision
        lock.notifyAll()
        true
    }

    fun stop() = synchronized(lock) {
        stopped = true
        lock.notifyAll()
    }

    /** Returns true only when a newer network edge shortened a transport-error delay. */
    fun await(attemptRevision: Long, delayMs: Long, allowNetworkWake: Boolean): Boolean {
        require(delayMs >= 0)
        val started = System.nanoTime()
        val timeout = TimeUnit.MILLISECONDS.toNanos(delayMs)
        synchronized(lock) {
            while (true) {
                if (stopped) throw InterruptedException("Telegram receiver owner stopped")
                if (allowNetworkWake && revision > attemptRevision) return true
                val remaining = timeout - (System.nanoTime() - started)
                if (remaining <= 0) return false
                TimeUnit.NANOSECONDS.timedWait(lock, remaining)
            }
        }
    }
}
