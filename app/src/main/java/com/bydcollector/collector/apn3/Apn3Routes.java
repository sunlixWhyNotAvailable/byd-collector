// Adapted from BYD Extend shared APN3 v1 (b7197f5), AGPL-3.0.
package com.bydcollector.collector.apn3;

import org.json.JSONObject;
import java.io.IOException;
import java.util.*;
import java.util.function.BooleanSupplier;

/** Cooperative IPv4 host routes. Kernel inventory alone never proves ownership. */
final class Apn3Routes {
    static final int RELEASE_BATCH = 8;

    interface Removal { void remove(String host, Apn3Link link) throws Exception; }
    interface Kernel {
        default Removal remover() throws Exception { return (host, link) -> write(false, host, link); }
        default void timing(String name, String details) {}
        String table(int id) throws Exception;
        String selected(String host, String source, int uid) throws Exception;
        void write(boolean add, String host, Apn3Link link) throws Exception;
        boolean matches(Apn3Link link) throws Exception;
        boolean legacyConflict(String host) throws Exception;
        boolean dead(int pid, long start) throws Exception;
        void event(String name, String detail);
        void failure(String name, Throwable error);
        boolean missing(Throwable error) throws Exception;
    }

    static final class Owner {
        final String app, consumer, session;
        final int pid, uid;
        final long start;
        Owner(String app, String consumer, int pid, long start, int uid) {
            this(app, consumer, pid, start, uid, UUID.randomUUID().toString());
        }
        Owner(String app, String consumer, int pid, long start, int uid, String key) {
            this.app = app;
            this.consumer = consumer;
            this.pid = pid;
            this.start = start;
            this.uid = uid;
            session = key;
        }
        boolean present(JSONObject row) throws Exception {
            JSONObject user = row.getJSONObject("owners").optJSONObject(session);
            return user != null && app.equals(user.getString("app")) && consumer.equals(user.getString("consumer"))
                    && user.getInt("pid") == pid && user.getLong("start") == start && user.getInt("uid") == uid;
        }
        JSONObject json() throws Exception {
            return new JSONObject().put("app", app).put("consumer", consumer)
                    .put("pid", pid).put("start", start).put("uid", uid);
        }
    }

    private final Apn3Store store;
    private final Kernel kernel;
    private final Owner owner;
    private String generation;
    private Apn3Link link;
    private final Map<String,String> claims = new LinkedHashMap<>();

    Apn3Routes(Apn3Store store, Kernel kernel, Owner owner) {
        this.store = store;
        this.kernel = kernel;
        this.owner = owner;
    }

    private static List<String> keys(JSONObject object) {
        List<String> result = new ArrayList<>();
        for (Iterator<String> it = object.keys(); it.hasNext();) result.add(it.next());
        return result;
    }

    private static JSONObject validate(JSONObject state) throws Exception {
        String phase = state.getString("phase");
        if (!phase.equals("ACTIVE") && !phase.equals("DRAINING")) throw new IOException("Invalid APN3 phase");
        String current = state.getString("generation");
        if (!current.isEmpty() || phase.equals("ACTIVE")) {
            UUID.fromString(current);
            Apn3Link.parse(state.getJSONObject("link"));
        }
        JSONObject routes = state.getJSONObject("routes");
        for (String ip : keys(routes)) {
            if (!Apn3Link.ipv4(ip)) throw new IOException("Invalid APN3 prefix");
            JSONObject row = routes.getJSONObject(ip);
            Apn3Link actual = Apn3Link.parse(row);
            UUID.fromString(row.getString("generation"));
            if (current.equals(row.getString("generation")) && !actual.same(Apn3Link.parse(state.getJSONObject("link"))))
                throw new IOException("Inconsistent APN3 link for " + ip);
            String status = row.getString("state");
            if (!Arrays.asList("owned","borrowed","pending_add","pending_delete","uncertain").contains(status))
                throw new IOException("Unknown APN3 route state");
            JSONObject users = row.getJSONObject("owners");
            if (users.length() != 0 && status.equals("pending_delete")) throw new IOException("Live pending delete");
            for (String session : keys(users)) {
                UUID.fromString(session);
                JSONObject user = users.getJSONObject(session);
                if (user.getString("app").isEmpty() || user.getString("consumer").isEmpty()
                        || user.getInt("uid") <= 0 || user.getInt("pid") <= 0 || user.getLong("start") < 0)
                    throw new IOException("Invalid APN3 owner");
            }
        }
        return routes;
    }

