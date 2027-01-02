package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.MessageFraming;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.PeerInfo;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.profile.ProfileProofs;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.OperationChunkProto;
import com.github.ruediste.p2psync.proto.Sync.SyncEndProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncStartProto;
import com.github.ruediste.p2psync.proto.Unit.UnitRequirementProto;
import com.github.ruediste.p2psync.sync.SyncResult.Status;
import com.google.protobuf.ByteString;

/**
 * Tests retrieving the operations of a profile from other devices, over loopback TCP
 * connections. The logs of the devices are compared byte by byte. How operations
 * are merged is tested by {@code MergeTest}.
 */
public class SyncServiceTest {
    @TempDir
    Path tempDir;

    private final List<Device> devices = new ArrayList<>();
    private final List<Host> hosts = new ArrayList<>();
    private ProfileId alice;
    private byte[] aliceAccessKey;

    @AfterEach
    void tearDown() throws Exception {
        for (Device device : devices)
            device.close();
        for (Host host : hosts)
            host.stop().get(10, TimeUnit.SECONDS);
    }

    /** Starts a device without profiles. */
    private Device startEmpty(String name) {
        Device device = new Device();
        device.start(tempDir.resolve(name + ".db").toString());
        devices.add(device);
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        return device;
    }

    /**
     * Starts a device hosting alice. All devices started this way have the operations
     * adding them, so only those authored later are transferred.
     */
    private Device start(String name) {
        Device device = startEmpty(name);
        if (alice == null) {
            alice = device.createProfile("Alice");
            aliceAccessKey = device.exportAccessKey(alice);
        } else {
            Device source = devices.stream().filter(other -> other != device && unit(other) != null).findFirst().get();
            TestDevices.importAndJoin(device, aliceAccessKey, source);
            for (Device other : devices) {
                if (other == device || unit(other) == null)
                    continue;
                exchange(device, other);
            }
        }
        return device;
    }

    private void exchange(Device source, Device target) {
        target.modify(() -> {
            source.read(() -> {
                TestSyncUnits.transfer(unit(source), unit(target), Integer.MAX_VALUE);
                return null;
            });
            TestSyncUnits.merge(unit(target));
        });
    }

    /**
     * The content must only be read while holding the device lock: the network threads
     * can change it at any time.
     */
    private ProfileSyncUnit unit(Device device) {
        return device.read(() -> device.findAnyProfileSyncUnit(alice));
    }

    private List<TimestampP2P> operations(Device device) {
        return device.read(() -> TestSyncUnits.operations(unit(device)));
    }

    private static Connection connect(Device device, Device peer) {
        device.network().peerFound(peer.network().self());
        return device.network().connect(peer.network().self().getPeerId());
    }

    private SyncResult retrieve(Device target, Device source) {
        return target.network().sync.retrieve(connect(target, source), ProfileSyncUnit.syncUnitId(alice));
    }

