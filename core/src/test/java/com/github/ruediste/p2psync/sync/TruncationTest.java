package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncStartProto;
import com.github.ruediste.p2psync.proto.Unit.UnitRequirementProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.SyncResult.Status;

/**
 * Tests removing operations from the log, with devices connected over loopback
 * TCP. That the state is not affected is also tested by {@code MergeTest},
 * using random changes.
 */
public class TruncationTest {
    private static final int FILE_SIZE = 3_000_000;

    @TempDir
    Path tempDir;

    private final Map<String, Device> devices = new HashMap<>();
    private ProfileId alice;
    private byte[] aliceAccessKey;

    @AfterEach
    void tearDown() {
        devices.values().forEach(Device::close);
        for (String name : devices.keySet())
            allocatedBytes(name);
    }

    /** Checks the database of a closed device and returns the space in use. */
    private long allocatedBytes(String name) {
        var storage = new DataStorage();
        new DeviceState(storage); // registers the root handles required by the check
        var report = StorageCheck.check(storage, file(name));
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        return report.stats.values().stream().mapToLong(area -> area.blockSize * area.allocatedBlocks()).sum();
    }

    private String file(String name) {
        return tempDir.resolve(name + ".db").toString();
    }

    /** Starts a device which hosts alice, but has not joined yet. */
    private Device startJoining(String name) {
        Device device = new Device();
        devices.put(name, device);
        device.start(file(name));
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        if (alice == null) {
            alice = device.createProfile("Alice");
            aliceAccessKey = device.exportAccessKey(alice);
        } else
            device.importAccessKey(aliceAccessKey);
        return device;
    }

    /** Starts a device which joins using the source. */
    private Device start(String name, Device source) {
        Device device = startJoining(name);
        sync(device, source);
        assertTrue(device.hasProfileSyncUnit(alice));
        return device;
    }

    private static Connection connect(Device device, Device peer) {
        device.network().peerFound(peer.network().self());
        return device.network().connect(peer.network().self().getPeerId());
    }

    /** Retrieves and merges everything, and joins if necessary. */
    private static void sync(Device target, Device source) {
        assertTrue(target.network().sync.retrieveAll(connect(target, source), () -> false));
    }

    /**
     * Exchanges operations and acknowledgments between all devices until each knows
     * what the others have, and removes operations.
     */
    private static void maintain(Device... devices) {
        for (int i = 0; i < 3; i++) {
            for (Device target : devices) {
                for (Device source : devices) {
                    if (source != target)
                        sync(target, source);
                }
                target.network().sync.acknowledgeAll();
            }
        }
        for (Device device : devices)
            device.network().sync.truncateAll();
    }

    private ProfileSyncUnit unit(Device device) {
        return device.findAnyProfileSyncUnit(alice);
    }

    private List<TimestampP2P> operations(Device device) {
        return device.read(() -> TestSyncUnits.operations(unit(device)));
    }