    void begin(Apn3Link next) throws Exception {
        generation = store.locked(state -> {
            validate(state);
            if ("ACTIVE".equals(state.getString("phase"))) {
                if (next.same(Apn3Link.parse(state.getJSONObject("link")))) return state.getString("generation");
                markDraining(state);
            }
            String id = UUID.randomUUID().toString();
            store.save(state.put("generation", id).put("link", next.json()).put("phase", "ACTIVE"));
            return id;
        });
        link = next;
        kernel.event("generation", "id=" + generation + " " + link);
    }

    /** A consumer may only join the generation already opened by its monitor.
     * claim() rechecks this identity under the shared lock before touching the kernel. */
    void join(Apn3Routes monitor) throws IOException {
        if (monitor.generation == null || monitor.link == null) throw new IOException("No active APN3 monitor");
        generation = monitor.generation;
        link = monitor.link;
    }

    private void markDraining(JSONObject state) throws Exception {
        if ("ACTIVE".equals(state.getString("phase"))) {
            store.save(state.put("phase", "DRAINING"));
            kernel.event("draining", "id=" + state.getString("generation"));
        }
    }

    void drain() throws Exception {
        if (generation == null) return;
        store.locked(state -> {
            validate(state);
            if (generation.equals(state.getString("generation"))) markDraining(state);
            return null;
        });
    }

    String generation() { return generation; }
    private boolean current(JSONObject state) throws Exception {
        return generation != null && generation.equals(state.getString("generation"))
                && "ACTIVE".equals(state.getString("phase")) && link.same(Apn3Link.parse(state.getJSONObject("link")));
    }

    // Only the writer changes claims. A scan owns a frozen set, so a concurrent CLAIM
    // neither invalidates the scan nor inherits a verification it did not perform.
    final class Validation {
        private final Map<String,String> checking = new LinkedHashMap<>(claims);

        int size() { return checking.size(); }

        private boolean intact() throws Exception {
            JSONObject state = store.snapshot();
            JSONObject rows = validate(state);
            if (!current(state) || !kernel.matches(link)) return false;
            for (Map.Entry<String,String> entry : checking.entrySet()) {
                JSONObject row = rows.optJSONObject(entry.getKey());
                if (row == null || !generation.equals(row.getString("generation"))
                        || !entry.getValue().equals(row.getString("state")) || !owner.present(row)) return false;
            }
            return true;
        }

        boolean run(boolean full, long queued, BooleanSupplier needed) throws Exception {
            try (Apn3Timing timing = new Apn3Timing()) {
                timing.queue = timing.start - queued;
                try { return valid(full, needed); }
                finally {
                    kernel.timing("validation_timing", "consumer=" + owner.consumer + " uid=" + owner.uid
                            + " hosts=" + size() + " full=" + full + " " + timing.summary());
                }
            }
        }

        boolean valid(boolean full, BooleanSupplier needed) throws Exception {
            Apn3Work.check(needed);
            if (!intact()) return false;
            String inventory = null;
            boolean ok = true;
            for (Map.Entry<String,String> entry : checking.entrySet()) {
                Apn3Work.check(needed);
                String host = entry.getKey();
                boolean owned = "owned".equals(entry.getValue());
                if (owned) {
                    if (inventory == null) inventory = kernel.table(link.table);
                    ok = "owned".equals(Apn3Packets.routeOwnership(inventory, host, link.iface));
                }
                if (ok && (full || !owned)) ok = selected(host, owned);
                if (!ok) break;
            }
            Apn3Work.check(needed);
            // Joining or leaving on the peer changes revision, not our claim.
            return intact() && ok;
        }
    }

    Validation validation() { return new Validation(); }

    boolean valid() throws Exception {
        JSONObject state = store.snapshot();
        validate(state);
        return current(state) && kernel.matches(link);
    }

    private boolean selected(String host, boolean owned) throws Exception {
        return selected(host, kernel.selected(host, "", owner.uid), owned);
    }