    /** What the device requires of others depends on the version only. */
    private static SyncResult result(Status status, int operations) {
        return new SyncResult(status, operations, null, status == Status.COMPLETED
                ? UnitRequirementProto.newBuilder().setUnitVersion(1).setStateFormat(1).build() : null);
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

    private void assertSameOperations(Device expected, Device actual) {
        expected.read(() -> actual.read(() -> {
            assertSameOperations(unit(expected), unit(actual));
            return null;
        }));
    }

    private static void assertSameOperations(ProfileSyncUnit expected, ProfileSyncUnit actual) {
        var timestamps = TestSyncUnits.operations(expected);
        assertEquals(timestamps, TestSyncUnits.operations(actual));
        var expectedParts = expected.operations.log;
        var actualParts = actual.operations.log;
        for (var timestamp : timestamps) {
            assertEquals(expectedParts.parts(timestamp), actualParts.parts(timestamp));
            for (int part : expectedParts.parts(timestamp))
                assertArrayEquals(expectedParts.read(timestamp, part, 0, Integer.MAX_VALUE),
                        actualParts.read(timestamp, part, 0, Integer.MAX_VALUE));
        }
        assertEquals(expected.receivedClocks(), actual.receivedClocks());
    }

    // ------------------------------------------------------------------
    // Transfers
    // ------------------------------------------------------------------

    /**
     * Retrieves contacts, drafts with an empty text, an empty file and a large
     * file, and a message which was sent. Verifies that the logs are identical and
     * the operations are only applied by merging, that a second transfer is empty,
     * and that a third device can retrieve the operations from the second one,
     * together with those of the second one.
     */
    @Test
    void operationsArriveAndAreForwarded() throws Exception {
        Device a = start("a");
        Device b = start("b");
        Device c = start("c");
        int initial = operations(a).size();
        createContact(a, "Bob");
        a.modify(() -> unit(a).contacts.delete(unit(a).contacts.list().get(0).id()));
        createContact(a, "Carol");
        a.drafts.create(alice, alice, "");
        TestMessages.send(a, alice, alice, "x".repeat(200_000),
                List.of(randomFile(0), randomFile(1_500_000), randomFile(1000)));
        int count = operations(a).size() - initial;

        assertEquals(result(Status.COMPLETED, count), retrieve(b, a));
        assertSameOperations(a, b);
        assertEquals(List.of(), contacts(b));
        assertEquals(result(Status.COMPLETED, 0), retrieve(b, a));

        createContact(b, "Dave");
        // the operations of a are not merged yet
        assertEquals(result(Status.COMPLETED, count + 1), retrieve(c, b));
        assertSameOperations(b, c);
        c.modify(() -> TestSyncUnits.merge(unit(c)));
        assertEquals(List.of("Carol", "Dave"), contacts(c));
        assertEquals(result(Status.COMPLETED, 1), retrieve(a, c));
        assertSameOperations(c, a);
    }

    /**
     * Closes the connection while a file is being transferred, and restarts the
     * retrieving device. Verifies that the data received so far is kept, that a
     * responding device is asked for the remaining data only, and that the operation
     * is completed by another device.
     */
    @Test
    void interruptedTransferContinuesWithAnotherDevice() throws Exception {
        Device a = start("a");
        Device b = start("b");
        Device c = start("c");
        createContact(a, "Bob");
        TestMessages.send(a, alice, alice, "text", List.of(randomFile(4_000_000)));
        createContact(a, "Carol");
        retrieve(c, a);
        int count = operations(a).size();

        Connection connection = connect(b, a);
        var commits = new AtomicInteger();
        TestDevices.failCommits(b, () -> {
            if (commits.incrementAndGet() == 2)
                connection.close();
            return false;
        });
        assertThrows(RuntimeException.class,
                () -> b.network().sync.retrieve(connection, ProfileSyncUnit.syncUnitId(alice)));
        b.close();
        Device b2 = startEmpty("b");
        var incomplete = b2.read(() -> unit(b2).incompleteOperations());
        assertEquals(1, incomplete.size());
        var entry = incomplete.entrySet().iterator().next();
        assertTrue(entry.getValue().getPart() > 0);
        assertTrue(entry.getValue().getOffset() >= 1_000_000 && entry.getValue().getOffset() < 4_000_000);

        var request = SyncService.request(ProfileSyncUnit.syncUnitId(alice),
                b2.read(() -> unit(b2).receivedClocks()), incomplete);
        var first = respond(c, request).get(1).getChunk();
        assertEquals(entry.getKey().toProto(), first.getTimestamp());
        assertEquals(entry.getValue().getPart(), first.getPart());
        assertEquals(entry.getValue().getOffset(), first.getOffset());

        int remaining = count - operations(b2).size() + 1;
        assertEquals(result(Status.COMPLETED, remaining), retrieve(b2, c));
        assertSameOperations(a, b2);
    }

    /** The responses of a device, as if the requesting device had proven the profile. */
    private static List<SyncResponseProto> respond(Device device, SyncRequestProto request) {
        var result = new ArrayList<SyncResponseProto>();
        new SyncResponseService(device).respond(request, profiles -> profiles, result::add);
        return result;
    }

    /**
     * Retrieves an operation of which the device already has more data than the
     * operation contains. Verifies that the data is discarded and the operation
     * transferred from the beginning, instead of failing each time.
     */
    @Test
    void impossiblePositionRestartsOperation() {
        Device a = start("a");
        Device b = start("b");
        createContact(a, "Bob");
        var timestamp = operations(a).getLast();
        b.modify(() -> unit(b).receive(timestamp, 0, 0, new byte[10_000]));
        assertEquals(result(Status.COMPLETED, 1), retrieve(b, a));
        assertSameOperations(a, b);
    }

    /**
     * Adds an operation while a response is being sent. Verifies that only the
     * operations announced at the start are sent: later ones could be missing
     * predecessors which were retrieved in the meantime.
     */
    @Test
    void onlyAnnouncedOperationsAreSent() {
        Device a = start("a");
        createContact(a, "Bob");
        var expected = operations(a).stream().map(TimestampP2P::toProto).toList();
        var responses = new ArrayList<SyncResponseProto>();
        new SyncResponseService(a).respond(
                SyncRequestProto.newBuilder().setUnitId(ProfileSyncUnit.syncUnitId(alice).toProto()).build(),
                profiles -> profiles, response -> {
                    if (response.hasStart())
                        createContact(a, "Carol");
                    responses.add(response);
                });
        assertEquals(5, responses.size());
        assertEquals(expected,
                responses.subList(1, 4).stream().map(response -> response.getChunk().getTimestamp()).toList());
        assertTrue(responses.get(4).hasEnd());
    }

    /**
     * The example of the section "Avoiding Gaps" in {@code doc/core-concepts.md}:
     * while device b is sending its operations, it retrieves two operations of c, one
     * of which is inserted before the position reached. Verifies that neither of
     * them is sent, and that both are sent in response to the next request.
     */
    @Test
    void operationsInsertedWhileSendingLeaveNoGap() {
        Device b = start("b");
        Device c = start("c");
        Device d = start("d");
        createContact(c, "c1");
        retrieve(b, c);
        for (int i = 0; i < 4; i++)
            createContact(d, "d" + i);
        retrieve(b, d);
        createContact(c, "c2"); // without knowing the operations of d
        var inserted = operations(c).getLast();
        retrieve(c, d);
        createContact(c, "c3");
        var before = operations(b);
        var clocks = b.read(() -> unit(b).receivedClocks());

        var sent = new ArrayList<TimestampP2P>();
        new SyncResponseService(b).respond(SyncService.request(ProfileSyncUnit.syncUnitId(alice), Map.of(), Map.of()),
                profiles -> profiles, response -> {
                    if (response.hasChunk())
                        sent.add(TimestampP2P.fromProto(response.getChunk().getTimestamp()));
                    if (sent.size() == before.size() - 1)
                        retrieve(b, c);
                });
        assertEquals(before, sent);
        var after = operations(b);
        assertTrue(after.indexOf(inserted) < before.size() - 1, "Not inserted before the position reached");

        var remaining = respond(b, SyncService.request(ProfileSyncUnit.syncUnitId(alice), clocks, Map.of())).stream()
                .filter(SyncResponseProto::hasChunk)
                .map(response -> TimestampP2P.fromProto(response.getChunk().getTimestamp())).toList();
        assertEquals(after.stream().filter(timestamp -> !before.contains(timestamp)).toList(), remaining);
        assertEquals(2, remaining.size());
    }

    /**
     * Retrieves more operations than are examined at once by the responding device,
     * of which the first ones are known already. Verifies that all are received
     * exactly once.
     */
    @Test
    void largeLogIsSentInPages() {
        Device a = start("a");
        Device b = start("b");
        createContact(a, "first");
        retrieve(b, a);
        int count = SyncResponseService.PAGE_SIZE + 10;
        a.modify(() -> {
            for (int i = 0; i < count; i++)
                unit(a).contacts.create(ContactProto.newBuilder().setFirstName("" + i).build());
        });
        assertEquals(result(Status.COMPLETED, count), retrieve(b, a));
        assertEquals(operations(a), operations(b));
    }

    // ------------------------------------------------------------------
    // Invalid data
    // ------------------------------------------------------------------

    /**
     * Damages operations in the log of the responding device: a small one, and one
     * which is written in several steps before it can be verified. Verifies that
     * only the operations before it are kept, and that all are retrieved once the
     * log has been repaired.
     */
    @Test
    void invalidSignatureEndsTransfer() throws Exception {
        for (int size : new int[] { 1000, 3_000_000 }) {
            alice = null;
            Device a = start("a" + size);
            Device b = start("b" + size);
            int initial = operations(b).size();
            createContact(a, "Bob");
            TestMessages.send(a, alice, alice, "text", List.of(randomFile(size)));
            var timestamps = operations(a);
            var log = unit(a).operations.log;
            // other threads use the device as well
            var damaged = a.read(() -> timestamps.stream()
                    .filter(t -> log.contains(t, 1) && log.length(t, 1) == size).findFirst().get());
            int valid = timestamps.indexOf(damaged);
            assertTrue(valid > initial);
            byte[] original = a.read(() -> log.read(damaged, 1, size - 1, 1));

            write(a, damaged, size - 1, (byte) (original[0] + 1));
            assertEquals(result(Status.INVALID, valid - initial), retrieve(b, a));
            assertEquals(timestamps.subList(0, valid), operations(b));
            assertEquals(Map.of(), b.read(() -> unit(b).incompleteOperations()));

            write(a, damaged, size - 1, original[0]);
            assertEquals(result(Status.COMPLETED, timestamps.size() - valid), retrieve(b, a));
            assertSameOperations(a, b);
        }
    }

    /**
     * A peer sends a correctly signed operation of an unknown author which is
     * before the base snapshot of the retrieving device. Verifies that the response
     * is considered to be invalid, and that the operation is not stored.
     */
    @Test
    void operationBeforeBaseSnapshotEndsTransfer() throws Exception {
        Device a = start("a");
        createContact(a, "Bob");
        Device b = start("b");
        var early = new TimestampP2P(1, ParticipantId.generate());
        assertTrue(b.read(() -> unit(b).baseSnapshot()).compareTo(early) > 0);
        byte[] data = a.modify(() -> {
            var operations = unit(a).operations;
            operations.append(early, ByteString.EMPTY, aliceKey());
            byte[] object = operations.log.read(early, 0, 0, Integer.MAX_VALUE);
            operations.log.remove(early);
            return object;
        });
        var responses = List.of(start(Map.of(early.participantId(), 1L)),
                SyncResponseProto.newBuilder().setChunk(OperationChunkProto.newBuilder()
                        .setTimestamp(early.toProto()).setData(ByteString.copyFrom(data)).setLastOfOperation(true))
                        .build(),
                SyncResponseProto.newBuilder().setEnd(SyncEndProto.getDefaultInstance()).build());
        Host peer = startHost(aliceKey(), context -> context, stream -> {
            MessageFraming.read(stream.getIn(), SyncRequestProto.parser());
            responses.forEach(response -> MessageFraming.write(stream.getOut(), response));
        });
        b.network().peerFound(SimulatedPeer.info(peer));
        // the device can be changing its data in the background
        var before = operations(b);
        assertEquals(result(Status.INVALID, 0),
                b.network().sync.retrieve(b.network().connect(peer.peerId()), ProfileSyncUnit.syncUnitId(alice)));
        assertEquals(before, operations(b));
        assertNull(b.haltedBy());
    }

    /** Changes a byte of part 1 of an operation in the log. */
    private void write(Device device, TimestampP2P timestamp, long offset, byte data) {
        device.modify(() -> {
            unit(device).markChanged();
            unit(device).operations.log.write(timestamp, 1, offset, new byte[] { data });
        });
    }

    /**
     * Retrieves operations from a peer which hosts the profile, but violates the
     * protocol. Verifies that each response is recognized as invalid, that nothing
     * is stored, and that the device continues to work.
     */
    @Test
    void protocolViolationsAreRejected() throws Exception {
        Device a = start("a");
        Device b = startEmpty("b");
        b.importAccessKey(aliceAccessKey); // joining, thus without own operations
        // adding device a, and recording its units
        var valid = respond(a,
                SyncRequestProto.newBuilder().setUnitId(ProfileSyncUnit.syncUnitId(alice).toProto()).build());
        assertEquals(4, valid.size());
        SyncResponseProto start = valid.get(0), first = valid.get(1), second = valid.get(2), end = valid.get(3);
        ParticipantId author = unit(a).participantId;

        var cases = List.of(
                List.of(first, second, end), // no start
                List.of(end),
                List.of(start, end), // announced operations are missing
                List.of(start, second, first, end), // wrong order
                List.of(start, first, first, end), // sent twice
                List.of(start, modified(first, c -> c.setLastOfOperation(false)), second, end), // incomplete
                List.of(start, modified(first, c -> c.setLastOfOperation(false)), end),
                List.of(start, modified(first, c -> c.setPart(1)), end), // does not start at the beginning
                List.of(start, modified(first, c -> c.setOffset(1)), end),
                List.of(start, modified(first, c -> c.setLastOfOperation(false)),
                        modified(first, c -> c.setPart(2)), end), // part 1 is missing
                List.of(start, modified(first, c -> c.setLastOfOperation(false)), // not covered by the signature
                        modified(first, c -> c.setPart(1)), end),
                List.of(start, modified(first, c -> c.setData(ByteString.copyFromUtf8("garbage"))), end),
                List.of(start, modified(first, c -> c.clearTimestamp()), end),
                List.of(start, modified(first, // not announced
                        c -> c.setTimestamp(new TimestampP2P(100, author).toProto())), end),
                List.of(start(Map.of(author, -1L)), modified(first, // clock value out of range
                        c -> c.setTimestamp(new TimestampP2P(-1, author).toProto())), end),
                List.of(SyncResponseProto.getDefaultInstance()));
        var responses = new ArrayList<SyncResponseProto>();
        Host malicious = startHost(aliceKey(), context -> context, stream -> {
            MessageFraming.read(stream.getIn(), SyncRequestProto.parser());
            for (var response : responses)
                MessageFraming.write(stream.getOut(), response);
            // the device closes the stream
            assertThrows(RuntimeException.class,
                    () -> MessageFraming.read(stream.getIn(), SyncRequestProto.parser()));
        });
        b.network().peerFound(new PeerInfo(malicious.peerId(), malicious.network().listenAddresses()));
        for (var responseCase : cases) {
            responses.clear();
            responses.addAll(responseCase);
            var result = b.network().sync.retrieve(b.network().connect(malicious.peerId()),
                    ProfileSyncUnit.syncUnitId(alice));
            assertEquals(Status.INVALID, result.status(), () -> "case " + cases.indexOf(responseCase));
            // the first operation is kept if it was sent correctly
            assertEquals(result.operations(), operations(b).size());
            assertEquals(Map.of(), b.read(() -> unit(b).incompleteOperations()));
            if (result.operations() > 0) {
                b.removeProfile(alice);
                b.importAccessKey(aliceAccessKey);
            }
        }
        assertNull(b.haltedBy());
        assertEquals(result(Status.COMPLETED, 2), retrieve(b, a));
        assertSameOperations(a, b);
    }

    private static SyncResponseProto start(Map<ParticipantId, Long> clocks) {
        return SyncResponseProto.newBuilder()
                .setStart(SyncStartProto.newBuilder().addAllClocks(AuthorClocksHelper.toProto(clocks))).build();
    }

    private static SyncResponseProto modified(SyncResponseProto response,
            Consumer<OperationChunkProto.Builder> modification) {
        var builder = response.toBuilder();
        modification.accept(builder.getChunkBuilder());
        return builder.build();
    }

    // ------------------------------------------------------------------
    // Access
    // ------------------------------------------------------------------

    /**
     * Requests the operations from hosts which do not know the key of alice: one
     * does not return a proof, the other one a proof made for another connection.
     * Verifies that no data is sent, and that a host with a valid proof gets the
     * data.
     */
    @Test
    void operationsAreOnlySentToDevicesHostingTheProfile() throws Exception {
        Device a = start("a");
        createContact(a, "Bob");
        var notProven = SyncResponseProto.newBuilder().setRejected(SyncRejectionProto.SYNC_NOT_PROVEN).build();
        assertEquals(notProven, request(a, startHost(null, context -> context, P2PStream::close)));
        assertEquals(notProven, request(a, startHost(aliceKey(),
                context -> new ProfileProofs.Context(new byte[32], context.verifier(), context.prover(),
                        context.nonce()),
                P2PStream::close)));
        assertTrue(request(a, startHost(aliceKey(), context -> context, P2PStream::close)).hasStart());
    }

    /** The first response to a request of all operations of alice. */
    private SyncResponseProto request(Device device, Host host) throws Exception {
        PeerInfo peer = device.network().self();
        Connection connection = host.network()
                .connect(peer.getPeerId(), peer.getAddresses().toArray(new Multiaddr[0])).get(10, TimeUnit.SECONDS);
        try (P2PStream stream = connection.muxerSession()
                .createStream(new SimulatedPeer.RawProtocol(SyncProtocol.PROTOCOL, P2PStream::close))) {
            MessageFraming.write(stream.getOut(),
                    SyncRequestProto.newBuilder().setUnitId(ProfileSyncUnit.syncUnitId(alice).toProto()).build());
            return MessageFraming.read(stream.getIn(), SyncResponseProto.parser());
        }
    }

    /**
     * Requests operations from devices which do not host the profile, or do not have its
     * data. Verifies the results. Then the profile is imported on a device which was
     * asked for it just before on the same connection. Verifies that its request is
     * accepted at once.
     */
    @Test
    void profileImportedAfterChallengeIsAccepted() {
        Device a = start("a");
        Device b = startEmpty("b");
        createContact(a, "Bob");
        Connection connection = connect(a, b);
        assertEquals(result(Status.NOT_HOSTED, 0),
                a.network().sync.retrieve(connection, ProfileSyncUnit.syncUnitId(alice)));
        b.importAccessKey(aliceAccessKey);
        assertEquals(Set.of(), a.network().profileProofs.hostedProfiles(connection, List.of(alice)));
        assertEquals(result(Status.COMPLETED, 3), retrieve(b, a)); // adding device a, its units, and the contact

        Device c = startEmpty("c");
        c.importAccessKey(aliceAccessKey);
        assertEquals(result(Status.UNIT_UNAVAILABLE, 0), retrieve(a, c));
        assertThrows(IllegalArgumentException.class,
                () -> startEmpty("d").network().sync.retrieve(connection, ProfileSyncUnit.syncUnitId(alice)));
    }

    /**
     * Starts a second transfer while the first one is running. Verifies that it is
     * refused, and possible again afterwards.
     */
    @Test
    void onlyOneTransferAtATime() {
        Device a = start("a");
        Device b = start("b");
        createContact(a, "Bob");
        Connection connection = connect(b, a);
        var concurrent = new ArrayList<SyncResult>();
        TestDevices.failCommits(b, () -> {
            if (b.network() != null) // otherwise, the device is being closed
                concurrent.add(b.network().sync.retrieve(connection, ProfileSyncUnit.syncUnitId(alice)));
            return false;
        });
        assertEquals(result(Status.COMPLETED, 1),
                b.network().sync.retrieve(connection, ProfileSyncUnit.syncUnitId(alice)));
        assertEquals(List.of(result(Status.BUSY, 0)), concurrent);
        assertEquals(result(Status.COMPLETED, 0),
                b.network().sync.retrieve(connection, ProfileSyncUnit.syncUnitId(alice)));
    }

    private PrivKey aliceKey() {
        return devices.get(0).hostedAccessKeys(List.of(alice)).get(0);
    }

    /** See {@link SimulatedPeer#start}, for synchronization requests only. */
    private Host startHost(PrivKey accessKey, Function<ProfileProofs.Context, ProfileProofs.Context> context,
            Consumer<P2PStream> responder) throws Exception {
        Host host = SimulatedPeer.start(accessKey, context,
                new SimulatedPeer.RawProtocol(SyncProtocol.PROTOCOL, responder));
        hosts.add(host);
        return host;
    }
}
