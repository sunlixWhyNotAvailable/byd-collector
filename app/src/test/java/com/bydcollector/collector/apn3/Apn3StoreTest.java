package com.bydcollector.collector.apn3;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.Assert.*;

public class Apn3StoreTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void readerSeesCommittedOwnerWhileWriterChangesTheSameRoute() throws Exception {
        Path dir = temporary.newFolder().toPath();
        Apn3Store.Trust trust = (path, directory) -> assertEquals(Files.getOwner(dir), Files.getOwner(path));
        Apn3Store writer = new Apn3Store(dir, "boot", trust);
        Apn3Store reader = new Apn3Store(dir, "boot", trust);
        Apn3Routes.Owner ha = new Apn3Routes.Owner("com.bydcollector.collector", "ha", 51, 123, 10169);
        Apn3Routes.Owner peer = new Apn3Routes.Owner("com.byd.extend", "viewing", 52, 124, 2000);
        String host = "192.0.2.1";
        String generation = UUID.randomUUID().toString();
        Apn3Link link = new Apn3Link("rmnet3", "192.0.2.2", 13, 10);
        writer.locked(state -> {
            state.put("phase", "ACTIVE").put("generation", generation).put("link", link.json());
            state.getJSONObject("routes").put(host, link.json().put("generation", generation)
                    .put("state", "owned").put("owners", new JSONObject().put(ha.session, ha.json())));
            writer.save(state);
            return null;
        });
        ExecutorService thread = Executors.newSingleThreadExecutor();
        try {
            writer.locked(state -> {
                JSONObject owners = state.getJSONObject("routes").getJSONObject(host).getJSONObject("owners");
                owners.put(peer.session, peer.json());
                thread.submit(() -> {
                    JSONObject seen = reader.snapshot().getJSONObject("routes").getJSONObject(host);
                    assertTrue(ha.present(seen));
                    assertFalse(peer.present(seen));
                    assertThrows(Apn3Store.RegistryBusy.class, () -> reader.locked(s -> null, false));
                    return null;
                }).get(2, TimeUnit.SECONDS);
                writer.save(state);
                return null;
            });
            reader.locked(state -> {
                JSONObject row = state.getJSONObject("routes").getJSONObject(host);
                assertTrue(ha.present(row));
                assertTrue(peer.present(row));
                row.getJSONObject("owners").getJSONObject(ha.session).put("uid", 2000);
                assertFalse(ha.present(row));
                return null;
            }, false);
        } finally {
            thread.shutdownNow();
        }
    }
}
