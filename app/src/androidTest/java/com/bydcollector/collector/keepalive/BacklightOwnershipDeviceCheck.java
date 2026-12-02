package com.bydcollector.collector.keepalive;

import com.bydcollector.collector.util.DurableFiles;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

/** File-state check only: never issues a display or vehicle command. */
public final class BacklightOwnershipDeviceCheck {
    public static void main(String[] args) throws Exception {
        File root = new File(args[0]); DurableFiles.ensureDirectory(root);
        File file = new File(root, "owner.json");
        BacklightRecoveryState state = new BacklightRecoveryState(file.toPath());
        state.prepareOff("boot-one", 123L);
        if (!new BacklightRecoveryState(file.toPath()).owned("boot-one")) throw new AssertionError("pending lost");
        JSONObject pending = new JSONObject(new String(Files.readAllBytes(file.toPath()), "UTF-8"));
        if (!pending.getString("phase").equals("pending")) throw new AssertionError("not pending");
        state.confirmOff("boot-one", 123L);
        if (!new BacklightRecoveryState(file.toPath()).owned("boot-one")) throw new AssertionError("confirmed lost");
        state.clear();
        DurableFiles.write(file, "{\"schema\":1,\"boot\":\"old-boot\",\"wake_uptime\":99}".getBytes("UTF-8"));
        if (!state.owned("old-boot")) throw new AssertionError("legacy unreadable");
        if (state.owned("new-boot") || file.exists()) throw new AssertionError("foreign boot retained ownership");
        // Production keeps this record directly under the shell-writable /data/local/tmp anchor.
        BacklightRecoveryState direct = new BacklightRecoveryState(new File(root.getParentFile(),root.getName()+".json").toPath());
        direct.prepareOff("boot-one",123L);
        if (!direct.owned("boot-one")) throw new AssertionError("shell anchor record lost");
        direct.clear();
        System.out.println("PASS pending/confirmed/legacy backlight ownership survives reopen; no display commands");
    }
}
