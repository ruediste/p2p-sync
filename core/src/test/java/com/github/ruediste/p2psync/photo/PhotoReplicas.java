package com.github.ruediste.p2psync.photo;

import static com.github.ruediste.p2psync.photo.TestPhotos.hash;
import static com.github.ruediste.p2psync.photo.TestPhotos.photo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Addition;
import com.github.ruediste.p2psync.proto.Photo.PhotoFormatProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoStorageProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.TestSyncUnits;

/**
 * Devices of the same profile for tests of the photo library. There is no network: the
 * operations and full files are transferred directly.
 */
abstract class PhotoReplicas {
    @TempDir
    Path tempDir;

    final List<Replica> replicas = new ArrayList<>();
    ProfileId alice;
    byte[] accessKey;

    /** A device of alice. */
    final class Replica {
        final String path;
        private final PhotoKeep keep;
        Device device;

        Replica(PhotoKeep keep) {
            path = tempDir.resolve(replicas.size() + ".db").toString();
            this.keep = keep;
            start();
            if (replicas.isEmpty()) {
                alice = device.createProfile("Alice");
                accessKey = device.exportAccessKey(alice);
            } else {
                var source = replicas.get(0);
                TestDevices.importAndJoin(device, accessKey, source.device);
                source.device.modify(() -> source.unit().addParticipant(unit().participantId, "device", alice, 1));
                assertTrue(device.modify(() -> source.device.read(() -> TestSyncUnits
                        .transferSnapshot(source.unit(), unit()))));
                sync(source);
                device.modify(() -> unit().completeJoining());
            }
            device.photos.update();
            replicas.add(this);
        }

        private void start() {
            device = new Device();
            device.photoContents.setSource(new TestPhotos.TestSource());
            device.photoContents.setDisk(() -> 100_000_000_000L, () -> 100_000_000_000L);
            device.photos.setDefaultKeep(keep);
            device.start(path);
        }

        void restart() {
            device.close();
            start();
        }

        PhotoSyncUnit unit() {
            return TestPhotos.unit(device, alice);
        }

        void sync(Replica source) {
            device.modify(() -> source.device.read(() -> TestSyncUnits.transfer(source.unit(), unit(),
                    Integer.MAX_VALUE)));
            device.modify(() -> TestSyncUnits.merge(unit()));
        }

        void acknowledge() {
            device.modify(() -> {
                if (unit().needsAcknowledgment())
                    unit().acknowledge(1);
            });
        }

        void compare() {
            device.photoContents.compare(unit());
        }

        /** Copies the full files this device should have, if another one has them. */
        void retrieve() {
            for (var missing : device.photoContents.missing(unit())) {
                for (var source : replicas) {
                    var data = source.device.photoContents.fullFile(missing.fullHash());
                    if (data == null)
                        continue;
                    var writer = device.photoContents.startRetrieval(unit(), missing.fullHash(), missing.size(), () -> {
                    });
                    while (writer.size() < data.size())
                        writer.write(data.read(writer.size(), Integer.MAX_VALUE));
                    assertTrue(device.photoContents.completeRetrieval(unit(), missing.fullHash(), writer));
                    device.photoContents.recordHoldings(unit(), List.of(missing.fullHash()));
                    break;
                }
            }
        }

        byte[] add(long seed) {
            byte[] data = photo(seed);
            assertEquals(AddResult.ADDED, TestPhotos.add(device, alice, data, seed));
            return data;
        }

        /** Adds a photo which has been converted on this device to another file. */
        void addConverted(PhotoHash original, byte[] full, boolean backup) {
            device.modify(() -> {
                var writer = device.photoContentStore().startIncoming(
                        com.github.ruediste.p2psync.proto.Photo.PhotoIncomingContentProto.newBuilder()
                                .setKind(Kind.FULL.toProto()).build());
                device.photoContentStore().append(writer, full);
                device.photoContentStore().completeIncoming(writer, hash(full), unit().id, 1);
                device.photoSources().addImported(original);
                unit().add(alice, List.of(new Addition(converted(original, full), TestPhotos.jpeg(320, 200, 500, 1),
                        PhotoStorageProto.PHOTO_KEPT)), backup);
            });
        }

        PhotoEntry entry(PhotoHash original) {
            return device.photos.get(alice, original);
        }

        String state() {
            return device.read(() -> TestPhotos.describe(unit()));
        }
    }

    static PhotoProto converted(PhotoHash original, byte[] full) {
        return PhotoProto.newBuilder().setOriginalHash(original.toProto()).setFullHash(hash(full).toProto())
                .setFullSize(full.length).setFormat(PhotoFormatProto.PHOTO_JPEG).setName("name").setTakenAt(5)
                .setWidth(10).setHeight(10).build();
    }

    @AfterEach
    void checkStorage() {
        for (Replica replica : replicas) {
            assertNull(replica.device.haltedBy());
            replica.device.close();
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, replica.path);
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    /** Exchanges everything once, while the devices could be changed by other threads. */
    void exchange() {
        for (var target : replicas) {
            for (var source : replicas) {
                if (source != target)
                    target.sync(source);
            }
            target.compare();
            target.retrieve();
        }
    }

    /** Exchanges all operations. All must have the same state. */
    void syncAll() {
        for (int i = 0; i < 2; i++) {
            for (Replica target : replicas) {
                for (Replica source : replicas)
                    target.sync(source);
            }
        }
        for (Replica replica : replicas)
            assertEquals(replicas.get(0).state(), replica.state());
    }

    /** Exchanges everything until nothing changes anymore, as the application does. */
    void settle() {
        for (int i = 0; i < 4; i++) {
            syncAll();
            for (var replica : replicas) {
                replica.compare();
                replica.retrieve();
                replica.acknowledge();
            }
        }
        syncAll();
    }
}
