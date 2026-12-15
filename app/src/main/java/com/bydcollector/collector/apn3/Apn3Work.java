// Adapted from BYD Extend shared APN3 v1 (b7197f5), AGPL-3.0.
package com.bydcollector.collector.apn3;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** The owner serializes writes and completion. Only immutable path scans leave that queue. */
final class Apn3Work implements AutoCloseable {
    private final ExecutorService owner;
    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "collector-apn3-check");
        t.setDaemon(true);
        return t;
    });
    private final Map<Apn3Routes,FutureTask<Boolean>> pending = new HashMap<>();
    private final Map<Apn3Routes,Consumer<Throwable>> repeatFull = new HashMap<>();

    Apn3Work(ExecutorService owner) { this.owner = owner; }

    static void check(BooleanSupplier needed) throws IOException {
        if (!needed.getAsBoolean()) throw new IOException("APN3 request cancelled or session retired");
    }

    void validate(Apn3Routes session, boolean full, Consumer<Throwable> lost) {
        if (pending.containsKey(session)) {
            if (full) repeatFull.put(session, lost);
            return;
        }
        Apn3Routes.Validation scan = session.validation();
        if (scan.size() == 0) return;
        long queued = System.nanoTime();
        FutureTask<Boolean> task = new FutureTask<Boolean>(() ->
                scan.run(full, queued, () -> !Thread.currentThread().isInterrupted())) {
            @Override protected void done() {
                if (isCancelled() || owner.isShutdown()) return;
                try { owner.execute(() -> finish(session, this, lost)); }
                catch (RejectedExecutionException stopped) {
                    if (!owner.isShutdown()) throw stopped;
                }
            }
        };
        pending.put(session, task);
        reader.execute(task);
    }

    private void finish(Apn3Routes session, FutureTask<Boolean> task, Consumer<Throwable> lost) {
        if (!pending.remove(session, task)) return;
        Consumer<Throwable> repeat = repeatFull.remove(session);
        try {
            if (!task.get()) lost.accept(null);
            else if (repeat != null) validate(session, true, repeat);
        } catch (ExecutionException e) {
            lost.accept(e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            lost.accept(e);
        }
    }

    void cancel(Apn3Routes session) {
        repeatFull.remove(session);
        FutureTask<Boolean> task = pending.remove(session);
        if (task != null) task.cancel(true);
    }

    void cancelAll() {
        for (Apn3Routes session : new ArrayList<>(pending.keySet())) cancel(session);
    }

    @Override public void close() {
        cancelAll();
        reader.shutdownNow();
    }
}
