// Adapted from BYD Extend shared APN3 v1 (b7197f5), AGPL-3.0.
package com.bydcollector.collector.apn3;

import java.util.concurrent.TimeUnit;

/** Per-caller timing, including nested registry transactions. No process-wide counters. */
final class Apn3Timing implements AutoCloseable {
    private static final ThreadLocal<Apn3Timing> local = new ThreadLocal<>();
    private final Apn3Timing parent = local.get();
    final long start = System.nanoTime();
    long queue, lockWait, held, longestHold, command, binder, save;

    /** Single writer. One aggregate per reconcile interval, not one entry per destination. */
    static final class Claims {
        int count;
        long queue, longestQueue, lockWait, held, longestHold, command, binder, save, total;

        void add(Apn3Timing sample) {
            count++;
            queue += sample.queue;
            longestQueue = Math.max(longestQueue, sample.queue);
            lockWait += sample.lockWait;
            held += sample.held;
            longestHold = Math.max(longestHold, sample.longestHold);
            command += sample.command;
            binder += sample.binder;
            save += sample.save;
            total += System.nanoTime() - sample.start;
        }

        String summary() {
            return "claims=" + count + " total_ms=" + ms(total) + " queue_ms=" + ms(queue)
                    + " max_queue_ms=" + ms(longestQueue) + " registry_wait_ms=" + ms(lockWait)
                    + " registry_held_ms=" + ms(held) + " max_hold_ms=" + ms(longestHold)
                    + " ip_ms=" + ms(command) + " binder_ms=" + ms(binder) + " save_ms=" + ms(save);
        }
    }

    Apn3Timing() { local.set(this); }
    static Apn3Timing current() { return local.get(); }
    static long ms(long nanos) { return TimeUnit.NANOSECONDS.toMillis(nanos); }
    void unlock(long acquired) {
        long duration = System.nanoTime() - acquired;
        held += duration;
        longestHold = Math.max(longestHold, duration);
    }
    String summary() {
        return "total_ms=" + ms(System.nanoTime() - start) + " queue_ms=" + ms(queue)
                + " registry_wait_ms=" + ms(lockWait) + " registry_held_ms=" + ms(held)
                + " max_hold_ms=" + ms(longestHold) + " ip_ms=" + ms(command)
                + " binder_ms=" + ms(binder) + " save_ms=" + ms(save);
    }
    @Override public void close() {
        if (parent == null) local.remove();
        else local.set(parent);
    }
}
