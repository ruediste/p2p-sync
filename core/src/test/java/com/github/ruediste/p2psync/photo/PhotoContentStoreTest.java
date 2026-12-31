package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.proto.Photo.PhotoIncomingContentProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/** Tests the local storage of the full files and previews. */
class PhotoContentStoreTest {
    @TempDir
    Path tempDir;

    /** What is expected to be stored. */
    private static final class Content {
        final byte[] data;
        long lastUse;
        final Set<FullGuid> units = new HashSet<>();

        Content(byte[] data, long lastUse) {
            this.data = data;
            this.lastUse = lastUse;
        }
    }

    private Device start() {
        var device = new Device();
        device.start(tempDir.resolve("a.db").toString());
        return device;
    }

    private static void add(PhotoContentStore store, PhotoHash hash, byte[] data, FullGuid unit, long time) {
        long id = store.startIncoming(PhotoIncomingContentProto.newBuilder().setKind(Kind.FULL.toProto())
                .setSha256(hash.toProto()).setSize(data.length).build());
        for (int offset = 0; offset < data.length; offset += 300_000)
            store.append(id, java.util.Arrays.copyOfRange(data, offset, Math.min(data.length, offset + 300_000)));
        store.completeIncoming(id, hash, unit, time);
    }

    /**
     * Performs random operations with a small cache, and the same ones on a simple model.
     * Restarts the device in between. Verifies after each step that the held contents are
     * present, the cache contains the last used others, and its size is correct. Finally,
     * checks the storage for blocks which have been lost.
     */
    @Test
    void randomOperations() {
        var random = new Random(1);
        long limit = 3_000_000;
        Device device = start();
        device.modify(() -> device.photoContentStore().setCacheLimit(limit));
        var current = device;
        var units = List.of(new FullGuid(ParticipantId.generate(), 1), new FullGuid(ParticipantId.generate(), 1));
        var expected = new HashMap<PhotoHash, Content>();
        for (int step = 1; step <= 400; step++) {
            long time = step * 1_000_000L;
            var store = current.photoContentStore();
            var hashes = expected.keySet().stream().sorted().toList();
            var hash = hashes.isEmpty() ? null : hashes.get(random.nextInt(hashes.size()));
            var unit = units.get(random.nextInt(2));
            int operation = random.nextInt(10);
            if (hash == null || operation < 4) {
                byte[] data = new byte[random.nextInt(4) == 0 ? random.nextInt(1_500_000) : random.nextInt(20_000)];
                random.nextBytes(data);
                var added = TestPhotos.hash(data);
                var holder = random.nextInt(3) == 0 ? unit : null;
                current.modify(() -> add(store, added, data, holder, time));
                var content = new Content(data, time);
                expected.put(added, content);
                if (holder != null)
                    content.units.add(holder);
            } else if (operation < 6) {
                current.modify(() -> store.hold(unit, hash, Kind.FULL));
                expected.get(hash).units.add(unit);
            } else if (operation < 9) {
                boolean remove = random.nextBoolean();
                current.modify(() -> store.release(unit, hash, Kind.FULL, remove));
                if (expected.get(hash).units.remove(unit) && remove && expected.get(hash).units.isEmpty())
                    expected.remove(hash);
            } else {
                current.modify(() -> store.use(hash, Kind.FULL, time));
                if (expected.get(hash).units.isEmpty())
                    expected.get(hash).lastUse = time;
            }
            var cached = expected.entrySet().stream().filter(entry -> entry.getValue().units.isEmpty())
                    .sorted(Comparator.comparing((Map.Entry<PhotoHash, Content> entry) -> entry.getValue().lastUse)
                            .thenComparing(Map.Entry::getKey))
                    .toList();
            long size = cached.stream().mapToLong(entry -> entry.getValue().data.length).sum();
            for (var entry : cached) {
                if (size <= limit)
                    break;
                size -= entry.getValue().data.length;
                expected.remove(entry.getKey());
            }
            assertEquals(size, store.cacheSize());
            for (var present : hashes)
                assertEquals(expected.containsKey(present), store.contains(present, Kind.FULL));
            if (step % 50 == 0) {
                current.close();
                current = start();
                var reopened = current;
                current.modify(() -> reopened.photoContentStore().setCacheLimit(limit));
            }
        }
        var store = current.photoContentStore();
        assertTrue(expected.size() > 10);
        expected.forEach((hash, content) -> {
            assertArrayEquals(content.data, store.read(hash, Kind.FULL, 0, Integer.MAX_VALUE));
            units.forEach(unit -> assertEquals(content.units.contains(unit), store.isHeld(unit, hash, Kind.FULL)));
        });
        current.close();
        var storage = new DataStorage();
        TestDevices.registerRoots(storage);
        var report = StorageCheck.check(storage, tempDir.resolve("a.db").toString());
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    /**
     * Restarts the device while an import and a transfer are not complete. Verifies that
     * the import is removed, the data of the transfer is still there, and neither is
     * available as content.
     */
    @Test
    void unfinishedContentAfterRestart() {
        Device device = start();
        byte[] data = TestPhotos.photo(1);
        var hash = TestPhotos.hash(data);
        long imported = device.modify(() -> {
            long id = device.photoContentStore().startIncoming(PhotoIncomingContentProto.newBuilder()
                    .setKind(Kind.FULL.toProto()).build());
            device.photoContentStore().append(id, data);
            return id;
        });
        long retrieved = device.modify(() -> {
            long id = device.photoContentStore().startIncoming(PhotoIncomingContentProto.newBuilder()
                    .setKind(Kind.FULL.toProto()).setSha256(hash.toProto()).build());
            device.photoContentStore().append(id, data);
            return id;
        });
        device.close();
        try (var restarted = start()) {
            var store = restarted.photoContentStore();
            assertEquals(null, store.incoming(imported));
            assertEquals(data.length, store.incomingSize(retrieved));
            assertFalse(store.contains(hash, Kind.FULL));
        }
    }
}
