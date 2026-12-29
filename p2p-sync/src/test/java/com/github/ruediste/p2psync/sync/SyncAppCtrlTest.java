package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.node.MessageFraming;
import com.github.ruediste.p2psync.node.NetworkConfig;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.TestNodes;
import com.github.ruediste.p2psync.proto.Sync.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.SyncEndProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncStartProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedResponseProto;
import com.github.ruediste.p2psync.sync.SimulatedPeer.RawProtocol;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * Tests when operations are retrieved from other nodes, and that these are notified of
 * changes, over loopback TCP connections. Unless stated otherwise, the pause between two
 * cycles is so long that changes only arrive due to a notification. The transfer itself is
 * tested by {@link SyncServiceTest}.
 */
public class SyncAppCtrlTest {
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final Duration NO_CYCLE = Duration.ofHours(1);

    @TempDir
    Path tempDir;

    private final List<Node> nodes = new ArrayList<>();
    private final List<Host> hosts = new ArrayList<>();
    private UserId alice;
    private byte[] aliceKeyPair;

    @AfterEach
    void tearDown() throws Exception {
        for (Node node : nodes)
            node.close();
        for (Host host : hosts)
            host.stop().get(10, TimeUnit.SECONDS);
    }

    /** Starts a node hosting alice, without starting its network. */
    private Node startOffline(String name) {
        Node node = new Node();
        nodes.add(node);
        node.start(tempDir.resolve(name + ".db").toString());
        if (alice == null) {
            alice = node.createUser("Alice");
            aliceKeyPair = node.exportUserKeyPair(alice);
        } else
            TestNodes.importWithEmptySyncUnit(node, aliceKeyPair);
        return node;
    }

    private Node start(String name, Duration syncInterval) {
        Node node = startOffline(name);
        node.startNetwork(NetworkConfig.loopback().withSyncInterval(syncInterval));
        return node;
    }

    private Node start(String name) {
        return start(name, NO_CYCLE);
    }

    /** Makes a node known to another one, as discovery would do. */
    private static void introduce(Node node, Node peer) {
        node.network().peerFound(peer.network().self());
    }

    /**
     * Starts a peer hosting alice which is not a node.
     *
     * @param changed called for each notification
     */
    private Host startPeer(Consumer<P2PStream> syncResponder, Consumer<UnitChangedProto> changed) throws Exception {
        PrivKey key = nodes.get(0).hostedUserKeys(List.of(alice)).get(0);
        Host host = SimulatedPeer.start(key, context -> context,
                new RawProtocol(SyncProtocol.PROTOCOL, stream -> {
                    MessageFraming.read(stream.getIn(), SyncRequestProto.parser());
                    syncResponder.accept(stream);
                }),
                new RawProtocol(UnitChangedProtocol.PROTOCOL, stream -> {
                    changed.accept(MessageFraming.read(stream.getIn(), UnitChangedProto.parser()));
                    MessageFraming.write(stream.getOut(), UnitChangedResponseProto.getDefaultInstance());
                    stream.close();
                }));
        hosts.add(host);
        return host;
    }

    /** Responds that there are no operations. */
    private static void respondEmpty(P2PStream stream) {
        MessageFraming.write(stream.getOut(),
                SyncResponseProto.newBuilder().setStart(SyncStartProto.getDefaultInstance()).build());
        MessageFraming.write(stream.getOut(),
                SyncResponseProto.newBuilder().setEnd(SyncEndProto.getDefaultInstance()).build());
    }

    private static void sendNotification(Host from, Node to, UserId user, Map<AuthorId, Long> clocks)
            throws Exception {
        var peer = to.network().self();
        var connection = from.network().connect(peer.getPeerId()).get(10, TimeUnit.SECONDS);
        try (var stream = connection.muxerSession()
                .createStream(new RawProtocol(UnitChangedProtocol.PROTOCOL, P2PStream::close))) {
            MessageFraming.write(stream.getOut(), UnitChangedProto.newBuilder()
                    .setUnitId(UserSyncUnit.syncUnitId(user).toProto())
                    .addAllClocks(AuthorClocksHelper.toProto(clocks)).build());
            MessageFraming.read(stream.getIn(), UnitChangedResponseProto.parser());
        }
    }

