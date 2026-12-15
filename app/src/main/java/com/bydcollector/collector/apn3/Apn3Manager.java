package com.bydcollector.collector.apn3;

import android.os.Binder;
import android.os.FileObserver;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Process;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import org.json.JSONObject;

/** One shell writer. Network consumers keep their own UID, lifetime and credentials. */
public final class Apn3Manager implements AutoCloseable {
    public static final int CONFIGURE = 1, CLAIM = 2, RELEASE = 3;
    public static final String CALLBACK = "com.bydcollector.collector.apn3.STATE";
    private static volatile Apn3Manager instance;
    private final int appUid;
    private final BiConsumer<String,String> log;
    private final ScheduledThreadPoolExecutor worker = new ScheduledThreadPoolExecutor(1, r -> {
        Thread thread = new Thread(r, "collector-apn3");
        thread.setDaemon(true);
        return thread;
    });
    private final Apn3Work checks = new Apn3Work(worker);
    private Apn3Timing.Claims claims = new Apn3Timing.Claims();
    private boolean drainPending;
    private final AtomicBoolean queued = new AtomicBoolean();
    private final Map<String, Apn3Routes> sessions = new HashMap<>();
    private volatile int power = -1;
    private volatile boolean enabled, wifi, closed;
    private volatile String state = "";
    private IBinder listener;
    private IBinder.DeathRecipient death;
    private int ownerPid;
    private long ownerStart;
    private Apn3Platform platform;
    private FileObserver observer;
    private ScheduledFuture<?> retry;
    private Apn3Routes guard;
    private Apn3Link link;
    private String token = "";
    private String capability = "pending";
    private boolean verifyPaths;
    private final Set<String> retiring = new HashSet<>();
    private String lastRejection = "";
    private String lastSent = "";

    public Apn3Manager(int appUid, BiConsumer<String,String> log) {
        this.appUid = appUid;
        this.log = (stage, detail) -> {
            String safe = detail.replaceAll("(?<![0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?![0-9])", "[ipv4]");
            if (stage.endsWith("_timing") || stage.equals("cleanup_deferred")) {
                android.util.Log.d("CollectorApn3", stage + " " + safe);
                return;
            }
            // HelperDiagnostics stores at most 512 characters per message. Keep the
            // originating error and its causes in the ordinary diagnostic journal.
            for (int i = 0; i < safe.length(); i += 480) {
                String part = safe.substring(i, Math.min(i + 480, safe.length()));
                log.accept(stage, safe.length() <= 480 ? part : "[" + (i / 480 + 1) + "/"
                        + ((safe.length() + 479) / 480) + "] " + part);
            }
        };
        worker.setRemoveOnCancelPolicy(true);
        instance = this;
        if (Files.exists(Apn3Platform.SHARED.resolve(Apn3Store.FILE))) schedule();
    }

    public static void powerChanged(int raw) {
        Apn3Manager m = instance;
        if (m == null) return;
        int value = raw < 0 || raw > 4 ? -1 : raw == 0 ? 0 : 1;
        if (m.power != value) {
            m.power = value;
            if (m.enabled) m.schedule();
        }
    }

    public static String shellState() {
        Apn3Manager m = instance;
        return m == null ? "" : m.state;
    }

    public static void shellRoute(int op, String epoch, String id, String address) throws Exception {
        Apn3Manager m = instance;
        if (m == null) throw new IOException("APN3 owner unavailable");
        m.operation(op, Process.myPid(), Process.myUid(), epoch, id, "telegram-shell", address);
    }