    private boolean selected(String host, String unbound, boolean owned) throws Exception {
        // The tunnel sockets are unbound. Only the private DNS resolver binds the source.
        return link.selected(unbound, host, owner.uid, owned)
                && (!"1.1.1.1".equals(host)
                || link.selected(kernel.selected(host, link.source, owner.uid), host, owner.uid, owned));
    }

    void claim(String host, BooleanSupplier needed) throws Exception {
        if (!Apn3Link.ipv4(host)) throw new IOException("Invalid APN3 destination: " + host);
        String result = store.locked(state -> {
            Apn3Work.check(needed);
            JSONObject routes = validate(state);
            if (!current(state)) throw new IOException("APN3 generation retired");
            if (kernel.legacyConflict(host)) throw new IOException("Legacy APN3 writer holds " + host);
            JSONObject row = routes.optJSONObject(host);
            if (row != null && (!generation.equals(row.getString("generation"))
                    || row.getJSONObject("owners").length() == 0)) {
                sweep(state, Collections.singletonList(host), null);
                row = routes.optJSONObject(host);
                if (row != null && "uncertain".equals(row.getString("state"))
                        && row.getJSONObject("owners").length() == 0) {
                    // Never promote an ambiguous write to an owned route. Reuse only as external.
                    if (!selected(host, false)) throw new IOException("Uncertain APN3 route: " + host);
                    row = link.json().put("generation", generation).put("state", "borrowed").put("owners", new JSONObject());
                    routes.put(host, row);
                } else if (row != null) throw new IOException("APN3 destination still pinned: " + host);
            }
            if (row != null) {
                String status = row.getString("state");
                if (!"owned".equals(status) && !"borrowed".equals(status))
                    throw new IOException("Unconfirmed APN3 route: " + status);
                if (row.getJSONObject("owners").has(owner.session) && !owner.present(row))
                    throw new IOException("APN3 session identity mismatch");
            }
            // A registered user must join even if the kernel already selects this interface.
            String before = kernel.selected(host, "", owner.uid);
            if (row != null) {
                boolean owned = "owned".equals(row.getString("state"));
                if (!selected(host, before, owned) || owned && !"owned".equals(
                        Apn3Packets.routeOwnership(kernel.table(link.table), host, link.iface)))
                    throw new IOException("Shared APN3 route mismatch: " + host + " selected=" + before);
                JSONObject users = row.getJSONObject("owners");
                if (users.has(owner.session)) {
                    Apn3Work.check(needed);
                    claims.put(host, row.getString("state"));
                    return null;
                }
                Apn3Work.check(needed);
                users.put(owner.session, owner.json());
                store.save(state);
                claims.put(host, row.getString("state"));
                return "joined";
            }
            boolean borrow = selected(host, before, false);
            row = link.json().put("generation", generation).put("owners", new JSONObject());
            routes.put(host, row);
            if (!borrow) {
                if (!"absent".equals(Apn3Packets.routeOwnership(kernel.table(link.table), host, link.iface)))
                    throw new IOException("Foreign APN3 prefix will not be replaced: " + host);
                if (!kernel.matches(link)) throw new IOException("APN3 interface changed before route write");
                // Once pending_add is durable, finish the transaction even if the caller disconnects.
                Apn3Work.check(needed);
                row.put("state", "pending_add");
                store.save(state);
                kernel.write(true, host, link);
                if (!"owned".equals(Apn3Packets.routeOwnership(kernel.table(link.table), host, link.iface)))
                    throw new IOException("Unconfirmed APN3 route add: " + host);
                row.put("state", "owned");
                try {
                    if (!selected(host, true)) throw new IOException("APN3 route not selected for UID " + owner.uid + ": " + host);
                } catch (Exception failure) {
                    try { store.save(state); }
                    catch (Exception secondary) { failure.addSuppressed(secondary); }
                    throw failure;
                }
            } else {
                Apn3Work.check(needed);
                row.put("state", "borrowed");
            }
            row.getJSONObject("owners").put(owner.session, owner.json());
            store.save(state);
            claims.put(host, row.getString("state"));
            return borrow ? "borrowed" : "added";
        });
        Apn3Work.check(needed);
        if (result != null) kernel.event("route_" + result, "destination=" + host + " " + link
                + " uid=" + owner.uid + " consumer=" + owner.consumer);
    }

