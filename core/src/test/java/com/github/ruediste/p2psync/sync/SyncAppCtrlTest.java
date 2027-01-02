package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.MessageFraming;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.PeerInfo;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Protocol;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.proto.Sync.SyncEndProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRejectionProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncStartProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedProto;
import com.github.ruediste.p2psync.proto.Sync.UnitChangedResponseProto;
import com.github.ruediste.p2psync.sync.SimulatedPeer.RawProtocol;
import com.github.ruediste.p2psync.util.AppThreads;
import com.google.protobuf.ByteString;

/**
 * Tests when operations are retrieved from other devices, and that these are
 * notified of changes, over loopback TCP connections. Unless stated otherwise,
 * the pause between two cycles is so long that changes only arrive due to a
 * notification. The transfer itself is tested by {@link SyncServiceTest}.
 */
public class SyncAppCtrlTest {
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final Duration NO_CYCLE = Duration.ofHours(1);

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

    /** Starts a device hosting alice, without starting its network. */
    private Device startOffline(String name) {
        return startOffline(name, true);
    }

    /** @param join whether the unit of alice has to be available */
    private Device startOffline(String name, boolean join) {
        Device device = new Device();
        devices.add(device);
        device.start(tempDir.resolve(name + ".db").toString());
        if (alice == null) {
            alice = device.createProfile("Alice");
            aliceAccessKey = device.exportAccessKey(alice);
        } else if (join)
            TestDevices.importAndJoin(device, aliceAccessKey, devices.get(0));
        else
            device.importAccessKey(aliceAccessKey);
        return device;
    }

