// BYD Extend shared APN3 v1 platform adapter (b7197f5), AGPL-3.0.
package com.bydcollector.collector.apn3;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Process;
import android.system.Os;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;
import java.lang.reflect.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** All privileged calls run on a shell worker, never on the inbound APP Binder thread. */
final class Apn3Platform {
    private final String boot;
    private final File receipt = new File("/data/local/tmp/bydextend_viewing/apn3/routes.json");
    private final BiConsumer<String,String> diagnostics;
    private final BooleanSupplier allowed;
    final Apn3Store store;
    static final Path SHARED = Paths.get("/data/local/tmp/byd_apn3_routes");

    Apn3Platform(BiConsumer<String,String> diagnostics, BooleanSupplier allowed) throws Exception {
        if (Process.myUid() != 2000) throw new SecurityException("APN3 requires shell UID 2000");
        this.allowed = allowed;
        this.diagnostics = diagnostics;
        this.boot = read(new File("/proc/sys/kernel/random/boot_id"));
        processStart = processStart(Process.myPid());
        store = new Apn3Store(SHARED, boot, Apn3Platform::secure);
    }

    void event(String name, String detail) { diagnostics.accept(name, detail); }
    void failure(String name, Throwable error) {
        StringWriter trace = new StringWriter();
        error.printStackTrace(new PrintWriter(trace));
        event(name + "_failed", trace.toString());
    }

    // Cache only a successful protected read. This file is local to Collector, outside
    // the shared route registry. A cache failure must never grant or block access.
    private static final int CHECKER = 1;
    private static final Path CAPABILITY = Paths.get("/data/local/tmp/bydcollector_apn3_capability.json");

    private static String capabilityIdentity() {
        StringBuilder key = new StringBuilder(android.os.Build.FINGERPRINT)
                .append(':').append(android.os.Build.VERSION.INCREMENTAL).append(':').append(CHECKER);
        for (String name : new String[]{"framework.jar", "services.jar"}) {
            File file = new File("/system/framework", name);
            key.append(':').append(file.length()).append(':').append(file.lastModified());
        }
        return key.toString();
    }