    private static final class Cleanup {
        int released, deleted, absent, remaining = -1, errors;
        Removal remover;
    }

    void release(long queued) throws Exception {
        Cleanup counts = new Cleanup();
        boolean complete = false;
        try (Apn3Timing timing = new Apn3Timing()) {
            timing.queue = timing.start - queued;
            try {
                List<String> hosts = store.locked(state -> {
                    JSONObject entries = validate(state);
                    List<String> mine = new ArrayList<>();
                    for (String ip : keys(entries)) {
                        if (owner.present(entries.getJSONObject(ip))) mine.add(ip);
                    }
                    counts.remaining = entries.length();
                    return mine;
                }, false);

                Exception primary = null;
                for (int from = 0; from < hosts.size(); from += RELEASE_BATCH) {
                    List<String> group = hosts.subList(from, Math.min(hosts.size(), from + RELEASE_BATCH));
                    try {
                        store.locked(state -> {
                            JSONObject rows = validate(state);
                            try { sweep(state, group, counts); }
                            finally { counts.remaining = rows.length(); }
                            return null;
                        }, false);
                    } catch (Exception error) {
                        counts.errors++;
                        primary = append(primary, error);
                        if (error instanceof Apn3Store.RegistryBusy) break;
                    }
                }
                if (primary != null) throw primary;
                claims.clear();
                complete = true;
            } finally {
                kernel.event("route_cleanup", "released=" + counts.released + " remaining="
                        + (complete ? Integer.toString(counts.remaining) : "unknown") + " complete=" + complete
                        + " duration_ms=" + Apn3Timing.ms(System.nanoTime() - timing.start)
                        + " deleted=" + counts.deleted + " already_absent=" + counts.absent
                        + " failed_groups=" + counts.errors);
                kernel.timing("cleanup_timing", "hosts=" + counts.released + " " + timing.summary());
            }
        }
    }


    // Collector already defers every registered address during handover. Preserve
    // that conservative rule without running a shell UID lookup for APP sockets.
    org.json.JSONArray pinned() throws Exception {
        return validate(store.snapshot()).names();
    }

    void recover() throws Exception {
        JSONObject rows = validate(store.snapshot());
        Map<String,Boolean> dead = new HashMap<>();
        List<String> candidates = new ArrayList<>();
        for (String host : keys(rows)) {
            JSONObject owners = rows.getJSONObject(host).getJSONObject("owners");
            if (owners.length() == 0) candidates.add(host);
            for (String id : keys(owners)) {
                JSONObject user = owners.getJSONObject(id);
                if (!dead.containsKey(id)) dead.put(id, kernel.dead(user.getInt("pid"), user.getLong("start")));
                if (dead.get(id)) {
                    candidates.add(host);
                    break;
                }
            }
        }
        // Candidate addresses are hints only. Re-read owners and check PID/start again in each batch.
        for (int from = 0; from < candidates.size(); from += RELEASE_BATCH) {
            List<String> group = candidates.subList(from, Math.min(from + RELEASE_BATCH, candidates.size()));
            try {
                store.locked(state -> {
                    validate(state);
                    sweep(state, group, null);
                    return null;
                }, false);
            } catch (Apn3Store.RegistryBusy busy) {
                kernel.timing("cleanup_deferred", "registry_busy=true");
                return;
            }
        }
    }

    private static Exception append(Exception first, Exception next) {
        if (first == null) return next;
        if (first != next) first.addSuppressed(next);
        return first;
    }

