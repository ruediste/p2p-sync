package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.device.MessageFraming;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.message.MessageBox;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Join.JoinRequestProto;
import com.github.ruediste.p2psync.proto.Join.JoinResponseProto;
import com.github.ruediste.p2psync.proto.Join.JoinStateProto;
import com.github.ruediste.p2psync.proto.Join.SnapshotChunkProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Unit.ParticipantAddOperationProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.google.protobuf.ByteString;

/**
 * Tests joining the sync unit of a profile using a snapshot, over loopback TCP
 * connections. That a snapshot contains the whole state is also tested by
 * {@code MergeTest}, using random changes.
 */
public class JoinServiceTest {
    /** After the short participant ids, the devices and their acknowledgments. */
    private static final int CONTACTS_TREE = 3;
    /** The units of each device. */
    private static final int DEVICE_UNITS_TREE = 20;

    @TempDir
    Path tempDir;

    private final Map<String, Device> devices = new HashMap<>();
    private final List<Host> hosts = new ArrayList<>();
    private ProfileId alice;
    private byte[] aliceAccessKey;

    @AfterEach
    void tearDown() throws Exception {
        for (Device device : devices.values())
            device.close();
        for (Host host : hosts)
            host.stop().get(10, TimeUnit.SECONDS);
        // damaged databases would only be noticed later
        for (String name : devices.keySet()) {
            var storage = new DataStorage();
            new DeviceState(storage); // registers the root handles required by the check
            var report = StorageCheck.check(storage, file(name));
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private String file(String name) {
        return tempDir.resolve(name + ".db").toString();
    }

    /** Starts a device, or restarts it. */
    private Device start(String name) {
        Device previous = devices.get(name);
        if (previous != null)
            previous.close();
        Device device = new Device();
        devices.put(name, device);
        device.start(file(name));
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    /** Starts the device on which alice is created. */
    private Device startFirst() {
        Device device = start("a");
        alice = device.createProfile("Alice");
        aliceAccessKey = device.exportAccessKey(alice);
        return device;
    }

    private Device startJoining(String name) {
        Device device = start(name);
        device.importAccessKey(aliceAccessKey);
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
     * The content must only be read while holding the device lock: the network threads,
     * such as the one delivering messages, can change it at any time.
     */
    private ProfileSyncUnit unit(Device device) {
        return device.read(() -> device.findAnyProfileSyncUnit(alice));
    }

    private int activeParticipants(Device device) {
        return device.read(() -> unit(device).participantStore.active().size());
    }

    private JoinStateProto joinState(Device device) {
        // only accessible in the base class
        OperationBasedSyncUnit<?> unit = unit(device);
        return unit.joinState();
    }

    private void createContact(Device device, String name) {
        device.modify(() -> unit(device).contacts.create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private List<String> contacts(Device device) {
        return device.read(() -> unit(device).contacts.list().stream().map(c -> c.data().getFirstName()).sorted()
                .toList());
    }

    private Path randomFile(int size) throws Exception {
        byte[] content = new byte[size];
        new Random(size).nextBytes(content);
        return Files.write(tempDir.resolve("file" + size), content);
    }

    /**
     * A device has contacts, drafts with and without files, a message to oneself, one
     * in the outbox and a deleted one. Another device joins. Verifies that it only
     * retrieves the operations after the snapshot, that a third device joins through
     * the second one, and that the content is available and can be changed on each
     * of them.
     */
    @Test
    void devicesJoinUsingSnapshot() throws Exception {
        Device a = startFirst();
        ProfileId bob = a.createProfile("Bob");
        var received = TestMessages.send(a, bob, alice, "text", List.of(randomFile(1000)));
        var deleted = TestMessages.send(a, bob, alice, "deleted", List.of(randomFile(2000)));
        a.modify(() -> unit(a).messages.deleteInboxMessage(deleted.key()));
        a.removeProfile(bob); // cannot be delivered
        for (int i = 0; i < 3; i++)
            createContact(a, "" + i);
        var draft = a.drafts.create(alice, bob, "x".repeat(300_000));
        a.drafts.addFile(alice, draft, randomFile(0));
        a.drafts.addFile(alice, draft, randomFile(3_000_000));
        a.drafts.create(alice, alice, "");
        TestMessages.send(a, alice, alice, "to oneself", List.of(randomFile(1000)));
        TestMessages.send(a, alice, bob, "pending", List.of());

        Device b = startJoining("b");
        sync(b, a);
        assertTrue(b.hasProfileSyncUnit(alice));
        // only the one adding the device, and those recording its units after joining each of them
        assertEquals(3, b.read(() -> TestSyncUnits.operations(unit(b))).size());
        Device c = startJoining("c");
        sync(c, b);
        assertTrue(c.hasProfileSyncUnit(alice));
        sync(a, c);
        assertEquals(3, activeParticipants(a));
        for (Device device : List.of(b, c)) {
            assertEquals(List.of("0", "1", "2"), contacts(device));
            assertEquals(1, device.read(() -> TestMessages.outbox(unit(device).messages, null, 10)).size());
            assertEquals(1, device.read(() -> unit(device).messages.inbox(null, 10)).size());
            assertEquals(1, device.read(() -> unit(device).messages.unreadCount()));
            device.read(() -> {
                TestMessages.checkConversations(unit(device).messages);
                return null;
            });
            assertEquals(1000, device.read(
                    () -> unit(device).messages.contentLength(MessageBox.INBOX, received.key(), 2)));
        }
        assertEquals(a.read(() -> TestSyncUnits.describeDevices(unit(a))),
                c.read(() -> TestSyncUnits.describeDevices(unit(c))));

        TestMessages.send(c, alice, draft);
        createContact(b, "3");
        sync(b, c);
        sync(a, b);
        sync(c, b);
        for (Device device : devices.values()) {
            assertEquals(List.of("0", "1", "2", "3"), contacts(device));
            assertEquals(2, device.read(() -> TestMessages.outbox(unit(device).messages, null, 10)).size());
            assertNull(device.haltedBy());
        }
    }

    /**
     * Two other devices create contacts while a device is joining, at each step of
     * writing the snapshot. In between, the supplying device merges and would replace
     * its base snapshot. Verifies that this does not happen, and that all devices
     * have the same contacts in the end.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void changesWhileJoiningArrive() throws Exception {
        Device a = startFirst();
        Device b = startJoining("b");
        sync(b, a);
        a.drafts.create(alice, alice, "x".repeat(5_000_000));
        sync(b, a);
        createContact(b, "first");
        sync(a, b);
        Device c = startJoining("c");
        var steps = new AtomicInteger();
        var base = new HashSet<TimestampP2P>();
        Connection connection = connect(a, b);
        TestDevices.failCommits(c, () -> {
            if (!joinState(c).hasSnapshot())
                return false;
            base.add(a.read(() -> unit(a).baseSnapshot()));
            createContact(a, "a" + steps.get());
            createContact(b, "b" + steps.getAndIncrement());
            a.network().sync.retrieveAll(connection, () -> false);
            return false;
        });
        sync(c, a);
        assertTrue(steps.get() >= 4, steps + " steps");
        assertEquals(1, base.size());
        assertTrue(c.hasProfileSyncUnit(alice));
        sync(b, a);
        sync(a, b);
        sync(c, a);
        assertEquals(1 + 2 * steps.get(), contacts(a).size());
        assertEquals(contacts(a), contacts(b));
        assertEquals(contacts(a), contacts(c));
    }

    /** Joins, but closes the connection once some of the data has been written. */
    private void interrupt(Device device, Device source) {
        Connection connection = connect(device, source);
        var active = new AtomicBoolean(true);
        TestDevices.failCommits(device, () -> {
            if (active.get() && joinState(device).getPosition().getOffset() > 1_000_000)
                connection.close();
            return false;
        });
        assertThrows(RuntimeException.class, () -> device.network().sync.retrieveAll(connection, () -> false));
        active.set(false);
        assertFalse(device.hasProfileSyncUnit(alice));
        assertTrue(joinState(device).hasPosition());
    }

    /**
     * Interrupts the transfer of a large text and restarts both devices. In the
     * meantime, the other devices have changes and acknowledge them. Verifies that
     * only the remaining data is sent, as the new device keeps the base snapshot from
     * advancing. Then does the same with a further device, which continues with
     * another supplying device having a snapshot at the same operation, as agreed by
     * the profile. Verifies that
     * the transfer starts again, as the short participant ids can differ.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void interruptedTransferContinues() throws Exception {
        String text = "x".repeat(5_000_000);
        Device a = startFirst();
        var draft = a.drafts.create(alice, alice, text);
        Device b = startJoining("b");
        sync(b, a);
        sync(a, b);
        for (String name : List.of("same", "other")) {
            boolean continued = name.equals("same");
            interrupt(startJoining(name), a);
            createContact(a, name);
            sync(b, a);
            b.modify(() -> unit(b).acknowledge(1));
            sync(a, b);
            a = start("a");
            Device device = start(name);
            var state = joinState(device);
            Device source = continued ? a : b;
            var responses = respond(source, unit(device).participantId, state);
            assertEquals(continued, responses.get(0).getStart().getContinued());
            var first = responses.get(1).getChunk();
            assertEquals(continued ? state.getPosition().getOffset() : 0, first.getOffset());
            assertEquals(continued ? state.getPosition().getTree() : 0, first.getTree());

            if (!continued)
                device.modify(() -> unit(device).allowOtherSupplier());
            sync(device, source);
            assertTrue(device.hasProfileSyncUnit(alice));
            assertEquals(contacts(source), contacts(device));
            assertEquals(text, device.drafts.text(alice, draft));
        }
    }

    /** Lets a device receive the snapshot, but not the later operations. */
    private void receiveSnapshot(Device device, Device source) {
        var joinService = new JoinService(device, device.network().profileProofs,
                new JoinProtocol(new JoinResponseService(device), device.network().profileProofs));
        Connection connection = connect(device, source);
        device.network().profileProofs.hostedProfiles(connection, List.of(alice));
        assertEquals(SyncResult.Status.COMPLETED, joinService.join(connection, unit(device), bytes -> {
        }).status());
        assertTrue(joinState(device).getSnapshotReceived());
    }

    /**
     * The device which supplied the snapshot is lost before the later operations have
     * been retrieved. Verifies that another device is not used, also after a restart,
     * until the user agrees to it, and that the new device then has the state of the
     * other one, without the contact which only the lost device had.
     */
    @Test
    void profileCanSwitchToAnotherSupplier() throws Exception {
        Device a = startFirst();
        createContact(a, "1");
        Device b = startJoining("b");
        sync(b, a);
        createContact(a, "lost");
        Device c = startJoining("c");
        receiveSnapshot(c, a);
        a.close();
        Device c2 = start("c");
        assertEquals(a.name(), unit(c2).joinSupplier().getDeviceName());
        createContact(b, "2");
        sync(c2, b);
        assertFalse(c2.hasProfileSyncUnit(alice));
        assertTrue(joinState(c2).getSnapshotReceived());

        c2.modify(() -> unit(c2).allowOtherSupplier());
        assertTrue(joinState(c2).getSnapshotReceived()); // nothing has been discarded yet
        sync(c2, b);
        assertTrue(c2.hasProfileSyncUnit(alice));
        assertEquals(List.of("1", "2"), contacts(c2));
        createContact(c2, "3");
        sync(b, c2);
        assertEquals(List.of("1", "2", "3"), contacts(b));
    }

    /**
     * The user agrees to use another device, but the one which supplied the snapshot
     * returns first. Verifies that joining is completed using the snapshot received
     * before, and that the other devices accept the changes of the new one.
     */
    @Test
    void joiningContinuesIfSupplierReturnsFirst() {
        Device a = startFirst();
        createContact(a, "1");
        Device b = startJoining("b");
        sync(b, a);
        Device c = startJoining("c");
        receiveSnapshot(c, a);
        var snapshots = c.read(() -> TestSyncUnits.snapshots(unit(c)));
        c.modify(() -> unit(c).allowOtherSupplier());
        createContact(a, "2");
        sync(c, a);
        assertTrue(c.hasProfileSyncUnit(alice));
        assertEquals(snapshots.getFirst(), c.read(() -> unit(c).baseSnapshot()));
        assertEquals(List.of("1", "2"), contacts(c));
        createContact(c, "3");
        sync(b, c);
        assertEquals(List.of("1", "2", "3"), contacts(b));
    }

    /** The responses of a device, as if the requesting device had proven the profile. */
    private List<JoinResponseProto> respond(Device device, ParticipantId author, JoinStateProto state) {
        var result = new ArrayList<JoinResponseProto>();
        new JoinResponseService(device).respond(request(author, state), profiles -> profiles, result::add);
        return result;
    }

    private JoinRequestProto request(ParticipantId author, JoinStateProto state) {
        return JoinRequestProto.newBuilder().setUnitId(ProfileSyncUnit.syncUnitId(alice).toProto())
                .setStateFormat(1)
                .setParticipant(ParticipantAddOperationProto.newBuilder().setSupportedVersion(1)
                        .setParticipantId(ByteString.copyFrom(author.bytes()))
                        .setDeviceName("name"))
                .setState(state).build();
    }

    /**
     * Requests to join without proving to host the profile. Verifies that nothing is
     * sent, and that the device is not added.
     */
    @Test
    void deviceHasToHostTheProfile() {
        Device a = startFirst();
        var responses = new ArrayList<JoinResponseProto>();
        new JoinResponseService(a).respond(
                request(ParticipantId.generate(), JoinStateProto.getDefaultInstance()),
                profiles -> Set.of(), responses::add);
        assertEquals(List.of(
                JoinResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_NOT_PROVEN).build()), responses);
        assertEquals(1, activeParticipants(a));
    }

    /**
     * A peer hosting the profile sends a snapshot which violates the protocol, or has
     * missing or modified entries: each chunk is removed, repeated, given another
     * key, and its data is replaced. Verifies that each of them is recognized as
     * invalid, that nothing is kept, that the device is not halted, and that it can
     * join afterwards.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void malformedSnapshotsAreRejected() throws Exception {
        Device a = startFirst();
        ProfileId bob = a.createProfile("Bob");
        a.removeProfile(bob);
        createContact(a, "contact");
        var draft = a.drafts.create(alice, bob, "draft");
        a.drafts.addFile(alice, draft, randomFile(1000));
        TestMessages.send(a, alice, alice, "text", List.of(randomFile(100)));
        TestMessages.send(a, alice, bob, "text", List.of());
        Device b = startJoining("b");
        var valid = respond(a, unit(b).participantId, JoinStateProto.getDefaultInstance());
        var start = valid.getFirst();
        var end = valid.getLast();
        var chunks = valid.subList(1, valid.size() - 1);
        assertTrue(chunks.size() > 15, chunks.size() + " chunks");

        var cases = new ArrayList<List<JoinResponseProto>>();
        cases.add(List.of(end));
        cases.add(valid.subList(1, valid.size())); // no start
        cases.add(List.of(JoinResponseProto.getDefaultInstance()));
        cases.add(with(valid, 0, modifiedStart(start, true)));
        var noSnapshot = start.toBuilder();
        noSnapshot.getStartBuilder().clearSnapshot();
        cases.add(with(valid, 0, noSnapshot.build()));
        var invalidClock = start.toBuilder();
        invalidClock.getStartBuilder().getClocksBuilder(0).setClock(Long.MAX_VALUE);
        cases.add(with(valid, 0, invalidClock.build()));
        var trees = new ArrayList<Integer>(); // of the modified chunk, for the error message
        cases.forEach(ignored -> trees.add(-1));
        for (int i = 1; i <= chunks.size(); i++) {
            var chunk = valid.get(i);
            // nothing else refers to a contact, so these changes cannot be recognized
            boolean isContact = chunk.getChunk().getTree() == CONTACTS_TREE;
            var without = new ArrayList<>(valid);
            without.remove(i);
            // a device without an entry has not recorded its units yet
            if (!isContact && chunk.getChunk().getTree() != DEVICE_UNITS_TREE)
                cases.add(without);
            var repeated = new ArrayList<>(valid);
            repeated.add(i, chunk);
            cases.add(repeated);
            byte[] key = chunk.getChunk().getKey().toByteArray();
            key[key.length - 1]++;
            if (!isContact)
                cases.add(with(valid, i, modified(chunk, c -> c.setKey(ByteString.copyFrom(key)))));
            cases.add(with(valid, i, modified(chunk, c -> c.setKey(ByteString.EMPTY))));
            cases.add(with(valid, i, modified(chunk, c -> c.setTree(1000))));
            cases.add(with(valid, i, modified(chunk, c -> c.setTree(-1))));
            cases.add(with(valid, i, modified(chunk, c -> c.setPart(-1))));
            cases.add(with(valid, i, modified(chunk, c -> c.setOffset(1))));
            cases.add(with(valid, i, modified(chunk, c -> c.setLastOfPart(false))));
            if (chunk.getChunk().getPart() == 0) // the content of texts and files is not known
                cases.add(with(valid, i, modified(chunk, c -> c.setData(ByteString.copyFromUtf8("garbage")))));
            while (trees.size() < cases.size())
                trees.add(chunk.getChunk().getTree());
        }

        var responses = new ArrayList<JoinResponseProto>();
        Host malicious = SimulatedPeer.start(a.hostedAccessKeys(List.of(alice)).get(0), context -> context,
                new SimulatedPeer.RawProtocol(JoinProtocol.PROTOCOL, stream -> {
                    MessageFraming.read(stream.getIn(), JoinRequestProto.parser());
                    for (var response : responses)
                        MessageFraming.write(stream.getOut(), response);
                    // the device closes the stream
                    assertThrows(RuntimeException.class,
                            () -> MessageFraming.read(stream.getIn(), JoinRequestProto.parser()));
                }));
        hosts.add(malicious);
        b.network().peerFound(SimulatedPeer.info(malicious));
        var service = new JoinService(b, b.network().profileProofs,
                new JoinProtocol(new JoinResponseService(b), b.network().profileProofs));
        var connection = b.network().connect(malicious.peerId());
        b.network().profileProofs.hostedProfiles(connection, List.of(alice));
        for (int i = 0; i < cases.size(); i++) {
            responses.clear();
            responses.addAll(cases.get(i));
            int index = i;
            assertEquals(SyncResult.Status.INVALID, service.join(connection, unit(b), bytes -> {
            }).status(), () -> "case " + index + " of tree " + trees.get(index));
            assertNull(b.haltedBy());
            assertEquals(JoinStateProto.getDefaultInstance(), joinState(b));
        }
        sync(b, a);
        assertTrue(b.hasProfileSyncUnit(alice));
        assertEquals(contacts(a), contacts(b));
        assertNotEquals(unit(a).participantId, unit(b).participantId);
    }

    private static List<JoinResponseProto> with(List<JoinResponseProto> list, int index, JoinResponseProto value) {
        var result = new ArrayList<>(list);
        result.set(index, value);
        return result;
    }

    private static JoinResponseProto modifiedStart(JoinResponseProto response, boolean continued) {
        var builder = response.toBuilder();
        builder.getStartBuilder().setContinued(continued);
        return builder.build();
    }

    private static JoinResponseProto modified(JoinResponseProto response,
            Consumer<SnapshotChunkProto.Builder> modification) {
        var builder = response.toBuilder();
        modification.accept(builder.getChunkBuilder());
        return builder.build();
    }
}