    public boolean transact(Parcel input, Parcel reply) {
        if (Binder.getCallingUid() != appUid) return false;
        int pid = Binder.getCallingPid();
        int op = input.readInt();
        try {
            if (op == CONFIGURE) {
                IBinder callback = Objects.requireNonNull(input.readStrongBinder());
                boolean selected = input.readInt() != 0;
                boolean connected = input.readInt() != 0;
                // Resolve identity before acknowledging, so a denied /proc read is retried by APP.
                long start = Apn3Platform.processStart(pid);
                worker.execute(() -> {
                    try { configure(callback, pid, start, selected, connected); }
                    catch (Exception e) { failure("configure", e); }
                });
            } else {
                String epoch = input.readString(), id = input.readString(), kind = input.readString();
                if (!"ha".equals(kind) && !"telegram-app".equals(kind)) throw new IOException("Invalid APN3 consumer");
                operation(op, pid, appUid, epoch, id, kind, input.readString());
            }
            reply.writeString("");
        } catch (Exception e) {
            failure("transaction_" + op, e);
            reply.writeString(describe(e));
        }
        return true;
    }

    private void configure(IBinder callback, int pid, long start, boolean selected, boolean connected) throws Exception {
        if (closed) return;
        if (selected && (!enabled || listener != callback) && !"found".equals(capability)) {
            capability = "pending";
        }
        if (listener != callback) {
            IBinder.DeathRecipient next = () -> {
                if (!closed) worker.execute(() -> {
                    if (listener != callback) return;
                    // Binder death retires this process only. The registry rechecks PID/start
                    // before removing an orphan, including after a PID has been recycled.
                    forgetProcess(pid, start);
                    listener = null;
                    enabled = false;
                    lastSent = "";
                    schedule();
                });
            };
            callback.linkToDeath(next, 0);
            if (listener != null && listener.isBinderAlive()) listener.unlinkToDeath(death, 0);
            if (ownerPid != 0 && (ownerPid != pid || ownerStart != start)) forgetProcess(ownerPid, ownerStart);
            listener = callback;
            death = next;
            ownerPid = pid;
            ownerStart = start;
            lastSent = "";
        }
        verifyPaths |= enabled != selected || wifi != connected;
        enabled = selected;
        wifi = connected;
        schedule();
    }

    private void forgetProcess(int pid, long start) {
        String prefix = pid + ":" + start + ":";
        sessions.entrySet().removeIf(item -> {
            if (!item.getKey().startsWith(prefix)) return false;
            checks.cancel(item.getValue());
            return true;
        });
        retiring.removeIf(key -> key.startsWith(prefix));
    }

    private boolean eligible() { return enabled && !closed && power == 0 && !wifi; }

    private void schedule() {
        if (closed || !queued.compareAndSet(false, true)) return;
        worker.execute(() -> { queued.set(false); reconcile(); });
    }

    private Apn3Routes owner(int pid, long start, int uid, String kind, String id) {
        String key = UUID.nameUUIDFromBytes((pid + ":" + start + ":" + uid + ":" + kind + ":" + id)
                .getBytes(StandardCharsets.UTF_8)).toString();
        return new Apn3Routes(platform.store, platform.kernel,
                new Apn3Routes.Owner("com.bydcollector.collector", kind, pid, start, uid, key));
    }

    @SuppressWarnings("deprecation")
    private void initialize() throws Exception {
        if (guard != null) return;
        platform = new Apn3Platform(log, this::eligible);
        Apn3Routes monitor = owner(Process.myPid(), Apn3Platform.processStart(Process.myPid()), Process.myUid(), "observer", "monitor");
        observer = new FileObserver(Apn3Platform.SHARED.toString(), FileObserver.MOVED_TO | FileObserver.DELETE) {
            @Override public void onEvent(int event, String path) {
                if (!Apn3Store.FILE.equals(path) || closed) return;
                worker.execute(() -> {
                    try { if (platform.store.changed()) schedule(); }
                    catch (Exception e) { failure("registry", e); schedule(); }
                });
            }
        };
        observer.startWatching();
        guard = monitor;
    }

    private String serviceStatus() {
        return !enabled ? "disabled" : "found".equals(capability) ? "found" : "failed";
    }

    private void retireLink() {
        token = "";
        link = null;
        checks.cancelAll();
    }