    private void sweep(JSONObject state, List<String> group, Cleanup counts) throws Exception {
        boolean release = counts != null;
        if (!release) counts = new Cleanup();
        long started = System.nanoTime();
        JSONObject routes = state.getJSONObject("routes");
        Map<Integer, List<String>> batches = new LinkedHashMap<>();
        Map<String, Boolean> dead = new HashMap<>();
        int removedOwners = 0;
        boolean removedBorrowed = false;
        for (String host : group) {
            JSONObject row = routes.optJSONObject(host);
            if (row == null) continue; // another owner may have released it between groups
            JSONObject owners = row.getJSONObject("owners");
            for (String id : keys(owners)) {
                JSONObject user = owners.getJSONObject(id);
                boolean mine = id.equals(owner.session) && owner.present(row);
                String key = user.getInt("pid") + ":" + user.getLong("start");
                if (!mine && !dead.containsKey(key))
                    dead.put(key, kernel.dead(user.getInt("pid"), user.getLong("start")));
                if (mine ? release : dead.get(key)) {
                    owners.remove(id);
                    removedOwners++;
                }
            }
            if (owners.length() != 0) continue;
            String status = row.getString("state");
            if ("borrowed".equals(status)) {
                routes.remove(host);
                removedBorrowed = true;
            } else {
                batches.computeIfAbsent(row.getInt("table"), unused -> new ArrayList<>()).add(host);
            }
        }
        if (removedOwners != 0 || removedBorrowed) store.save(state);
        counts.released += removedOwners;
        Exception primary = null;
        for (Map.Entry<Integer, List<String>> batch : batches.entrySet()) {
            try { cleanupTable(state, batch.getKey(), batch.getValue(), counts); }
            catch (Exception error) {
                // A failed stale prefix must not stop a different client's live generation.
                // An actual release still reports failure to its caller for reconciliation.
                if (release && !Collections.disjoint(batch.getValue(), claims.keySet())) primary = append(primary, error);
                else kernel.failure("orphan_cleanup_table_" + batch.getKey(), error);
            }
        }
        if (!release && (removedOwners > 0 || !batches.isEmpty())) {
            kernel.event("route_cleanup", "released=" + removedOwners + " remaining=" + routes.length()
                    + " duration_ms=" + ((System.nanoTime() - started) / 1_000_000));
        }
        if (primary != null) throw primary;
    }

    private void cleanupTable(JSONObject state, int table, List<String> hosts, Cleanup counts) throws Exception {
        JSONObject rows = state.getJSONObject("routes");
        String before = kernel.table(table);
        List<String> remove = new ArrayList<>();
        boolean changed = false;
        Exception primary = null;
        for (String host : hosts) {
            JSONObject row = rows.getJSONObject(host);
            Apn3Link route = Apn3Link.parse(row);
            try {
                String shape = Apn3Packets.routeOwnership(before, host, route.iface);
                String status = row.getString("state");
                if (!"owned".equals(shape)) {
                    rows.remove(host);
                    changed = true;
                } else if (status.equals("pending_add") || status.equals("pending_delete")
                        || status.equals("uncertain") || !kernel.matches(route)) {
                    // Never infer ownership from a pre-write receipt or a recycled interface.
                    if (!status.equals("uncertain")) {
                        kernel.event("route_uncertain", "destination=" + host + " state=" + status + " " + route);
                        row.put("state", "uncertain");
                        changed = true;
                    }
                } else {
                    if (counts.remover == null) counts.remover = kernel.remover();
                    row.put("state", "pending_delete");
                    changed = true;
                    remove.add(host);
                }
            } catch (Exception error) { primary = append(primary, error); }
        }
        if (changed) {
            try { store.save(state); }
            catch (Exception failure) { throw append(primary, failure); }
        }
        if (remove.isEmpty()) {
            if (primary != null) throw primary;
            return;
        }
        Map<String, Exception> failures = new LinkedHashMap<>();
        for (String host : remove) {
            try { counts.remover.remove(host, Apn3Link.parse(rows.getJSONObject(host))); }
            catch (Exception error) { failures.put(host, error); }
        }
        String after;
        try { after = kernel.table(table); }
        catch (Exception error) {
            for (Exception failed : failures.values()) primary = append(primary, failed);
            throw append(primary, error);
        }
        for (String host : remove) {
            Exception failed = failures.get(host);
            try {
                if ("owned".equals(Apn3Packets.routeOwnership(after, host, rows.getJSONObject(host).getString("iface"))))
                    throw new IOException("APN3 cleanup unconfirmed: " + host);
                rows.remove(host);
                if (failed == null) counts.deleted++;
                if (failed != null && kernel.missing(failed)) {
                    counts.absent++;
                    kernel.failure("route_remove_already_absent", failed);
                    failed = null;
                }
            } catch (Exception verification) { failed = append(failed, verification); }
            if (failed != null) primary = append(primary, failed);
        }
        try { store.save(state); }
        catch (Exception error) { primary = append(primary, error); }
        if (primary != null) throw primary;
    }
}