    private void createContact(Device device, String name) {
        device.modify(() -> unit(device).contacts.create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private List<String> contacts(Device device) {
        return device.read(() -> unit(device).contacts.list().stream().map(c -> c.data().getFirstName()).sorted()
                .toList());
    }

    /** The responses of a device, as if the requesting device had proven the profile. */
    private List<SyncResponseProto> respond(Device device, Device requester) {
        var result = new ArrayList<SyncResponseProto>();
        new SyncResponseService(device).respond(
                SyncService.request(ProfileSyncUnit.syncUnitId(alice),
                        requester.read(() -> unit(requester).receivedClocks()), Map.of()),
                profiles -> profiles, result::add);
        return result;
    }

    /** The size of the largest part of all operations. */
    private long largestPart(Device device) {
        return device.read(() -> {
            var log = unit(device).operations.log;
            return TestSyncUnits.operations(unit(device)).stream()
                    .flatMapToLong(key -> log.parts(key).stream().mapToLong(part -> log.length(key, part))).max()
                    .orElse(0);
        });
    }

    /**
     * A message with a large file is sent to oneself, and deleted from the inbox
     * and
     * the sent messages, with two devices.
     * Verifies that the file occupies space on both devices while its operation
     * exists, and that the space is freed once both have acknowledged the
     * operations and removed them. Contacts created before are kept.
     */
    @Test
    void contentOfDeletedMessageIsFreed() throws Exception {
        Device a = startJoining("a");
        Device b = start("b", a);
        createContact(a, "contact");
        byte[] content = new byte[FILE_SIZE];
        new Random(1).nextBytes(content);
        Path file = Files.write(tempDir.resolve("file"), content);
        var message = TestMessages.send(a, alice, alice, "text", List.of(file));
        a.modify(() -> {
            unit(a).messages.deleteInboxMessage(message.key());
            unit(a).messages.deleteOutgoingMessage(message.key().messageId());
        });
        sync(b, a);
        a.network().sync.truncateAll(); // b has not acknowledged anything
        for (Device device : List.of(a, b))
            assertEquals(FILE_SIZE, largestPart(device));

        maintain(a, b);
        for (Device device : List.of(a, b)) {
            assertTrue(operations(device).size() < 5, operations(device).size() + " operations");
            assertEquals(List.of("contact"), contacts(device));
            assertTrue(largestPart(device) < 1000);
            // blocks are released in the following transactions
            for (int i = 0; i < 5; i++)
                createContact(device, "" + i);
            device.close();
        }
        for (String name : List.of("a", "b")) {
            long bytes = allocatedBytes(name);
            assertTrue(bytes < FILE_SIZE / 2, bytes + " bytes");
        }
    }

    /**
     * One of three devices is offline while the others create contacts and
     * acknowledge them. Verifies that they keep these operations, that the device
     * receives all of them when it returns, and that they are removed afterwards.
     */
    @Test
    void offlineDeviceBlocksTruncation() {
        Device a = startJoining("a");
        Device b = start("b", a);
        Device c = start("c", a);
        maintain(a, b, c);
        for (int i = 0; i < 10; i++) {
            createContact(a, "a" + i);
            createContact(b, "b" + i);
        }
        maintain(a, b);
        for (Device device : List.of(a, b)) {
            assertTrue(operations(device).size() >= 20, operations(device).size() + " operations");
            assertFalse(respond(device, c).getFirst().hasRejected());
        }

        sync(c, a);
        assertEquals(20, contacts(c).size());
        assertEquals(contacts(a), contacts(c));
        maintain(a, b, c);
        for (Device device : List.of(a, b, c)) {
            assertTrue(operations(device).size() < 10, operations(device).size() + " operations");
            assertEquals(20, contacts(device).size());
        }
    }

    /**
     * A device which is offline misses an operation. Another device joins, whose
     * snapshot contains this operation. Verifies that the new device rejects the
     * request instead of leaving a gap, and that the operation is received from the
     * device which still has it.
     */
    @Test
    void joinedDeviceRejectsRequestForOperationsOfSnapshot() {
        Device a = startJoining("a");
        Device b = start("b", a);
        maintain(a, b);
        createContact(a, "missed");
        // authored by b without knowing the contact, so the operation becomes stable
        for (int i = 0; i < 3; i++)
            createContact(b, "b" + i);
        sync(a, b);
        Device c = start("c", a);
        var requirement = UnitRequirementProto.newBuilder().setUnitVersion(1).setStateFormat(1).build();
        assertEquals(List.of(SyncResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_TRUNCATED)
                .setRejectedBy(SyncStartProto.newBuilder().setRequirement(requirement)).build()), respond(c, b));
        assertEquals(new SyncResult(Status.TRUNCATED, 0, null, requirement),
                b.network().sync.retrieve(connect(b, c), ProfileSyncUnit.syncUnitId(alice)));
        assertEquals(List.of("b0", "b1", "b2"), contacts(b));

        sync(b, a);
        sync(b, c);
        assertEquals(List.of("b0", "b1", "b2", "missed"), contacts(b));
        assertEquals(contacts(b), contacts(c));
    }

    /**
     * There is only a single device. Verifies that all operations are removed, even
     * though there are too few for a regular snapshot, that the state is kept, and
     * that a request for the operations is rejected.
     */
    @Test
    void singleDeviceRemovesAllOperations() {
        Device a = startJoining("a");
        Device b = startJoining("b"); // has nothing yet
        for (int i = 0; i < 10; i++)
            createContact(a, "" + i);
        a.network().sync.truncateAll();
        assertEquals(List.of(), operations(a));
        assertEquals(10, contacts(a).size());
        assertEquals(SyncRejectionProto.SYNC_TRUNCATED, respond(a, b).getFirst().getRejected());
        createContact(a, "later");
        assertEquals(1, operations(a).size());
        assertEquals(11, contacts(a).size());
    }

    /**
     * A device receives a snapshot. Another device does not know it yet, and has
     * removed
     * an operation which is not contained in the snapshot. Verifies that this device
     * is not used while joining, that joining is completed by the supplier, and
     * that
     * the new device is not missing any removed operation afterwards.
     */
    @Test
    void joiningUsesOnlyTheSupplier() {
        Device a = startJoining("a");
        Device b = start("b", a);
        maintain(a, b);
        createContact(b, "b");
        sync(a, b);
        a.network().sync.acknowledgeAll();
        createContact(a, "a");
        sync(b, a);
        b.network().sync.truncateAll();

        Device c = startJoining("c");
        var joinService = new JoinService(c, c.network().profileProofs,
                new JoinProtocol(new JoinResponseService(c), c.network().profileProofs));
        Connection connection = connect(c, a);
        c.network().profileProofs.hostedProfiles(connection, List.of(alice));
        assertEquals(Status.COMPLETED, joinService.join(connection, unit(c), bytes -> {
        }).status());
        assertEquals(SyncRejectionProto.SYNC_TRUNCATED, respond(b, c).getFirst().getRejected());
        sync(c, b);
        assertFalse(c.hasProfileSyncUnit(alice));

        sync(c, a);
        assertTrue(c.hasProfileSyncUnit(alice));
        assertFalse(respond(b, c).getFirst().hasRejected());
        createContact(b, "b2");
        sync(c, b);
        assertEquals(List.of("a", "b", "b2"), contacts(c));
        sync(b, c);
        // the devices could be processing the changes in the background
        assertEquals(b.read(() -> TestSyncUnits.describeDevices(unit(b))),
                c.read(() -> TestSyncUnits.describeDevices(unit(c))));
    }
}
