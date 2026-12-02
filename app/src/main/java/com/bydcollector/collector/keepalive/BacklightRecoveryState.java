package com.bydcollector.collector.keepalive;

import org.json.JSONObject;
import com.bydcollector.collector.util.DurableFiles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Durable pending OFF also owns recovery when the child dies before confirmation. */
final class BacklightRecoveryState {
    static final Path PATH = Paths.get("/data/local/tmp/bydcollector_backlight_owner.json");
    private final Path path;

    BacklightRecoveryState(Path path) { this.path = path; }

    boolean owned(String boot) throws Exception {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return false;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 1024)
            throw new IOException("Invalid backlight ownership file");
        JSONObject record = new JSONObject(new String(Files.readAllBytes(path), StandardCharsets.UTF_8));
        int schema = record.getInt("schema");
        if ((schema != 1 && schema != 2) || record.getLong("wake_uptime") < 0 ||
                record.getString("boot").isEmpty()) throw new IOException("Invalid backlight ownership record");
        if (schema == 2 && (record.getInt("previous_status") != 1 ||
                !("pending".equals(record.getString("phase")) || "confirmed".equals(record.getString("phase")))))
            throw new IOException("Invalid backlight ownership phase");
        if (!boot.equals(record.getString("boot"))) { clear(); return false; }
        return true;
    }

    void confirmOff(String boot, long wakeUptime) throws Exception {
        write(boot, wakeUptime, "confirmed");
    }

    void prepareOff(String boot, long wakeUptime) throws Exception {
        write(boot, wakeUptime, "pending");
    }

    private void write(String boot, long wakeUptime, String phase) throws Exception {
        if (boot.isEmpty() || wakeUptime < 0) throw new IllegalArgumentException("Invalid backlight owner");
        byte[] bytes = new JSONObject().put("schema", 2).put("boot", boot)
                .put("phase", phase).put("previous_status", 1)
                .put("wake_uptime", wakeUptime).toString().getBytes(StandardCharsets.UTF_8);
        DurableFiles.write(path.toFile(), bytes);
    }

    void clear() throws IOException {
        Files.deleteIfExists(path);
        DurableFiles.syncDirectory(path.getParent().toFile());
    }
}