    private static void saveCapability(String identity) throws Exception {
        Path temp = Files.createTempFile(CAPABILITY.getParent(), "bydcollector_apn3_", ".tmp");
        try {
            secure(temp, false);
            byte[] bytes = new JSONObject().put("identity", identity).put("status", "found")
                    .toString().getBytes(StandardCharsets.UTF_8);
            Files.write(temp, bytes, StandardOpenOption.WRITE, StandardOpenOption.SYNC, LinkOption.NOFOLLOW_LINKS);
            Files.move(temp, CAPABILITY, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception failure) {
            try { Files.deleteIfExists(temp); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    void capability() throws Exception {
        String identity = capabilityIdentity();
        try {
            if (!Files.notExists(CAPABILITY, LinkOption.NOFOLLOW_LINKS)) {
                trusted(CAPABILITY, false);
                JSONObject cached = load(CAPABILITY.toFile());
                if ("found".equals(cached.getString("status")) && identity.equals(cached.getString("identity"))) {
                    event("capability_cache", "status=found checker=" + CHECKER);
                    return;
                }
            }
        } catch (Exception error) { failure("capability_cache_read", error); }
        Object manager = service();
        policyMethod("addPolicyRoute");
        policyMethod("removePolicyRoute");
        Class.forName("android.os.INetworkManagementService").getMethod("listInterfaces").invoke(manager);
        Apn3Link.policy(command("ip", "-4", "rule", "show"));
        event("capability_checked", "status=found checker=" + CHECKER + " uid=" + Process.myUid());
        try { saveCapability(identity); }
        catch (Exception error) { failure("capability_cache_write", error); }
    }
    @SuppressWarnings("deprecation")
    boolean ordinaryAvailable() throws Exception {
        Class<?> api = Class.forName("android.net.IConnectivityManager");
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "connectivity");
        Object manager = Class.forName("android.net.IConnectivityManager$Stub").getMethod("asInterface", IBinder.class)
                .invoke(null, binder);
        NetworkInfo wifi = (NetworkInfo) api.getMethod("getNetworkInfo", int.class)
                .invoke(manager, ConnectivityManager.TYPE_WIFI);
        if (wifi != null && wifi.isConnected()) return true;
        String apn2 = property("net.lte.apn2.ifname");
        NetworkInterface device = apn2.isEmpty() ? null : NetworkInterface.getByName(apn2);
        return (device != null && device.isUp()) || "connect".equals(property("net.lte.apn2.real_state"));
    }
    boolean stillAllowed(Apn3Link expected) throws Exception {
        return allowed.getAsBoolean() && !ordinaryAvailable() && expected.same(discover(expected.table));
    }
    String rejection;
    final Apn3Routes.Kernel kernel = new Apn3Routes.Kernel() {
        public String table(int id) throws Exception {
            return command("ip", "-4", "route", "show", "table", Integer.toString(id));
        }
        public String selected(String host, String from, int uid) throws Exception {
            return from.isEmpty() ? commandOptional("ip", "-4", "route", "get", host, "uid", Integer.toString(uid))
                    : commandOptional("ip", "-4", "route", "get", host, "from", from, "uid", Integer.toString(uid));
        }
        public boolean legacyConflict(String host) throws Exception {
            // The old private journal belongs exclusively to Extend.
            if (Files.notExists(receipt.toPath(), LinkOption.NOFOLLOW_LINKS)) return false;
            trusted(receipt.toPath(), false);
            JSONObject legacy = load(receipt);
            return boot.equals(legacy.getString("boot")) && legacy.getJSONObject("routes").has(host);
        }
        public boolean matches(Apn3Link expected) throws Exception {
            NetworkInterface device = NetworkInterface.getByName(expected.iface);
            return device != null && device.isUp() && device.getIndex() == expected.index
                    && addresses(device).contains(expected.source);
        }
        public void write(boolean add, String host, Apn3Link target) throws Exception {
            if (add && (!stillAllowed(target)
                    || target.table != Apn3Link.policy(command("ip", "-4", "rule", "show"))))
                throw new IOException("APN3 egress changed before add: " + target);
            if (add) writePolicy(service(), policyMethod("addPolicyRoute"), host, target);
            else remover().remove(host, target);
        }
        public Apn3Routes.Removal remover() throws Exception {
            Object manager = service();
            Method method = policyMethod("removePolicyRoute");
            return (host, target) -> {
                if (!((IInterface) manager).asBinder().isBinderAlive())
                    throw new IOException("network_management binder died during cleanup");
                writePolicy(manager, method, host, target);
            };
        }
        public void timing(String name, String details) {
            event(name, details);
        }
        public boolean dead(int pid, long start) throws Exception {
            if (pid == Process.myPid()) return start != processStart;
            try { return processStart(pid) != start; }
            catch (NoSuchFileException | FileNotFoundException absent) {
                try { Os.kill(pid, 0); }
                catch (android.system.ErrnoException error) {
                    if (error.errno == android.system.OsConstants.ESRCH) return true;
                    absent.addSuppressed(error);
                }
                failure("peer_liveness_unknown", absent);
                return false;
            } catch (IOException denied) {
                failure("peer_liveness_unknown", denied);
                return false;
            }
        }
        public boolean missing(Throwable error) throws Exception { return missingRoute(error); }
        public void event(String name, String detail) { Apn3Platform.this.event(name, detail); }
        public void failure(String name, Throwable error) { Apn3Platform.this.failure(name, error); }
    };
    private long processStart;
    static long processStart(int pid) throws IOException {
        String stat = read(new File("/proc/" + pid + "/stat"));
        int end = stat.lastIndexOf(')');
        if (end < 0) throw new IOException("Malformed process stat pid=" + pid);
        String[] fields = stat.substring(end + 1).trim().split("\\s+");
        if (fields.length <= 19) throw new IOException("Incomplete process stat pid=" + pid);
        return Long.parseLong(fields[19]); // field 22, after pid and (comm)
    }

    private static void trusted(Path path, boolean directory) throws Exception {
        android.system.StructStat stat = Os.lstat(path.toString());
        if (stat.st_uid != 2000 || (directory ? !android.system.OsConstants.S_ISDIR(stat.st_mode)
                : !android.system.OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1))
            throw new IOException("Untrusted APN3 path " + path);
    }
    private static void secure(Path path, boolean directory) throws Exception {
        trusted(path, directory);
        int expected = directory ? 0700 : 0600;
        if ((Os.lstat(path.toString()).st_mode & 0777) != expected) Os.chmod(path.toString(), expected);
    }
    private static Method policyMethod(String name) throws Exception {
        return Class.forName("android.os.INetworkManagementService").getMethod(name, String.class,
                String.class, String.class, int.class);
    }
    private static void writePolicy(Object manager, Method method, String host, Apn3Link target)
            throws Exception {
        long started = System.nanoTime();
        try {
            method.invoke(manager, host + "/32", "0.0.0.0", target.iface, target.table);
        } catch (InvocationTargetException error) {
            throw new IOException(method.getName() + " rejected destination=" + host + " " + target, error.getCause());
        } finally {
            Apn3Timing timing = Apn3Timing.current();
            if (timing != null) timing.binder += System.nanoTime() - started;
        }
    }
    private static Object service() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "network_management");
        if (binder == null || !binder.isBinderAlive()) throw new IOException("network_management unavailable");
        return Class.forName("android.os.INetworkManagementService$Stub").getMethod("asInterface", IBinder.class)
                .invoke(null, binder);
    }
    private static List<String> addresses(NetworkInterface device) {
        List<String> result = new ArrayList<>();
        for (InetAddress ip : Collections.list(device.getInetAddresses()))
            if (ip instanceof Inet4Address) result.add(ip.getHostAddress());
        return result;
    }

    Apn3Link discover(int table) throws Exception {
        String name = property("net.lte.apn3.ifname");
        String rejection = Apn3Link.rejection(name, property("net.lte.apn3.state"),
                property("net.lte.apn3.real_state"), property("persist.radio.net.lte.apn3.disable"));
        if (rejection != null) { this.rejection = rejection + " observed_iface=" + name; return null; }
        NetworkInterface device = NetworkInterface.getByName(name);
        if (device == null || !device.isUp()) {
            this.rejection = "apn3_interface_down observed_iface=" + name;
            return null;
        }
        String address = Apn3Link.address(property("net.lte.apn3.ip"), addresses(device));
        if (table == 0) table = Apn3Link.policy(command("ip", "-4", "rule", "show"));
        return new Apn3Link(name, address, device.getIndex(), table);
    }

    private static String property(String key) throws Exception {
        return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class).invoke(null, key);
    }
    private static boolean missingRoute(Throwable error) throws ReflectiveOperationException {
        for (int depth = 0; error != null && depth < 16; depth++, error = error.getCause()) {
            if ("android.os.ServiceSpecificException".equals(error.getClass().getName()) &&
                    error.getClass().getField("errorCode").getInt(error) == 3) return true;
            // BYD can parcel this service exception as IllegalStateException instead of its original type.
            if (error instanceof IllegalStateException &&
                    "android.os.ServiceSpecificException: No such process (code 3)".equals(error.getMessage())) return true;
        }
        return false;
    }
    private static JSONObject load(File path) throws Exception {
        if (Files.isSymbolicLink(path.toPath()) || Os.stat(path.getPath()).st_uid != 2000 || path.length() > 196608)
            throw new IOException("Untrusted APN3 state file");
        return new JSONObject(read(path));
    }
    private static String read(File file) throws IOException { return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8).trim(); }
    private static String command(String... args) throws Exception {
        String result = commandOptional(args);
        if (result == null) throw new IOException("Route read failed: " + Arrays.toString(args));
        return result;
    }
    private static String commandOptional(String... args) throws Exception {
        long started = System.nanoTime();
        try { return executeIp(args); }
        finally {
            Apn3Timing timing = Apn3Timing.current();
            if (timing != null) timing.command += System.nanoTime() - started;
        }
    }
    private static String executeIp(String... args) throws Exception {
        java.lang.Process process = new ProcessBuilder(args).redirectErrorStream(true).start();
        // A table can exceed pipe capacity. Drain while ip runs, including on a large shared table.
        FutureTask<String> reader = new FutureTask<>(() -> {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (InputStream input = process.getInputStream()) {
                byte[] block = new byte[8192];
                for (int count; (count = input.read(block)) >= 0;) bytes.write(block, 0, count);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim();
        });
        new Thread(reader, "apn3-ip-read").start();
        String output;
        try {
            if (!process.waitFor(3, TimeUnit.SECONDS))
                throw new IOException("Route read deadline: " + Arrays.toString(args));
            output = reader.get(3, TimeUnit.SECONDS);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        if (process.exitValue() != 0) {
            String detail = "command=" + Arrays.toString(args) + " exit=" + process.exitValue() + " output=" + output;
            if (args.length > 3 && "get".equals(args[3]) && (output.contains("Network is unreachable")
                    || output.contains("No route to host") || output.contains("Host is unreachable"))) {
                // The absence of a route is expected before a first claim.
                return null;
            }
            throw new IOException("APN3 route lookup failed: " + detail);
        }
        return output;
    }
}