    private static void waitFor(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout: " + description);
            Thread.sleep(5);
        }
    }

    private void createContact(Node node, String name) {
        node.modify(() -> node.userSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private List<String> contacts(Node node) {
        return node.read(() -> node.userSyncUnit(alice).contacts.list().stream().map(c -> c.data().getFirstName())
                .sorted().toList());
    }

    private void waitForContacts(Node node, String... names) throws InterruptedException {
        waitFor("contacts " + List.of(names), () -> contacts(node).equals(List.of(names)));
    }

    /**
     * Three nodes in a chain, of which the first and the last one do not know each other.
     * Verifies that contacts created before connecting, and at both ends afterwards,
     * arrive at all nodes. Then sends a message to a user hosted by the last node only,
     * which has to be delivered by the node in the middle. Verifies that the sending node
     * learns that it was delivered.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void changesSpreadThroughOtherNodes() throws Exception {
        Node a = start("a");
        Node b = start("b");
        Node c = start("c");
        UserId bob = c.createUser("Bob");
        createContact(a, "1");
        createContact(c, "2");
        introduce(a, b);
        introduce(b, c);
        for (Node node : nodes)
            waitForContacts(node, "1", "2");
        createContact(a, "3");
        createContact(c, "4");
        for (Node node : nodes)
            waitForContacts(node, "1", "2", "3", "4");

        TestMessages.send(a, alice, bob, "hello");
        waitFor("the message is delivered",
                () -> a.read(() -> a.userSyncUnit(alice).messages.sent(null, 10).size()) == 1);
        assertEquals(1, c.read(() -> c.userSyncUnit(bob).messages.inbox(null, 10).size()));
    }

    /**
     * Node a retrieves from a peer which never sends the end. Verifies that a change of a
     * arrives at b meanwhile, and that the running transfer does not delay closing a.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void slowTransferDoesNotDelayNotifications() throws Exception {
        Node a = start("a");
        Node b = start("b");
        createContact(a, "1");
        introduce(b, a);
        waitForContacts(b, "1");

        var transferring = new CountDownLatch(1);
        Host slow = startPeer(stream -> {
            transferring.countDown();
            try {
                MessageFraming.read(stream.getIn(), SyncRequestProto.parser());
            } catch (RuntimeException e) {
                // closed by the node
            }
        }, notification -> {
        });
        a.network().peerFound(SimulatedPeer.info(slow));
        assertTrue(transferring.await(10, TimeUnit.SECONDS));
        createContact(a, "2");
        waitForContacts(b, "1", "2");

        long start = System.nanoTime();
        a.close();
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(millis < 1500, "Closing took " + millis + " ms");
    }

    /**
     * Creates many contacts on a node which is connected to another node and to a peer
     * counting the notifications. Verifies that these are combined, that the last one
     * contains the latest clock, and that they end once the nodes are up to date.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void notificationsAreCombinedAndEnd() throws Exception {
        Node a = start("a");
        Node b = start("b");
        introduce(b, a);
        var requested = new CountDownLatch(1);
        var notifications = new CopyOnWriteArrayList<UnitChangedProto>();
        Host peer = startPeer(stream -> {
            requested.countDown();
            respondEmpty(stream);
        }, notifications::add);
        a.network().peerFound(SimulatedPeer.info(peer));
        assertTrue(requested.await(10, TimeUnit.SECONDS));
        createContact(b, "0");
        waitForContacts(a, "0");

        for (int i = 1; i <= 50; i++)
            createContact(a, "" + i);
        waitFor("all contacts", () -> contacts(b).size() == 51);
        var clocks = a.read(() -> a.userSyncUnit(alice).receivedClocks());
        waitFor("the latest clocks", () -> !notifications.isEmpty()
                && AuthorClocksHelper.fromProto(notifications.getLast().getClocksList()).equals(clocks));
        int count = notifications.size();
        // creating the contacts could take longer than the delay
        assertTrue(count < 10, count + " notifications");
        Thread.sleep(1200);
        assertEquals(count, notifications.size());
    }

    /**
     * Changes a node which does not send notifications. Verifies that the change
     * arrives in the next cycle, repeatedly on the same connection.
     */
    @Test
    void changesArriveWithoutNotification() throws Exception {
        Node a = start("a", null);
        Node b = start("b", Duration.ofMillis(50));
        introduce(b, a);
        createContact(a, "1");
        waitForContacts(b, "1");
        createContact(a, "2");
        waitForContacts(b, "1", "2");
    }

    /**
     * A node knows a peer which cannot be reached and one which sends invalid data, in
     * addition to a working one. Verifies that changes of the latter arrive, and that the
     * invalid one is not asked again, neither in the following cycles nor after a
     * notification, whereas a notification of a working peer has this effect.
     */
    @Test
    void failingPeersDoNotPreventSynchronization() throws Exception {
        Node a = start("a", null);
        Node b = start("b", Duration.ofMillis(50));
        Host stopped = startPeer(SyncAppCtrlTest::respondEmpty, notification -> {
        });
        var stoppedInfo = SimulatedPeer.info(stopped);
        hosts.remove(stopped);
        stopped.stop().get(10, TimeUnit.SECONDS);
        var invalidRequests = new AtomicInteger();
        Host invalid = startPeer(stream -> {
            invalidRequests.incrementAndGet();
            MessageFraming.write(stream.getOut(),
                    SyncResponseProto.newBuilder().setEnd(SyncEndProto.getDefaultInstance()).build());
        }, notification -> {
        });
        b.network().peerFound(stoppedInfo);
        b.network().peerFound(SimulatedPeer.info(invalid));
        waitFor("the invalid peer is used", () -> invalidRequests.get() == 1);
        introduce(b, a);
        for (int i = 1; i <= 3; i++) {
            createContact(a, "" + i);
            int count = i;
            waitFor(i + " contacts", () -> contacts(b).size() == count);
            sendNotification(invalid, b, alice, Map.of(AuthorId.generate(), 1L));
        }
        assertEquals(1, invalidRequests.get());
    }

    /**
     * Sends notifications to a node. Verifies that it only retrieves operations if the
     * notification contains a clock which is higher than its own, and not for unknown
     * users.
     */
    @Test
    void onlyUsefulNotificationsCauseARequest() throws Exception {
        Node a = start("a");
        createContact(a, "1");
        var requests = new AtomicInteger();
        Host peer = startPeer(stream -> {
            requests.incrementAndGet();
            respondEmpty(stream);
        }, notification -> {
        });
        a.network().peerFound(SimulatedPeer.info(peer));
        waitFor("the first request", () -> requests.get() == 1);
        var clocks = a.read(() -> a.userSyncUnit(alice).receivedClocks());
        sendNotification(peer, a, alice, clocks);
        sendNotification(peer, a, UserId.fromPublicKey(
                PrivKey.generate(KeyType.ED25519).publicKey()),
                Map.of(AuthorId.generate(), 1L));
        Thread.sleep(200);
        assertEquals(1, requests.get());
        sendNotification(peer, a, alice, Map.of(AuthorId.generate(), 1L));
        waitFor("the second request", () -> requests.get() == 2);
    }

    /**
     * Removes the user while its operations are being retrieved. Verifies that this is not
     * considered to be a failure of the peer, and that the node keeps working.
     */
    @Test
    void userCanBeRemovedDuringTransfer() throws Exception {
        Node a = start("a", null);
        Host peer = startPeer(stream -> {
            a.removeUser(alice);
            respondEmpty(stream);
        }, notification -> {
        });
        createContact(a, "1");
        a.network().peerFound(SimulatedPeer.info(peer));
        var service = a.network().sync;
        assertTrue(service.retrieveAll(a.network().connect(peer.peerId()), () -> false));
        assertNull(a.blockedBy());
        assertEquals(Map.of(), service.receivedClocks());
    }

    /**
     * Receives an operation without merging it, as if the application had been closed in
     * between. Verifies that it is merged when the network is started, without any peer.
     */
    @Test
    void receivedOperationsAreMergedAtStart() throws Exception {
        Node a = startOffline("a");
        Node b = startOffline("b");
        createContact(a, "1");
        b.modify(() -> TestSyncUnits.transfer(a.userSyncUnit(alice), b.userSyncUnit(alice), 1));
        assertEquals(List.of(), contacts(b));
        b.startNetwork(NetworkConfig.loopback());
        waitForContacts(b, "1");
    }

    /**
     * The whole synchronization including discovery: two nodes find each other using
     * mDNS on the loopback interface. Verifies that contacts created before and
     * afterwards arrive.
     */
    @Test
    @Tag("integration")
    void discoveredNodesAreSynchronized() throws Exception {
        TestNodes.assumeMulticastAvailable();
        var config = new NetworkConfig("/ip4/127.0.0.1/tcp/0", true, InetAddress.getByName("127.0.0.1"), NO_CYCLE);
        Node a = startOffline("a");
        Node b = startOffline("b");
        createContact(a, "1");
        a.startNetwork(config);
        b.startNetwork(config);
        waitForContacts(b, "1");
        createContact(b, "2");
        waitForContacts(a, "1", "2");
    }
}
