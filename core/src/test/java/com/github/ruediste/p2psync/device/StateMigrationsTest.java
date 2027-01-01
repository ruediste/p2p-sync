package com.github.ruediste.p2psync.device;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.DeviceState.SyncUnitEntry;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.NewerVersionException;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.SyncUnitType;

/**
 * Tests opening files whose units have another state format. As there is only one format, the
 * number stored in the file is changed, and the migration keeps the state.
 */
class StateMigrationsTest {
    @TempDir
    Path tempDir;

    private String file;
    private ProfileId alice;
    private ProfileId bob;
    /** Calls of the migration. */
    private int migrated;

    @BeforeEach
    void createFile() {
        file = tempDir.resolve("device.db").toString();
        try (Device device = new Device()) {
            device.start(file);
            alice = device.createProfile("Alice");
            bob = device.createProfile("Bob");
            device.modify(() -> device.profileSyncUnit(alice).contacts
                    .create(ContactProto.newBuilder().setFirstName("Carla").build()));
        }
    }

    /** Changes the formats stored for the PROFILE sync units. */
    private void setFormats(int format) {
        try (var storage = new DataStorage()) {
            var state = new DeviceState(storage);
            storage.open(file);
            var tree = state.syncUnitTree;
            tree.rootOffset = state.syncUnitMapRef.blockOffset;
            var entries = new ArrayList<Map.Entry<com.github.ruediste.p2psync.identity.FullGuid, SyncUnitEntry>>();
            tree.forEach((id, entry) -> entries.add(Map.entry(id, entry)));
            for (var entry : entries) {
                if (entry.getValue().type() == SyncUnitType.PROFILE)
                    tree.put(entry.getKey(), new SyncUnitEntry(SyncUnitType.PROFILE, format,
                            entry.getValue().rootBlockOffset()));
            }
            state.syncUnitMapRef.blockOffset = tree.rootOffset;
            storage.commit();
        }
    }

    private List<Integer> formats() {
        try (var storage = new DataStorage()) {
            var state = new DeviceState(storage);
            storage.open(file);
            state.syncUnitTree.rootOffset = state.syncUnitMapRef.blockOffset;
            var result = new ArrayList<Integer>();
            state.syncUnitTree.forEach((id, entry) -> result.add(entry.stateFormat()));
            return result;
        }
    }

    private Device withMigration(StateMigrations.Step step) {
        Device device = new Device();
        device.stateMigrations = new StateMigrations(
                Map.of(new StateMigrations.Key(SyncUnitType.PROFILE, 0), step));
        return device;
    }

    private long migrate(long rootBlockOffset) {
        migrated++;
        return rootBlockOffset;
    }

    /**
     * The migration of the second unit fails at first. Verifies that the first unit is not
     * migrated again when opening the file the next time, that the progress is reported, that
     * the data is available afterwards, and that nothing is migrated anymore later.
     */
    @Test
    void interruptedMigrationContinues() {
        setFormats(0);
        var progress = new ArrayList<MigrationProgress>();
        try (Device device = withMigration((storage, offset) -> {
            if (migrated == 1)
                throw new IllegalStateException("Simulated failure");
            return migrate(offset);
        })) {
            device.migrating.addListener(progress::add);
            assertThrows(IllegalStateException.class, () -> device.start(file));
        }
        assertEquals(List.of(new MigrationProgress(0, 2), new MigrationProgress(1, 2)), progress);
        assertEquals(1, formats().stream().filter(format -> format == 0).count());

        for (int i = 0; i < 2; i++) {
            try (Device device = withMigration((storage, offset) -> migrate(offset))) {
                device.start(file);
                assertEquals(2, migrated);
                assertEquals(1, device.read(() -> device.profileSyncUnit(alice).contacts.list()).size());
                assertTrue(device.hasProfileSyncUnit(bob));
                device.modify(() -> device.profileSyncUnit(alice).contacts
                        .delete(device.profileSyncUnit(alice).contacts.list().get(0).id()));
                device.modify(() -> device.profileSyncUnit(alice).contacts
                        .create(ContactProto.newBuilder().setFirstName("Carla").build()));
            }
        }
        var storage = new DataStorage();
        new DeviceState(storage); // registers the root handles required by the check
        var report = StorageCheck.check(storage, file);
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    /**
     * Verifies that a file is refused if a unit has a later format, and that it can still be
     * opened by the version of the application which has written it.
     */
    @Test
    void newerFormatIsRefused() {
        setFormats(SyncUnitType.PROFILE.stateFormat + 1);
        try (Device device = new Device()) {
            assertThrows(NewerVersionException.class, () -> device.start(file));
        }
        assertEquals(2, formats().stream().filter(format -> format == SyncUnitType.PROFILE.stateFormat + 1).count());
        setFormats(SyncUnitType.PROFILE.stateFormat);
        try (Device device = new Device()) {
            device.start(file);
            assertEquals(1, device.read(() -> device.profileSyncUnit(alice).contacts.list()).size());
        }
    }
}