    private Device start(String name, Duration syncInterval) {
        Device device = startOffline(name);
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(syncInterval));
        return device;
    }

    private Device start(String name) {
        return start(name, NO_CYCLE);
    }

    /** Makes a device known to another one, as discovery would do. */
    private static void introduce(Device device, Device peer) {
        device.network().peerFound(peer.network().self());
    }

    /**
     * Starts a peer hosting alice which is not a device. It has nothing but the PROFILE
     * sync unit.
     *
     * @param syncResponder called for each request
     * @param changed       called for each notification
     */
    private Host startPeer(Consumer<P2PStream> syncResponder, Consumer<UnitChangedProto> changed) throws Exception {
        PrivKey key = devices.get(0).hostedAccessKeys(List.of(alice)).get(0);
        Host host = SimulatedPeer.start(key, context -> context,
                new RawProtocol(SyncProtocol.PROTOCOL, stream -> {
                    var request = MessageFraming.read(stream.getIn(), SyncRequestProto.parser());
                    if (request.getUnitId().equals(ProfileSyncUnit.syncUnitId(alice).toProto()))
                        syncResponder.accept(stream);
                    else
                        respondEmpty(stream);
                }),
                new RawProtocol(UnitChangedProtocol.PROTOCOL, stream -> {
                    var notification = MessageFraming.read(stream.getIn(), UnitChangedProto.parser());
                    if (notification.getUnitId().equals(ProfileSyncUnit.syncUnitId(alice).toProto()))
                        changed.accept(notification);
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

    private static void sendNotification(Host from, Device to, ProfileId profile, Map<ParticipantId, Long> clocks)
            throws Exception {
        var peer = to.network().self();
        var connection = from.network().connect(peer.getPeerId()).get(10, TimeUnit.SECONDS);
        try (var stream = connection.muxerSession()
                .createStream(new RawProtocol(UnitChangedProtocol.PROTOCOL, P2PStream::close))) {
            MessageFraming.write(stream.getOut(), UnitChangedProto.newBuilder()
                    .setUnitId(ProfileSyncUnit.syncUnitId(profile).toProto())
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

    private void createContact(Device device, String name) {
        device.modify(() -> device.profileSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName(name).build()));
    }

    private List<String> contacts(Device device) {
        return device.read(() -> device.profileSyncUnit(alice).contacts.list().stream()
                .map(c -> c.data().getFirstName())
                .sorted().toList());
    }

    private void waitForContacts(Device device, String... names) throws InterruptedException {
        waitFor("contacts " + List.of(names), () -> contacts(device).equals(List.of(names)));
    }

    /**
     * Three devices in a chain, of which the first and the last one do not know each
     * other. Verifies that contacts created before connecting, and at both ends
     * afterwards, arrive at all devices. Then sends a message to a profile hosted by the
     * last device only, which has to be delivered by the device in the middle. Verifies
     * that the sending device learns that it was delivered.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void changesSpreadThroughOtherDevices() throws Exception {
        Device a = start("a");
        Device b = start("b");
        Device c = start("c");
        ProfileId bob = c.createProfile("Bob");
        createContact(a, "1");
        createContact(c, "2");
        introduce(a, b);
        introduce(b, c);
        for (Device device : devices)
            waitForContacts(device, "1", "2");
        createContact(a, "3");
        createContact(c, "4");
        for (Device device : devices)
            waitForContacts(device, "1", "2", "3", "4");

        TestMessages.send(a, alice, bob, "hello");
        waitFor("the message is delivered",
                () -> a.read(() -> TestMessages.sent(a.profileSyncUnit(alice).messages, null, 10).size()) == 1);
        assertEquals(1, c.read(() -> c.profileSyncUnit(bob).messages.inbox(null, 10).size()));
    }

    /**
     * Device a retrieves from a peer which never sends the end. Verifies that a
     * change of a arrives at b meanwhile, and that the running transfer does not
     * delay closing a.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void slowTransferDoesNotDelayNotifications() throws Exception {
        Device a = start("a");
        Device b = start("b");
        createContact(a, "1");
        introduce(b, a);
        waitForContacts(b, "1");

        var transferring = new CountDownLatch(1);
        Host slow = startPeer(stream -> {
            transferring.countDown();
            try {
                MessageFraming.read(stream.getIn(), SyncRequestProto.parser());
            } catch (RuntimeException e) {
                // closed by the device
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
     * Creates many contacts on a device which is connected to another device and to a
     * peer counting the notifications. Verifies that these are combined, that the
     * last one contains the latest clock, and that they end once the devices are up
     * to date.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void notificationsAreCombinedAndEnd() throws Exception {
        Device a = start("a");
        Device b = start("b");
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
        var clocks = a.read(() -> a.profileSyncUnit(alice).receivedClocks());
        waitFor("the latest clocks", () -> !notifications.isEmpty()
                && AuthorClocksHelper.fromProto(notifications.getLast().getClocksList()).equals(clocks));
        int count = notifications.size();
        // creating the contacts could take longer than the delay
        assertTrue(count < 10, count + " notifications");
        Thread.sleep(1200);
        assertEquals(count, notifications.size());
    }

    /**
     * Keeps a peer busy with a notification, while two changes are made: one which is noticed
     * during this time, and one just before the peer answers. Verifies that no notification is
     * sent twice with the same clocks, and that the last one contains both changes.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void sameClocksAreNotNotifiedTwice() throws Exception {
        Device a = start("a");
        var requested = new CountDownLatch(1);
        var answer = new CountDownLatch(1);
        var notifications = new CopyOnWriteArrayList<Map<ParticipantId, Long>>();
        Host peer = startPeer(stream -> {
            requested.countDown();
            respondEmpty(stream);
        }, notification -> {
            notifications.add(AuthorClocksHelper.fromProto(notification.getClocksList()));
            try {
                answer.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        a.network().peerFound(SimulatedPeer.info(peer));
        assertTrue(requested.await(10, TimeUnit.SECONDS));
        createContact(a, "1");
        waitFor("the first notification", () -> notifications.size() == 1);
        createContact(a, "2");
        Thread.sleep(800); // longer than the time within which changes are combined
        createContact(a, "3");
        answer.countDown();

        var clocks = a.read(() -> a.profileSyncUnit(alice).receivedClocks());
        waitFor("the latest clocks", () -> notifications.getLast().equals(clocks));
        Thread.sleep(1200);
        assertEquals(Set.copyOf(notifications).size(), notifications.size());
        assertEquals(clocks, notifications.getLast());
    }

    /**
     * Changes a device which does not send notifications. Verifies that the change
     * arrives in the next cycle, repeatedly on the same connection.
     */
    @Test
    void changesArriveWithoutNotification() throws Exception {
        Device a = start("a", null);
        Device b = start("b", Duration.ofMillis(50));
        introduce(b, a);
        createContact(a, "1");
        waitForContacts(b, "1");
        createContact(a, "2");
        waitForContacts(b, "1", "2");
    }

    /**
     * A device knows a peer which cannot be reached and one which sends invalid data,
     * in addition to a working one. Verifies that changes of the latter arrive, and
     * that the invalid one is not asked again, neither in the following cycles nor
     * after a notification, whereas a notification of a working peer has this
     * effect.
     */
    @Test
    void failingPeersDoNotPreventSynchronization() throws Exception {
        Device a = start("a", null);
        Device b = start("b", Duration.ofMillis(50));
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
            sendNotification(invalid, b, alice, Map.of(ParticipantId.generate(), 1L));
        }
        assertEquals(1, invalidRequests.get());
    }

    /**
     * Sends notifications to a device. Verifies that it only retrieves operations if
     * the notification contains a clock which is higher than its own, and not for
     * unknown profiles.
     */
    @Test
    void onlyUsefulNotificationsCauseARequest() throws Exception {
        Device a = start("a");
        createContact(a, "1");
        var requests = new AtomicInteger();
        Host peer = startPeer(stream -> {
            requests.incrementAndGet();
            respondEmpty(stream);
        }, notification -> {
        });
        a.network().peerFound(SimulatedPeer.info(peer));
        waitFor("the first request", () -> requests.get() == 1);
        var clocks = a.read(() -> a.profileSyncUnit(alice).receivedClocks());
        sendNotification(peer, a, alice, clocks);
        sendNotification(peer, a, ProfileId.fromPublicKey(
                PrivKey.generate(KeyType.ED25519).publicKey()),
                Map.of(ParticipantId.generate(), 1L));
        Thread.sleep(200);
        assertEquals(1, requests.get());
        sendNotification(peer, a, alice, Map.of(ParticipantId.generate(), 1L));
        waitFor("the second request", () -> requests.get() == 2);
    }

    /**
     * Removes the profile while its operations are being retrieved. Verifies that this
     * is not considered to be a failure of the peer, and that the device keeps
     * working.
     */
    @Test
    void profileCanBeRemovedDuringTransfer() throws Exception {
        Device a = start("a", null);
        Host peer = startPeer(stream -> {
            a.removeProfile(alice);
            respondEmpty(stream);
        }, notification -> {
        });
        createContact(a, "1");
        a.network().peerFound(SimulatedPeer.info(peer));
        var service = a.network().sync;
        assertTrue(service.retrieveAll(a.network().connect(peer.peerId()), () -> false));
        assertNull(a.haltedBy());
        assertEquals(Map.of(), service.receivedClocks());
    }

    /**
     * Receives an operation without merging it, as if the application had been
     * closed in between. Verifies that it is merged when the network is started,
     * without any peer.
     */
    @Test
    void receivedOperationsAreMergedAtStart() throws Exception {
        Device a = startOffline("a");
        Device b = startOffline("b");
        createContact(a, "1");
        b.modify(() -> TestSyncUnits.transfer(a.profileSyncUnit(alice), b.profileSyncUnit(alice), Integer.MAX_VALUE));
        assertEquals(List.of(), contacts(b));
        b.startNetwork(NetworkConfig.loopback());
        waitForContacts(b, "1");
    }

    // ------------------------------------------------------------------
    // Joining
    // ------------------------------------------------------------------

    /** Starts a device without profiles, which knows another one. */
    private Device startEmpty(String name, Device peer) {
        Device device = new Device();
        devices.add(device);
        device.start(tempDir.resolve(name + ".db").toString());
        device.startNetwork(NetworkConfig.loopback().withSyncInterval(NO_CYCLE));
        introduce(device, peer);
        return device;
    }

    private void waitForUnit(Device device) throws InterruptedException {
        waitFor("the unit is available", () -> device.hasProfileSyncUnit(alice));
    }

    /**
     * Imports a profile on a running device which is connected already. Verifies that
     * its unit only becomes available with all contacts, and that both devices
     * receive the changes of the other one afterwards. Then removes the profile from
     * the second device and imports it again. Verifies that it is joined again with a
     * new participant id, and that new contacts of both devices still arrive.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void importedProfileIsJoined() throws Exception {
        Device a = start("a");
        for (String name : List.of("1", "2", "3"))
            createContact(a, name);
        Device b = startEmpty("b", a);
        b.importAccessKey(aliceAccessKey);
        waitForUnit(b);
        assertEquals(List.of("1", "2", "3"), contacts(b));
        createContact(b, "4");
        createContact(a, "5");
        waitForContacts(a, "1", "2", "3", "4", "5");
        waitForContacts(b, "1", "2", "3", "4", "5");

        ParticipantId previous = b.profileSyncUnit(alice).participantId;
        b.removeProfile(alice);
        b.importAccessKey(aliceAccessKey);
        waitForUnit(b);
        assertNotEquals(previous, b.profileSyncUnit(alice).participantId);
        assertEquals(contacts(a), contacts(b));
        createContact(b, "6");
        waitForContacts(a, "1", "2", "3", "4", "5", "6");
        createContact(a, "7");
        waitForContacts(b, "1", "2", "3", "4", "5", "6", "7");
    }

    /**
     * Imports a profile without any operations on a device which is connected to another
     * one and idle. Verifies that its unit becomes available. As there are no
     * changes and no further cycles, only the import can have started this.
     */
    @Test
    void importStartsJoining() throws Exception {
        Device a = start("a");
        Device b = startEmpty("b", a);
        waitFor("the devices are connected", () -> !b.network().connections().isEmpty());
        Thread.sleep(300); // the first request has been completed
        b.importAccessKey(aliceAccessKey);
        waitForUnit(b);
        assertEquals(List.of(), contacts(b));
    }

    /**
     * A device starts joining using another one which is joining itself, and thus
     * cannot supply the unit. Verifies that it neither becomes available nor is
     * supplied by the first one, and that both join once a complete device is known.
     * This device also has a message, which is delivered by one of the joined devices.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void joiningDevicesWaitForACompleteOne() throws Exception {
        Device a = startOffline("a");
        createContact(a, "1");
        Device b = new Device();
        devices.add(b);
        b.start(tempDir.resolve("b.db").toString());
        b.importAccessKey(aliceAccessKey);
        b.startNetwork(NetworkConfig.loopback().withSyncInterval(NO_CYCLE));
        assertEquals(Map.of(), b.network().sync.receivedClocks());
        Device c = startEmpty("c", b);
        c.importAccessKey(aliceAccessKey);
        assertEquals(SyncResult.Status.UNIT_UNAVAILABLE, c.network().sync
                .retrieve(c.network().connect(b.network().self().getPeerId()), ProfileSyncUnit.syncUnitId(alice))
                .status());
        assertFalse(c.hasProfileSyncUnit(alice));

        // bob is hosted by c only, and a does not know c
        ProfileId bob = c.createProfile("Bob");
        TestMessages.send(a, alice, bob, "hello");
        a.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        introduce(b, a);
        waitForUnit(b);
        waitForContacts(b, "1");
        waitForUnit(c);
        waitForContacts(c, "1");
        waitFor("the message is delivered",
                () -> c.read(() -> c.profileSyncUnit(bob).messages.inbox(null, 10).size()) == 1);
    }

    /**
     * A device has received a snapshot from another one, which cannot be reached
     * anymore, while a third one is available. Verifies that the lost device and the
     * alternative are reported, that joining does not continue with the third device,
     * and that it is completed once the lost one returns.
     */
    @Test
    void joiningWaitsForSupplier() throws Exception {
        Device a = start("a");
        createContact(a, "1");
        Device b = start("b");
        Device c = startOffline("c", false);
        var supplier = JoinSupplierProto.newBuilder().setDeviceName("laptop")
                .setPeerId(ByteString.copyFrom(a.network().self().getPeerId().getBytes())).build();
        a.modify(() -> a.profileSyncUnit(alice).addParticipant(c.findAnyProfileSyncUnit(alice).participantId, "c",
                alice, 1));
        assertTrue(c.modify(() -> a.read(() -> TestSyncUnits.transferSnapshot(a.profileSyncUnit(alice),
                c.findAnyProfileSyncUnit(alice), supplier))));
        c.startNetwork(NetworkConfig.loopback().withSyncInterval(NO_CYCLE));
        assertEquals(new SyncStatus.LostSupplier("laptop", false), c.network().syncCtrl.status(alice).lostSupplier());
        introduce(c, b);
        waitFor("the alternative is reported", () -> new SyncStatus.LostSupplier("laptop", true)
                .equals(c.network().syncCtrl.status(alice).lostSupplier()));
        Thread.sleep(200);
        assertFalse(c.hasProfileSyncUnit(alice));

        introduce(c, a);
        waitForUnit(c);
        assertEquals(null, c.network().syncCtrl.status(alice).lostSupplier());
        assertEquals(List.of("1"), contacts(c));
    }

    /**
     * The whole synchronization including discovery: two devices find each other
     * using mDNS on the loopback interface. Verifies that contacts created before
     * and afterwards arrive.
     */
    @Test
    @Tag("integration")
    void discoveredDevicesAreSynchronized() throws Exception {
        TestDevices.assumeMulticastAvailable();
        var config = new NetworkConfig("/ip4/127.0.0.1/tcp/0", true, InetAddress.getByName("127.0.0.1"), NO_CYCLE);
        Device a = startOffline("a");
        Device b = startOffline("b");
        createContact(a, "1");
        a.startNetwork(config);
        b.startNetwork(config);
        waitForContacts(b, "1");
        createContact(b, "2");
        waitForContacts(a, "1", "2");
    }

    // ------------------------------------------------------------------
    // Acknowledgments
    // ------------------------------------------------------------------

    private long highestClock(Device device) {
        return device.read(() -> device.profileSyncUnit(alice).receivedClocks().values().stream().mapToLong(c -> c)
                .max()
                .getAsLong());
    }

    private int operationCount(Device device) {
        return device.read(() -> TestSyncUnits.operations(device.profileSyncUnit(alice)).size());
    }

    /**
     * Two devices acknowledge the operations of each other after a short delay, and
     * both create contacts. Verifies that each device acknowledges the last change of
     * the other one, that both remove the operations from their logs, that many
     * changes are combined, and that no further operations are authored once the
     * devices are up to date.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void operationsAreAcknowledgedAndRemoved() throws Exception {
        Device a = startOffline("a");
        Device b = startOffline("b");
        // not before b has joined, as it needs the operations a would remove
        for (Device device : devices)
            device.startNetwork(NetworkConfig.loopback().withSyncInterval(NO_CYCLE)
                    .withLogMaintenanceDelay(Duration.ofMillis(500)));
        ParticipantId participantA = a.profileSyncUnit(alice).participantId;
        ParticipantId participantB = b.profileSyncUnit(alice).participantId;
        introduce(b, a);
        for (int i = 0; i < 50; i++)
            createContact(a, "" + i);
        createContact(b, "b");
        long lastChange = a.read(() -> a.profileSyncUnit(alice).receivedClock(participantA));

        for (Device device : devices) {
            waitFor("the acknowledgments arrive", () -> device.read(() -> {
                var active = device.profileSyncUnit(alice).participantStore;
                return active.acknowledged(participantB, participantA) >= lastChange
                        && active.acknowledged(participantA, participantB) > 0;
            }));
            // only the latest acknowledgments remain
            waitFor("the operations are removed", () -> operationCount(device) < 10);
        }
        Thread.sleep(2000);
        long clock = highestClock(a);
        assertEquals(clock, highestClock(b));
        // Each operation increases the clock by one, unless authored concurrently.
        // There
        // are two devices added and 51 contacts.
        assertTrue(clock <= 53 + 9, "clock " + clock);
        Thread.sleep(1500);
        assertEquals(clock, highestClock(a));
        assertEquals(51, contacts(a).size());
        assertEquals(contacts(a), contacts(b));
    }

    // ------------------------------------------------------------------
    // Status
    // ------------------------------------------------------------------

    /**
     * A device knows a peer which sends invalid data, one which rejects the request
     * and another device. Verifies the number of devices and the problem reported for
     * each of them, that a peer known to not host the profile is not counted, and that
     * synchronizing on request also uses the invalid peer again, which works this
     * time.
     */
    @Test
    void statusIsReported() throws Exception {
        Device a = start("a");
        var status = a.network().syncCtrl.status(alice);
        assertEquals(new SyncStatus(0, null, null, null, null, false), status);

        var valid = new AtomicBoolean();
        Host invalid = startPeer(stream -> {
            if (valid.get())
                respondEmpty(stream);
            else
                MessageFraming.write(stream.getOut(),
                        SyncResponseProto.newBuilder().setEnd(SyncEndProto.getDefaultInstance()).build());
        }, notification -> {
        });
        a.network().peerFound(SimulatedPeer.info(invalid));
        waitFor("the problem is reported", () -> problem(a).endsWith("It sent invalid data"));
        assertTrue(problem(a).contains(invalid.peerId().toBase58()));
        assertEquals(1, a.network().syncCtrl.status(alice).devices());
        assertNull(a.network().syncCtrl.status(alice).lastCompleted());

        valid.set(true);
        assertEquals(1, a.network().syncCtrl.syncNow());
        waitFor("the retry succeeded", () -> a.network().syncCtrl.status(alice).lastCompleted() != null);
        waitFor("the problem is gone", () -> problem(a).isEmpty());

        Host joining = startPeer(stream -> MessageFraming.write(stream.getOut(), SyncResponseProto.newBuilder()
                .setRejected(SyncRejectionProto.SYNC_UNIT_UNAVAILABLE).build()), notification -> {
                });
        a.network().peerFound(SimulatedPeer.info(joining));
        waitFor("the rejection is reported", () -> problem(a).contains("not available there"));
        assertEquals(2, a.network().syncCtrl.status(alice).devices());

        Device other = new Device();
        devices.add(other);
        other.start(tempDir.resolve("other.db").toString());
        other.startNetwork(NetworkConfig.loopback().withSyncInterval(NO_CYCLE));
        introduce(a, other);
        waitFor("the device is connected", () -> !other.network().connections().isEmpty());
        assertEquals(2, a.network().syncCtrl.status(alice).devices());
    }

    private String problem(Device device) {
        String problem = device.network().syncCtrl.status(alice).problem();
        return problem == null ? "" : problem;
    }

    /**
     * The only known peer cannot be reached. Verifies that this is reported,
     * although it is not known whether it hosts the profile.
     */
    @Test
    void unreachablePeerIsReported() throws Exception {
        Device a = start("a");
        Host stopped = startPeer(SyncAppCtrlTest::respondEmpty, notification -> {
        });
        var info = SimulatedPeer.info(stopped);
        hosts.remove(stopped);
        stopped.stop().get(10, TimeUnit.SECONDS);
        a.network().peerFound(info);
        waitFor("the problem is reported", () -> problem(a).contains(info.getPeerId().toBase58()));
        assertEquals(0, a.network().syncCtrl.status(alice).devices());
    }

    /**
     * Starts a peer at an address at which it could not be reached several times before. There is
     * no event, such as a new announcement. Verifies that the problem is still the same one before,
     * and that the peer is then used nevertheless and the problem disappears.
     */
    @Test
    void unreachablePeerIsTriedAgain() throws Exception {
        Device a = startOffline("a");
        Device b = startOffline("b");
        createContact(b, "1");
        int port;
        try (var socket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        b.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        var peer = b.network().self().getPeerId();
        b.stopNetwork();
        a.startNetwork(NetworkConfig.loopback().withSyncInterval(Duration.ofMillis(200)));
        a.network().peerFound(new PeerInfo(peer, List.of(new Multiaddr("/ip4/127.0.0.1/tcp/" + port))));
        waitFor("the problem is reported", () -> a.network().syncCtrl.peerStatus().get(peer).problem() != null);
        var since = a.network().syncCtrl.peerStatus().get(peer).problem().since();
        // several attempts
        Thread.sleep(700);
        assertEquals(since, a.network().syncCtrl.peerStatus().get(peer).problem().since());
        assertEquals(List.of(), contacts(a));
        b.startNetwork(new NetworkConfig("/ip4/127.0.0.1/tcp/" + port, false, null, null));
        waitForContacts(a, "1");
        waitFor("there is no problem", () -> a.network().syncCtrl.peerStatus().get(peer).problem() == null);
    }

    /**
     * Connects two devices by a proxy, which then stops forwarding without closing the connection,
     * as if the other device had lost the Wi-Fi. The other device is then found at another address.
     * Verifies that the old connection is closed, and changes arrive using a new one.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void deadConnectionIsNotUsedAfterComingBack() throws Exception {
        Device a = start("a");
        Device b = startOffline("b");
        b.startNetwork(NetworkConfig.loopback().withSyncInterval(null));
        var info = b.network().self();
        try (var proxy = new FreezingProxy(
                info.getAddresses().get(0).getFirstComponent(Protocol.TCP).getIntValue())) {
            a.network().peerFound(new PeerInfo(info.getPeerId(),
                    List.of(new Multiaddr("/ip4/127.0.0.1/tcp/" + proxy.port()))));
            waitFor("the connection", () -> a.network().syncCtrl.status(alice).lastCompleted() != null);
            createContact(b, "1");
            proxy.freeze();
            var connection = a.network().connections().get(0);
            assertFalse(connection.muxerSession().isResponsive(Duration.ofMillis(200)));
            assertFalse(connection.muxerSession().isClosed());
            a.network().peerFound(info);
            waitForContacts(a, "1");
            assertTrue(connection.muxerSession().isClosed());
        }
    }

    /** Forwards the data of all connections until it is frozen. */
    private static final class FreezingProxy implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private volatile boolean frozen;

        FreezingProxy(int targetPort) throws IOException {
            AppThreads.start("proxy", () -> {
                try {
                    while (true) {
                        var incoming = server.accept();
                        var outgoing = new Socket("127.0.0.1", targetPort);
                        sockets.addAll(List.of(incoming, outgoing));
                        AppThreads.start("proxy", () -> forward(incoming, outgoing));
                        AppThreads.start("proxy", () -> forward(outgoing, incoming));
                    }
                } catch (IOException e) {
                    // closed
                }
            });
        }

        private void forward(Socket from, Socket to) {
            try {
                var buffer = new byte[8192];
                int count;
                while ((count = from.getInputStream().read(buffer)) > 0) {
                    if (!frozen)
                        to.getOutputStream().write(buffer, 0, count);
                }
            } catch (IOException e) {
                // closed
            }
        }

        int port() {
            return server.getLocalPort();
        }

        void freeze() {
            frozen = true;
        }

        @Override
        public void close() throws IOException {
            server.close();
            for (Socket socket : sockets)
                socket.close();
        }
    }

    /**
     * Retrieves several MiB from a device whose connection is closed each time when the first
     * data has been written. Verifies that the progress of the transfer is reported
     * until then, and not anymore after it has failed.
     */
    @Test
    void progressIsReported() throws Exception {
        Device a = start("a", null);
        Device b = start("b");
        a.drafts.create(alice, alice, "x".repeat(5_000_000));
        var reported = new AtomicReference<SyncStatus.Transfer>();
        TestDevices.failCommits(b, () -> {
            var network = b.network();
            var transfer = network == null ? null : network.syncCtrl.status(alice).transfer();
            if (transfer != null) {
                reported.compareAndSet(null, transfer);
                // also after connecting again
                network.connections().forEach(Connection::close);
            }
            return false;
        });
        introduce(b, a);
        waitFor("the progress is reported", () -> reported.get() != null);
        assertEquals(0, reported.get().operations());
        assertTrue(reported.get().bytes() >= 1024 * 1024);
        waitFor("the failure is reported", () -> !problem(b).isEmpty());
        assertNull(b.network().syncCtrl.status(alice).transfer());
    }
}
