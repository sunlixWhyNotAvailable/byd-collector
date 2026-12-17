package com.bydcollector.collector.direct;

/** Read-only subset of GB_DYNAMIC_DATA_CALLBACK. The envelope ID is big endian;
 * the three cell measurements in the payload are little endian. */
public final class GbBatteryFrame {
    public static final int DEVICE = 1039;
    public static final int FID = 0x9900001F;
    public static final int COUNTS = 0x43A;
    public static final int TEMPERATURES = 0x43C;
    public static final int VOLTAGES = 0x43D;
    public static final int END_GROUP = 0xFD;
    public static final int MAX_COUNT = 0xFD;

    private GbBatteryFrame() { }

    public static boolean matches(int device, int fid) {
        return device == DEVICE && fid == FID;
    }

    /** Zero for unrelated frames, -1 for a malformed target or unreadable header. */
    public static int selectedId(byte[] bytes) {
        if (bytes == null || bytes.length < 4) return -1;
        if (bytes[0] != 0 || bytes[1] != 0 || bytes[2] != 4) return 0;
        int id = 0x400 | (bytes[3] & 0xFF);
        if (id != COUNTS && id != TEMPERATURES && id != VOLTAGES) return 0;
        return bytes.length >= 18 && bytes.length <= 74 ? id : -1;
    }

    public static int payload(byte[] bytes, int offset) {
        return bytes[10 + offset] & 0xFF;
    }

    public static int millivolts(byte[] bytes, int slot) {
        return payload(bytes, 1 + 2 * slot) | (payload(bytes, 2 + 2 * slot) << 8);
    }
}