    private void validationEnded(String epoch, Throwable error) {
        if (closed || !token.equals(epoch)) return;
        if (error == null) {
            log.accept("route_lost", "generation=" + guard.generation());
            drainPending = true;
        } else {
            // A failed read retires local sockets but cannot prove a peer's path is lost.
            failure("validation", error);
        }
        retireLink();
        reconcile();
    }

    private void reportClaims() {
        if (claims.count == 0) return;
        log.accept("claim_timing", claims.summary());
        claims = new Apn3Timing.Claims();
    }

    private void reconcile() {
        if (closed) return;
        boolean failed = false;
        try {
            initialize();
            // The service can be available while Wi-Fi/APN2 still owns the transport.
            if (enabled && "pending".equals(capability)) {
                try {
                    platform.capability();
                    capability = "found";
                } catch (Exception error) {
                    capability = "failed";
                    failure("capability", error);
                }
            }
            boolean capable = "found".equals(capability);
            boolean ordinary = wifi || (enabled && platform.ordinaryAvailable());
            boolean checkLink = capable && eligible() && !ordinary;
            Apn3Link next = checkLink ? platform.discover(0) : null;
            String reason = checkLink && next == null ? platform.rejection : "";
            if (!reason.equals(lastRejection)) {
                if (!reason.isEmpty()) log.accept("unavailable", reason);
                lastRejection = reason;
            }
            boolean lost = link != null && (!link.same(next) || !guard.valid());
            if (lost) {
                // Opting out locally never drains a working peer. An old scan can only
                // retire the token that started it, and drain rechecks generation under lock.
                if (enabled && (ordinary || power > 0 || checkLink)) drainPending = true;
                retireLink();
            }
            if (drainPending) {
                guard.drain();
                drainPending = false;
            }
            if (next != null && link == null && platform.stillAllowed(next)) {
                guard.begin(next);
                link = next;
                token = UUID.randomUUID().toString();
            }
            if (link != null) {
                String epoch = token;
                for (Map.Entry<String, Apn3Routes> item : sessions.entrySet()) {
                    Apn3Routes session = item.getValue();
                    if (!retiring.contains(item.getKey()) && guard.generation().equals(session.generation())) {
                        checks.validate(session, verifyPaths, error -> validationEnded(epoch, error));
                    }
                }
            }
            verifyPaths = false;
            guard.recover();
            for (String key : new ArrayList<>(retiring)) release(key, System.nanoTime());
            publish(serviceStatus());
        } catch (Exception error) {
            failed = true;
            failure("reconcile", error);
            retireLink();
            try { publish(serviceStatus()); } catch (Exception notification) {
                failure("notification", notification);
                // A damaged registry must not leave an ACTIVE token in APP or shell.
                try { deliver(new JSONObject().put("token", "").put("source", "").put("status", serviceStatus())); }
                catch (Exception delivery) { failure("retirement_notification", delivery); }
            }
        } finally {
            if (!closed && (enabled || !retiring.isEmpty() || drainPending)) {
                int delay = failed || !retiring.isEmpty() || "found".equals(capability) && eligible() && link == null ? 5 : 30;
                // Peer writes must not keep postponing the full UID check.
                if (retry == null || retry.getDelay(TimeUnit.SECONDS) > delay) {
                    if (retry != null) retry.cancel(false);
                    retry = worker.schedule(() -> {
                        retry = null;
                        reportClaims();
                        verifyPaths = true;
                        reconcile();
                    }, delay, TimeUnit.SECONDS);
                }
            } else {
                if (retry != null) retry.cancel(false);
                retry = null;
                reportClaims();
            }
        }
    }

    private void publish(String capability) throws Exception {
        JSONObject result = new JSONObject().put("token", token).put("source", link == null ? "" : link.source)
                .put("status", capability);
        if (link == null && guard != null) {
            // During handover defer only addresses which are still in the shared registry.
            org.json.JSONArray pins = guard.pinned();
            if (pins != null) result.put("pins", pins);
        }
        deliver(result);
    }

