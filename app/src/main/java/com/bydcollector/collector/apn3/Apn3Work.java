// Adapted from BYD Extend shared APN3 v1 (b7197f5), AGPL-3.0.
package com.bydcollector.collector.apn3;

import java.io.IOException;
import java.util.function.BooleanSupplier;

final class Apn3Work {
    private Apn3Work() {}
    static void check(BooleanSupplier needed) throws IOException {
        if (!needed.getAsBoolean()) throw new IOException("APN3 request cancelled or session retired");
    }

}
