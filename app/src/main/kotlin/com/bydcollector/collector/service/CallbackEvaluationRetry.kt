package com.bydcollector.collector.service

/** Limits metadata retries while source records have not reached the business journal. */
internal class CallbackEvaluationRetry {
    @Volatile private var nextCheckElapsedMs = 0L

    fun isDue(nowElapsedMs: Long): Boolean = nowElapsedMs >= nextCheckElapsedMs

    fun awaitProgress(nowElapsedMs: Long) {
        nextCheckElapsedMs = nowElapsedMs + 1_000L
    }

    fun clear() { nextCheckElapsedMs = 0L }

    fun delayMs(evaluationDeadlineMs: Long, nowElapsedMs: Long): Long =
        (maxOf(evaluationDeadlineMs, nextCheckElapsedMs) - nowElapsedMs).coerceAtLeast(1L)
}