    private void deliver(JSONObject result) throws Exception {
        state = result.toString();
        if (listener == null || state.equals(lastSent)) return;
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(CALLBACK);
            data.writeString(state);
            if (!listener.transact(1, data, null, IBinder.FLAG_ONEWAY)) throw new IOException("APN3 state rejected");
            lastSent = state;
            log.accept("state", "enabled=" + enabled + " power=" + power + " active=" + (link != null)
                    + " capability=" + result.optString("status") + " appUid=" + appUid);
        } finally { data.recycle(); }
    }

    private void release(String key, long queuedAt) {
        Apn3Routes session = sessions.get(key);
        checks.cancel(session);
        try {
            session.release(queuedAt);
            retiring.remove(key);
            sessions.remove(key);
        } catch (Exception error) {
            failure("release", error);
            // Retain this exact session until recovery succeeds, even if the mode was disabled.
            if (retiring.add(key) && !closed) schedule();
        }
    }

    private void operation(int op, int pid, int uid, String epoch, String id, String kind, String address) throws Exception {
        if (op != CLAIM && op != RELEASE || closed) throw new IOException("Invalid or closed APN3 operation");
        UUID.fromString(id);
        AtomicBoolean needed = new AtomicBoolean(true);
        long queuedAt = System.nanoTime();
        Future<?> work = worker.submit(() -> {
            if (uid != 2000 && (pid != ownerPid || listener == null)) throw new IOException("APN3 caller changed");
            initialize();
            long start = uid == 2000 ? Apn3Platform.processStart(pid) : ownerStart;
            String key = pid + ":" + start + ":" + kind + ":" + id;
            Apn3Routes session = sessions.get(key);
            if (op == RELEASE) {
                // The APP may have outlived the previous shell. Reconstruct its exact owner only.
                if (session == null) sessions.put(key, owner(pid, start, uid, kind, id));
                release(key, queuedAt);
                if (link == null) schedule();
                return null;
            }
            try (Apn3Timing timing = new Apn3Timing()) {
                timing.queue = timing.start - queuedAt;
                try {
                    if (!needed.get() || !eligible() || link == null || retiring.contains(key)
                            || !token.equals(epoch) || !platform.stillAllowed(link))
                        throw new IOException("APN3 link retired");
                    if (session == null) {
                        session = owner(pid, start, uid, kind, id);
                        session.join(guard);
                        sessions.put(key, session);
                    }
                    if (!session.generation().equals(guard.generation())) throw new IOException("APN3 generation changed");
                    session.claim(address, () -> needed.get() && eligible() && token.equals(epoch));
                } finally { claims.add(timing); }
            }
            return null;
        });
        if (op == RELEASE) {
            // Observe errors without delaying the next network or holding an APP Binder thread.
            worker.execute(() -> {
                try { work.get(); } catch (Exception error) { failure("release", error); }
            });
            return;
        }
        try { work.get(12, TimeUnit.SECONDS); }
        finally { needed.set(false); }
    }

    private static String describe(Throwable error) {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        String text = trace.toString();
        return text.length() > 16384 ? text.substring(0, 16384) + " [TRUNCATED]" : text;
    }
    private void failure(String stage, Throwable error) { log.accept(stage + "_error", describe(error)); }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        instance = null;
        if (retry != null) retry.cancel(false);
        if (observer != null) observer.stopWatching();
        if (listener != null && listener.isBinderAlive()) listener.unlinkToDeath(death, 0);
        worker.execute(() -> { checks.close(); reportClaims(); });
        worker.shutdown();
        try {
            if (!worker.awaitTermination(2, TimeUnit.SECONDS)) log.accept("shutdown", "pending cleanup at helper exit");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            failure("shutdown", error);
        }
    }
}
