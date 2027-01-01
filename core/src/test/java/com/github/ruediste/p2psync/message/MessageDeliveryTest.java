package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.MessageFraming;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.Host;
import com.github.ruediste.p2psync.libp2p.core.P2PStream;
import com.github.ruediste.p2psync.libp2p.core.PeerInfo;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.host.HostBuilder;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolBinding;
import com.github.ruediste.p2psync.libp2p.multistream.ProtocolDescriptor;
import com.github.ruediste.p2psync.message.ConversationMessage.State;
import com.github.ruediste.p2psync.message.Message.Attachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.Message.UnreadableAttachment;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.profile.ProfileProofs;
import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;
import com.github.ruediste.p2psync.proto.Message.DeliveryResponseProto;
import com.github.ruediste.p2psync.proto.Message.MessageAttachmentProto;
import com.github.ruediste.p2psync.proto.Message.MessageChunkProto;
import com.github.ruediste.p2psync.proto.Message.MessageOfferProto;
import com.github.ruediste.p2psync.proto.Message.MessagePositionProto;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofRequestProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileProofResponseProto;
import com.github.ruediste.p2psync.sync.DataPart;
import com.google.protobuf.ByteString;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/**
 * Verifies the delivery of messages between devices over loopback TCP
 * connections. The devices are introduced to each other directly instead of by
 * mDNS discovery, so the tests are fast and do not depend on multicast.
 */
public class MessageDeliveryTest {
    private static final long TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(10);

    @TempDir
    Path tempDir;

    private final List<Device> devices = new ArrayList<>();
    private final List<Host> hosts = new ArrayList<>();

    @AfterEach
    void tearDown() throws Exception {
        for (Device device : devices)
            device.close();
        for (Host host : hosts)
            host.stop().get(10, TimeUnit.SECONDS);
    }

    private Device start(String name) {
        Device device = new Device();
        device.start(tempDir.resolve(name).toString());
        devices.add(device);
        device.startNetwork(NetworkConfig.loopback());
        return device;
    }

    /** Makes a device known to another one, as discovery would do. */
    private static void introduce(Device device, Device peer) {
        device.network().peerFound(peer.network().self());
    }

    private static void waitFor(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TIMEOUT_NANOS;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout: " + description);
            Thread.sleep(5);
        }
    }

    private static List<String> inbox(Device device, ProfileId profile) {
        return device.read(() -> device.profileSyncUnit(profile).messages.inbox(null, 1000).stream()
                .map(m -> m.message().textPreview()).toList());
    }

    private static int outboxSize(Device device, ProfileId profile) {
        return device.read(() -> TestMessages.outbox(device.profileSyncUnit(profile).messages, null, 1000).size());
    }

    private static int sentSize(Device device, ProfileId profile) {
        return device.read(() -> TestMessages.sent(device.profileSyncUnit(profile).messages, null, 1000).size());
    }

    /**
     * Sends messages in both directions, including one with a text and files which
     * require many chunks. Verifies that all arrive with identical content and are
     * moved to the sent messages. Only one of the devices knows the other one, so the
     * answer has to use the existing connection.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void messagesAreDeliveredInBothDirections() throws Exception {
        Device a = start("a.db");
        Device b = start("b.db");
        ProfileId alice = a.createProfile("Alice");
        ProfileId bob = b.createProfile("Bob");
        byte[] content = random(5_000_000);
        Path large = Files.write(tempDir.resolve("large"), content);
        Path empty = Files.createFile(tempDir.resolve("empty"));
        String text = "x".repeat(1_500_000);
        TestMessages.send(a, alice, bob, text, List.of(large, empty), TestMessages.invite("join"));
        TestMessages.send(a, alice, bob, "second");
        introduce(a, b);
        waitFor("messages delivered", () -> outboxSize(a, alice) == 0);
        assertEquals(2, sentSize(a, alice));
        Message received = b.read(() -> b.profileSyncUnit(bob).messages.inbox(null, 1000)).get(1).message();
        assertEquals(TestMessages.invite("join"), received.attachments().get(2));
        assertArrayEquals(text.getBytes(StandardCharsets.UTF_8), content(b, bob, received.key(), 1));
        assertArrayEquals(content, content(b, bob, received.key(), 2));
        assertEquals(0, content(b, bob, received.key(), 3).length);

        TestMessages.send(b, bob, alice, "answer");
        waitFor("answer delivered", () -> outboxSize(b, bob) == 0);
        assertEquals(List.of("answer"), inbox(a, alice));
    }

    /**
     * Sends a draft with an attachment of a kind which does not exist yet, which has two
     * data parts, and a file. Verifies that the message is delivered with the content of all
     * of them, that the recipient sees which attachment requires an update, and that a copy
     * of the message as a draft can be sent too.
     */
    @Test
    void unknownAttachmentsAreDelivered() throws Exception {
        Device a = start("a.db");
        Device b = start("b.db");
        ProfileId alice = a.createProfile("Alice");
        ProfileId bob = b.createProfile("Bob");
        byte[] first = random(20_000);
        byte[] second = random(10);
        byte[] file = random(30);
        var unknown = MessageAttachmentProto.newBuilder().setKindValue(99).setVersion(3)
                .setContent(ByteString.copyFrom(new byte[] { -1, 1 })).addParts(DataPart.of(first).toProto())
                .addParts(DataPart.of(second).toProto()).build();
        FullGuid draftId = a.drafts.create(alice, bob, "text");
        a.modify(() -> {
            MessageStore store = a.profileSyncUnit(alice).messages;
            var partial = store.partialMessages.nextKey();
            store.partialMessages.write(partial, 1, 0, first, 0);
            store.partialMessages.write(partial, 2, 0, second, 0);
            store.drafts.record(DraftOperations.addAttachment(draftId, store.drafts.nextId(),
                    Attachment.fromProto(unknown, 2)), partial);
        });
        a.drafts.addFile(alice, draftId, Files.write(tempDir.resolve("file"), file));
        Message sent = TestMessages.send(a, alice, draftId);
        FullGuid copy = a.modify(() -> a.profileSyncUnit(alice).messages.copyToDraft(sent.key()));
        TestMessages.send(a, alice, copy);
        introduce(a, b);
        waitFor("messages delivered", () -> outboxSize(a, alice) == 0);

        var received = b.read(() -> b.profileSyncUnit(bob).messages.inbox(null, 1000));
        assertEquals(2, received.size());
        for (var message : received) {
            var attachments = message.message().attachments();
            var attachment = assertInstanceOf(UnreadableAttachment.class, attachments.get(0));
            assertEquals(unknown, attachment.proto());
            assertTrue(attachment.outdated());
            assertEquals(4, assertInstanceOf(FileAttachment.class, attachments.get(1)).part());
            assertArrayEquals(first, content(b, bob, message.message().key(), 2));
            assertArrayEquals(second, content(b, bob, message.message().key(), 3));
            assertArrayEquals(file, content(b, bob, message.message().key(), 4));
        }
        a.read(() -> {
            assertEquals(List.of(), TestMessages.drafts(a.profileSyncUnit(alice).messages));
            return null;
        });
    }

    private static byte[] random(int length) {
        byte[] result = new byte[length];
        new Random(length).nextBytes(result);
        return result;
    }

    private static byte[] content(Device device, ProfileId profile, MessageKey key, int part) {
        return device.read(() -> device.profileSyncUnit(profile).messages.readContent(MessageBox.INBOX, key, part, 0,
                Integer.MAX_VALUE));
    }

    /**
     * Sends a message while the recipient cannot be reached, restarts the sending
     * device, and then starts the device of the recipient. Verifies that the message is
     * pending with an error first and delivered once the recipient is available.
     */
    @Test
    void messageIsDeliveredOnceRecipientIsAvailable() throws Exception {
        Device b = start("b.db");
        ProfileId bob = b.createProfile("Bob");
        b.close();

        Device a = start("a.db");
        ProfileId alice = a.createProfile("Alice");
        Message message = TestMessages.send(a, alice, bob, "hello");
        waitFor("delivery attempted", () -> a.messageDelivery().status(message) != null);
        assertNotNull(a.messageDelivery().status(message).lastError());
        assertEquals(1, outboxSize(a, alice));
        a.close();

        Device a2 = start("a.db");
        Device b2 = start("b.db");
        introduce(a2, b2);
        waitFor("message delivered", () -> outboxSize(a2, alice) == 0);
        assertEquals(List.of("hello"), inbox(b2, bob));
    }

    /**
     * Imports the recipient into a device, whose PROFILE sync unit is not available
     * there. Verifies that the device proves to host the recipient, but rejects the
     * message, so it stays pending.
     */
    @Test
    void deviceWithUnavailableUnitDoesNotReceiveMessages() throws Exception {
        Device a = start("a.db");
        Device b = start("b.db");
        ProfileId alice = a.createProfile("Alice");
        ProfileId bob = b.importAccessKey(DeviceProfileConfigs.serialize(DeviceProfileConfigs.generate("Bob")));
        introduce(a, b);
        assertEquals(Set.of(bob), a.network().profileProofs.hostedProfiles(connect(a, b), Set.of(bob)));
        Message message = TestMessages.send(a, alice, bob, "hello");
        waitFor("delivery attempted", () -> a.messageDelivery().status(message) != null);
        assertEquals("The data of the recipient is not available on the device yet",
                a.messageDelivery().status(message).lastError());
        assertEquals(1, outboxSize(a, alice));
    }

    /**
     * Sends messages to two profiles of a device, which fails to receive the first one
     * because the inbox of the recipient is damaged. Verifies that the second one
     * is delivered nevertheless, and that the status of the first one shows that
     * the transfer failed.
     */
    @Test
    void failingMessageDoesNotAffectOthers() throws Exception {
        Device a = start("a.db");
        Device b = start("b.db");
        ProfileId alice = a.createProfile("Alice");
        ProfileId bob = b.createProfile("Bob");
        ProfileId carol = b.createProfile("Carol");
        b.read(() -> b.profileSyncUnit(bob).messages.inboxIndex.rootOffset = Long.MAX_VALUE);
        Message failing = TestMessages.send(a, alice, bob, "to bob");
        Message other = TestMessages.send(a, alice, carol, "to carol");
        introduce(a, b);
        waitFor("message delivered", () -> a.read(() -> !a.profileSyncUnit(alice).messages.isPending(other.key())));
        assertEquals(List.of("to carol"), inbox(b, carol));
        waitFor("failure reported", () -> {
            var status = a.messageDelivery().status(failing);
            return status != null && status.lastError() != null
                    && status.lastError().startsWith("The transfer failed");
        });
        assertEquals(1, outboxSize(a, alice));
    }

    private static void block(Device device, ProfileId owner, ProfileId person, boolean informSender) {
        device.modify(() -> device.profileSyncUnit(owner).blocked.block(person, "Somebody", informSender));
    }

    private static void unblock(Device device, ProfileId owner, ProfileId person) {
        device.modify(() -> device.profileSyncUnit(owner).blocked.unblock(person));
    }

    private static State state(Device device, Message message) {
        return device.read(() -> device.profileSyncUnit(message.sender()).messages.outgoingState(message.key()));
    }

    private static Set<MessageKey> partialMessages(Device device, ProfileId profile) {
        var result = new HashSet<MessageKey>();
        device.read(() -> {
            device.profileSyncUnit(profile).messages.partialMessages.messages.forEach(result::add);
            return null;
        });
        return result;
    }

    /**
     * Writes a message, and is blocked before it can be delivered, by a person who wants them
     * to know. Verifies that the sender sees that it was not delivered and is notified once,
     * that others can still send messages, and that the message does not arrive after
     * unblocking. A copy which is sent again then arrives, including the file and the
     * invitation, and leaves a draft for the same person untouched.
     */
    @Test
    void informedSenderSeesThatMessageWasNotDelivered() throws Exception {
        Device a = start("a.db");
        Device b = start("b.db");
        ProfileId alice = a.createProfile("Alice");
        ProfileId carol = a.createProfile("Carol");
        ProfileId bob = b.createProfile("Bob");
        var notified = new CopyOnWriteArrayList<MessageKey>();
        a.messages.messageRejected.addListener(rejected -> notified.add(rejected.key()));
        byte[] content = random(200_000);
        Path file = Files.write(tempDir.resolve("file"), content);
        Message message = TestMessages.send(a, alice, bob, "hello", List.of(file), TestMessages.invite("join"));
        TestMessages.send(a, carol, bob, "from carol");
        block(b, bob, alice, true);
        introduce(a, b);
        waitFor("message of the other sender delivered", () -> outboxSize(a, carol) == 0);
        waitFor("message rejected", () -> state(a, message) == State.NOT_DELIVERED);
        waitFor("notified", () -> !notified.isEmpty());
        assertEquals(List.of("from carol"), inbox(b, bob));
        assertEquals(Set.of(), partialMessages(b, bob));
        assertEquals(0, outboxSize(a, alice));

        unblock(b, bob, alice);
        a.messageDelivery().peerAvailable();
        FullGuid draft = a.drafts.create(alice, bob, "being written");
        var again = assertInstanceOf(SendResult.Sent.class, a.messages.sendAgain(message.key())).message();
        waitFor("copy delivered", () -> state(a, again) == State.DELIVERED);
        assertEquals(List.of("hello", "from carol"), inbox(b, bob));
        assertArrayEquals(content, content(b, bob, again.key(), 2));
        assertEquals(List.of(TestMessages.invite("join")), again.attachments().subList(1, 2));
        assertEquals(State.NOT_DELIVERED, state(a, message));
        assertEquals(List.of(message.key()), notified);
        assertEquals("being written", a.drafts.text(alice, draft));
        assertEquals(1, a.read(() -> TestMessages.drafts(a.profileSyncUnit(alice).messages)).size());
    }

    /**
     * Sends a message with a file to a person who has blocked the sender without informing
     * them. Verifies that it looks delivered, but is not in the inbox, also after unblocking,
     * and that nothing remains of it. Then changes the choice while another sender is blocked,
     * and verifies that it applies to the next message only.
     */
    @Test
    void messageLooksDeliveredIfSenderIsNotInformed() throws Exception {
        Device a = start("a.db");
        Device b = start("b.db");
        ProfileId alice = a.createProfile("Alice");
        ProfileId bob = b.createProfile("Bob");
        block(b, bob, alice, false);
        introduce(a, b);
        Path file = Files.write(tempDir.resolve("file"), random(200_000));
        Message first = TestMessages.send(a, alice, bob, "first", List.of(file));
        waitFor("looks delivered", () -> state(a, first) == State.DELIVERED);
        assertEquals(List.of(), inbox(b, bob));
        assertEquals(Set.of(), partialMessages(b, bob));
        assertEquals(List.of(), b.read(() -> b.profileSyncUnit(bob).messages.conversations(null, 10)));

        b.modify(() -> b.profileSyncUnit(bob).blocked.setInformSender(alice, true));
        Message second = TestMessages.send(a, alice, bob, "second");
        waitFor("informed", () -> state(a, second) == State.NOT_DELIVERED);
        assertEquals(State.DELIVERED, state(a, first));

        b.modify(() -> b.profileSyncUnit(bob).blocked.setInformSender(alice, false));
        Message third = TestMessages.send(a, alice, bob, "third");
        waitFor("looks delivered again", () -> state(a, third) == State.DELIVERED);

        unblock(b, bob, alice);
        Message last = TestMessages.send(a, alice, bob, "last");
        waitFor("delivered", () -> state(a, last) == State.DELIVERED);
        assertEquals(List.of("last"), inbox(b, bob));
    }

    /**
     * Blocks a profile of the same device, whose messages are delivered without the
     * network. Verifies the same behavior for both choices: a message looks delivered, or is
     * shown as not delivered together with a notification. Neither arrives after unblocking,
     * and a message received before remains.
     */
    @Test
    void blockingOnTheSameDevice() {
        Device a = start("a.db");
        ProfileId alice = a.createProfile("Alice");
        ProfileId bob = a.createProfile("Bob");
        var notified = new CopyOnWriteArrayList<MessageKey>();
        a.messages.messageRejected.addListener(rejected -> notified.add(rejected.key()));
        TestMessages.send(a, alice, bob, "before");
        block(a, bob, alice, false);
        Message silent = TestMessages.send(a, alice, bob, "silent");
        assertEquals(State.DELIVERED, state(a, silent));
        a.modify(() -> a.profileSyncUnit(bob).blocked.setInformSender(alice, true));
        Message informed = TestMessages.send(a, alice, bob, "informed");
        assertEquals(State.NOT_DELIVERED, state(a, informed));
        assertEquals(List.of(informed.key()), notified);
        TestMessages.send(a, bob, alice, "answer");
        assertEquals(List.of("answer"), inbox(a, alice));
        assertEquals(List.of("before"), inbox(a, bob));
        assertEquals(Set.of(), partialMessages(a, bob));

        unblock(a, bob, alice);
        TestMessages.send(a, alice, bob, "after");
        assertEquals(List.of("after", "before"), inbox(a, bob));
    }

    /**
     * Interrupts the transfer of a message, and then blocks the sender. Verifies that the
     * data received so far is removed. Afterwards, offers a message whose signature is not
     * valid: the answer must not show that the sender is blocked, as anybody can send it. The
     * real message is rejected as soon as its object has been received, and offering it again
     * results in the same rejection, also after unblocking.
     */
    @Test
    void onlyTheSenderLearnsAboutBlocking() throws Exception {
        Device b = start("b.db");
        ProfileId bob = b.createProfile("Bob");
        Host client = startHost(new RawProtocol(MessageProtocol.PROTOCOL));
        Connection connection = connect(client, b.network().self());
        byte[] file = random(2_000_000);
        SignedMessage message = message(bob, "text", file);
        ProfileId sender = message.message().sender();
        try (var transfer = new Transfer(client, connection, message.object())) {
            transfer.send(0, message.part(0));
            transfer.send(1, message.part(1));
            transfer.send(2, file, 0, 1_300_000);
        }
        waitFor("received data saved", () -> {
            // blocking does not remove the data of a message being received at the moment
            var partial = b.profileSyncUnit(bob).messages.partialMessages;
            var state = b.read(() -> partial.state(message.key()));
            return state != null && state.getOffset() == 1_300_000 && !partial.receptions.isActive(message.key());
        });
        block(b, bob, sender, true);
        assertEquals(Set.of(), partialMessages(b, bob));

        var forged = message.object().toBuilder().setSignature(message(bob, "other").object().getSignature()).build();
        // the device answers after the message object, without waiting for the other parts
        try (var transfer = new Transfer(client, connection, message.object())) {
            transfer.send(0, forged.toByteArray());
            assertEquals(rejected(DeliveryRejectionProto.INVALID), transfer.read());
        }
        DeliveryResponseProto response;
        try (var transfer = new Transfer(client, connection, message.object())) {
            transfer.send(0, message.part(0));
            response = transfer.read();
        }
        assertTrue(MessageRejection.verify(response.getFinallyRejected()).concerns(message.message()));
        unblock(b, bob, sender);
        try (var transfer = new Transfer(client, connection, message.object())) {
            assertEquals(response, transfer.response);
        }
        assertEquals(List.of(), inbox(b, bob));
    }

    private static Connection connect(Device device, Device peer) {
        return device.network().connect(peer.network().self().getPeerId());
    }

    /**
     * Challenges a device for a hosted and an unknown profile. Verifies that only the
     * hosted one is proven, that a message to a profile which was not proven is not
     * sent, and that proofs do not carry over to a new connection.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void deliveryRequiresProofOnTheSameConnection() {
        Device a = start("a.db");
        Device b = start("b.db");
        ProfileId bob = b.createProfile("Bob");
        introduce(a, b);
        var protocol = a.network().messageProtocol;
        var proofs = a.network().profileProofs;
        Connection first = connect(a, b);
        Message message = message(bob, "hello").message();

        assertThrows(IllegalStateException.class, () -> protocol.deliver(first, message));
        assertEquals(Set.of(bob), proofs.hostedProfiles(first, Set.of(bob, message.sender())));

        first.close();
        Connection second = connect(a, b);
        assertThrows(IllegalStateException.class, () -> protocol.deliver(second, message));
        assertEquals(List.of(), inbox(b, bob));
    }

    /**
     * Two devices connect to each other at the same time, and one of them imports a profile
     * afterwards. Verifies that the profile can be used on both connections once it has been
     * proven on one of them, instead of after some minutes.
     */
    @Test
    void profileIsImportedWhileThereAreTwoConnections() throws Exception {
        // the devices must not ask each other in the background
        var config = NetworkConfig.loopback().withSyncInterval(null);
        Device a = start("a.db");
        Device b = start("b.db");
        for (Device device : List.of(a, b)) {
            device.stopNetwork();
            device.startNetwork(config);
        }
        introduce(a, b);
        introduce(b, a);
        for (int i = 0; a.network().connections().size() < 2; i++) {
            assertTrue(i < 100, "always the same connection");
            a.network().connections().forEach(Connection::close);
            waitFor("closed", () -> a.network().connections().isEmpty() && b.network().connections().isEmpty());
            var other = CompletableFuture.runAsync(() -> connect(b, a));
            connect(a, b);
            other.get(10, TimeUnit.SECONDS);
            waitFor("connected", () -> a.network().connections().size() == b.network().connections().size());
        }
        ProfileId alice = a.createProfile("Alice");
        var proofs = a.network().profileProofs;
        var connections = a.network().connections();
        for (Connection connection : connections)
            assertEquals(Set.of(), proofs.hostedProfiles(connection, Set.of(alice)));

        b.importAccessKey(a.exportAccessKey(alice));
        // as for a request of this device
        try (var stream = connections.get(0).muxerSession().createStream(proofs)) {
            assertEquals(Set.of(alice), proofs.proveInitiator(stream, Set.of(alice)));
        }
        assertEquals(Set.of(alice), proofs.hostedProfiles(connections.get(1), Set.of(alice)));
    }

    private static SignedMessage message(ProfileId recipient, String text, byte[]... files) {
        return SignedMessage.create(PrivKey.generate(KeyType.ED25519), 1, recipient, 1, text, files);
    }

    /**
     * Delivers to a device which rejects the message after the first chunk and stops
     * reading. Verifies that the sender stops sending and reports the rejection,
     * instead of waiting for the other device to accept more data.
     */
    @Test
    void rejectionDuringTransferEndsIt() throws Exception {
        PrivKey bobKey = PrivKey.generate(KeyType.ED25519);
        ProfileId bob = ProfileId.fromPublicKey(bobKey.publicKey());
        PrivKey hostKey = PrivKey.generate(KeyType.ED25519);
        Host rejecting = startHost(hostKey, new RawProtocol(ProfileProofProtocol.PROTOCOL) {
            @Override
            public Void initResponder(P2PStream stream, String selectedProtocol) {
                var request = MessageFraming.read(stream.getIn(), ProfileProofRequestProto.parser());
                var verifier = stream.getRemotePeer().get();
                var context = new ProfileProofs.Context(verifier.channelBinding(),
                        DeviceId.fromPublicKey(verifier.publicKey()), DeviceId.fromPublicKey(hostKey.publicKey()),
                        request.getNonce().toByteArray());
                MessageFraming.write(stream.getOut(), ProfileProofResponseProto.newBuilder()
                        .addProofs(ProfileProofs.create(context, bobKey)).build());
                return super.initResponder(stream, selectedProtocol);
            }
        }, new RawProtocol(MessageProtocol.PROTOCOL) {
            @Override
            public Void initResponder(P2PStream stream, String selectedProtocol) {
                MessageFraming.read(stream.getIn(), MessageOfferProto.parser());
                MessageFraming.write(stream.getOut(), DeliveryResponseProto.newBuilder()
                        .setPosition(MessagePositionProto.getDefaultInstance()).build());
                MessageFraming.read(stream.getIn(), MessageChunkProto.parser());
                MessageFraming.write(stream.getOut(), rejected(DeliveryRejectionProto.TOO_LARGE));
                return super.initResponder(stream, selectedProtocol);
            }
        });
        Device a = start("a.db");
        ProfileId alice = a.createProfile("Alice");
        Path file = Files.write(tempDir.resolve("file"), random(3_000_000));
        Message message = TestMessages.send(a, alice, bob, "", List.of(file));
        a.network().peerFound(new PeerInfo(rejecting.peerId(), rejecting.network().listenAddresses()));
        String error = "The device of the recipient considers the message too large";
        waitFor("message rejected", () -> {
            var status = a.messageDelivery().status(message);
            return status != null && status.lastError().equals(error);
        });
        assertEquals(1, outboxSize(a, alice));
    }

    /**
     * Places a device between the sender and the real device of the recipient, which
     * forwards every request. Verifies that the real device answers the forwarded
     * request with a proof, that the sender rejects it, and that the message is not
     * delivered. Finally verifies that the message is delivered
     * directly, so the setup would have worked without the check.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void forwardedChallengeIsRejected() throws Exception {
        Device a = start("a.db");
        Device b = start("b.db");
        ProfileId alice = a.createProfile("Alice");
        ProfileId bob = b.createProfile("Bob");

        var responses = new CopyOnWriteArrayList<ProfileProofResponseProto>();
        PeerInfo target = b.network().self();
        Host[] middle = new Host[1];
        middle[0] = startHost(new RawProtocol(ProfileProofProtocol.PROTOCOL) {
            @Override
            public Void initResponder(P2PStream stream, String selectedProtocol) {
                var request = MessageFraming.read(stream.getIn(), ProfileProofRequestProto.parser());
                try (var forward = middle[0].newStream(
                        List.of(new RawProtocol(ProfileProofProtocol.PROTOCOL)), connect(middle[0], target))) {
                    MessageFraming.write(forward.getOut(), request);
                    var response = MessageFraming.read(forward.getIn(), ProfileProofResponseProto.parser());
                    responses.add(response);
                    MessageFraming.write(stream.getOut(), response);
                }
                stream.close();
                return null;
            }
        });

        Message message = TestMessages.send(a, alice, bob, "secret");
        a.network().peerFound(new PeerInfo(middle[0].peerId(), middle[0].network().listenAddresses()));
        // a is also challenging for alice to synchronize, which b does not host
        waitFor("challenge for bob answered", () -> responses.stream().anyMatch(r -> r.getProofsCount() == 1));
        assertEquals(Set.of(), a.network().profileProofs
                .hostedProfiles(a.network().connect(middle[0].peerId()), Set.of(bob)));
        waitFor("delivery attempt finished", () -> a.messageDelivery().status(message) != null);
        assertEquals(1, outboxSize(a, alice));

        introduce(a, b);
        waitFor("message delivered directly", () -> outboxSize(a, alice) == 0);
        assertEquals(List.of("secret"), inbox(b, bob));
    }

    /**
     * Requests proofs for the same nonce on two connections. Verifies that each
     * proof is valid for its connection, but not for the other one.
     */
    @Test
    void proofCannotBeReplayedOnAnotherConnection() throws Exception {
        Device b = start("b.db");
        ProfileId bob = b.createProfile("Bob");
        Host client = startHost(new RawProtocol(MessageProtocol.PROTOCOL));
        var request = request(32, bob);

        Connection first = connect(client, b.network().self());
        ProfileProofProto firstProof = proof(client, first, request);
        assertEquals(bob, ProfileProofs.verify(context(client, first), firstProof));
        client.network().disconnect(first).get(10, TimeUnit.SECONDS);

        Connection second = connect(client, b.network().self());
        assertEquals(bob, ProfileProofs.verify(context(client, second), proof(client, second, request)));
        assertThrows(IllegalArgumentException.class,
                () -> ProfileProofs.verify(context(client, second), firstProof));
    }

    private static ProfileProofs.Context context(Host client, Connection connection) {
        return new ProfileProofs.Context(connection.secureSession().getChannelBinding(),
                DeviceId.fromPublicKey(client.privKey().publicKey()),
                DeviceId.fromPublicKey(connection.secureSession().getRemotePubKey()), new byte[32]);
    }

    private static ProfileProofRequestProto request(int nonceLength, ProfileId profileId) {
        return ProfileProofRequestProto.newBuilder().setNonce(ByteString.copyFrom(new byte[nonceLength]))
                .addProfileIds(profileId.toProto()).build();
    }

    private static ProfileProofProto proof(Host client, Connection connection, ProfileProofRequestProto request) {
        return exchange(client, connection, ProfileProofProtocol.PROTOCOL, request, ProfileProofResponseProto.parser())
                .getProofs(0);
    }

    private static <T extends MessageLite> T exchange(Host client, Connection connection, String protocol,
            MessageLite request, Parser<T> parser) {
        try (var stream = client.newStream(List.of(new RawProtocol(protocol)), connection)) {
            MessageFraming.write(stream.getOut(), request);
            return MessageFraming.read(stream.getIn(), parser);
        }
    }

    /** A client which transfers messages chunk by chunk. */
    private static final class Transfer implements AutoCloseable {
        final P2PStream stream;
        final DeliveryResponseProto response;

        /** Sends the offer. */
        Transfer(Host client, Connection connection, MessageProto object) {
            stream = client.newStream(List.of(new RawProtocol(MessageProtocol.PROTOCOL)), connection);
            MessageFraming.write(stream.getOut(), MessageOfferProto.newBuilder().setSender(object.getSender())
                    .setMessageId(object.getId()).setRecipient(object.getRecipient()).build());
            response = read();
        }

        DeliveryResponseProto read() {
            return MessageFraming.read(stream.getIn(), DeliveryResponseProto.parser());
        }

        void sendChunk(int part, byte[] data, int from, int to) {
            MessageFraming.write(stream.getOut(), MessageChunkProto.newBuilder().setPart(part)
                    .setData(ByteString.copyFrom(data, from, to - from)).setLastOfPart(to == data.length).build());
        }

        /** Sends a range of a part in chunks. */
        void send(int part, byte[] data, int from, int to) {
            int pos = from;
            do {
                int end = Math.min(to, pos + MessageProtocol.MAX_CHUNK_BYTES);
                sendChunk(part, data, pos, end);
                pos = end;
            } while (pos < to);
        }

        void send(int part, byte[] data) {
            send(part, data, 0, data.length);
        }

        @Override
        public void close() {
            stream.close();
        }
    }

    /**
     * Offers a message and sends it from the start, returning the last response.
     */
    private static DeliveryResponseProto deliver(Host client, Connection connection, MessageProto offer,
            SignedMessage message) {
        try (var transfer = new Transfer(client, connection, offer)) {
            if (!transfer.response.hasPosition())
                return transfer.response;
            assertEquals(MessagePositionProto.getDefaultInstance(), transfer.response.getPosition());
            for (int part = 0; part <= message.parts().size(); part++)
                transfer.send(part, message.part(part));
            return transfer.read();
        }
    }

    private static DeliveryResponseProto rejected(DeliveryRejectionProto reason) {
        return DeliveryResponseProto.newBuilder().setRejected(reason).build();
    }

    /**
     * Sends messages which must not be accepted, without asking for a proof first.
     * Verifies that each is rejected with the matching reason, and that a valid
     * message is received afterwards, starting from the beginning even though its
     * first transfer had an invalid signature. Offering it again results in the
     * same receipt without a transfer.
     */
    @Test
    void invalidMessagesAreRejected() throws Exception {
        Device b = start("b.db");
        ProfileId bob = b.createProfile("Bob");
        ProfileId imported = b.importAccessKey(DeviceProfileConfigs.serialize(
                DeviceProfileConfigs.generate("Imported")));
        Host client = startHost(new RawProtocol(MessageProtocol.PROTOCOL));
        Connection connection = connect(client, b.network().self());
        SignedMessage valid = message(bob, "valid", new byte[10]);

        var unknown = message(valid.message().sender(), "unknown recipient");
        assertEquals(rejected(DeliveryRejectionProto.NOT_HOSTED),
                deliver(client, connection, unknown.object(), unknown));
        var unavailable = message(imported, "unavailable recipient");
        assertEquals(rejected(DeliveryRejectionProto.UNIT_UNAVAILABLE),
                deliver(client, connection, unavailable.object(), unavailable));
        assertEquals(rejected(DeliveryRejectionProto.INVALID),
                deliver(client, connection, MessageProto.getDefaultInstance(), valid));

        var invalid = rejected(DeliveryRejectionProto.INVALID);
        var other = message(bob, "other");
        assertEquals(invalid, deliver(client, connection, valid.object(), other)); // does not match the offer
        assertEquals(invalid, deliver(client, connection, valid.object(),
                valid.withObject(valid.object().toBuilder().setSignature(other.object().getSignature()).build())));
        for (int size : new int[] { 9, 11 }) // does not match the size in the message object
            assertEquals(invalid, deliver(client, connection, valid.object(),
                    new SignedMessage(valid.object(), List.of(valid.part(1), new byte[size]))));
        try (var transfer = new Transfer(client, connection, valid.object())) {
            transfer.send(1, new byte[5]); // wrong part
            assertEquals(invalid, transfer.read());
        }
        try (var transfer = new Transfer(client, connection, valid.object())) {
            transfer.send(0, new byte[Message.MAX_OBJECT_BYTES + 1]);
            assertEquals(rejected(DeliveryRejectionProto.TOO_LARGE), transfer.read());
        }
        assertEquals(List.of(), inbox(b, bob));

        var response = deliver(client, connection, valid.object(), valid);
        assertTrue(MessageReceipt.verify(response.getReceipt()).confirms(valid.message()));
        assertEquals(List.of("valid"), inbox(b, bob));
        try (var transfer = new Transfer(client, connection, valid.object())) {
            assertEquals(response, transfer.response);
        }
        assertEquals(List.of("valid"), inbox(b, bob));
    }

    /**
     * Interrupts a transfer within a file, restarts the receiving device, and offers
     * the message again. Verifies that a second transfer at the same time is
     * rejected, that the receiving device requests the remaining data only, and that
     * the content is complete afterwards.
     */
    @Test
    void interruptedTransferContinues() throws Exception {
        Device b = start("b.db");
        ProfileId bob = b.createProfile("Bob");
        Host client = startHost(new RawProtocol(MessageProtocol.PROTOCOL));
        byte[] file = random(2_000_000);
        SignedMessage message = message(bob, "text", random(100), file);
        Connection first = connect(client, b.network().self());
        int sent = 1_300_000;
        try (var transfer = new Transfer(client, first, message.object())) {
            for (int part = 0; part <= 2; part++)
                transfer.send(part, message.part(part));
            transfer.send(3, file, 0, sent);
            try (var concurrent = new Transfer(client, first, message.object())) {
                assertEquals(rejected(DeliveryRejectionProto.BUSY), concurrent.response);
            }
        }
        waitFor("received data saved", () -> {
            var state = b.read(() -> b.profileSyncUnit(bob).messages.partialMessages.state(message.key()));
            return state != null && state.getPart() == 3 && state.getOffset() == sent;
        });
        assertEquals(List.of(), inbox(b, bob));
        b.close();

        Device b2 = start("b.db");
        try (var transfer = new Transfer(client, connect(client, b2.network().self()), message.object())) {
            assertEquals(MessagePositionProto.newBuilder().setPart(3).setOffset(sent).build(),
                    transfer.response.getPosition());
            transfer.send(3, file, sent, file.length);
            assertTrue(MessageReceipt.verify(transfer.read().getReceipt()).confirms(message.message()));
        }
        assertArrayEquals(file, content(b2, bob, message.key(), 3));
    }

    /**
     * Sends an oversized frame length, a frame which is not a valid request, a
     * proof request with a short nonce, and a chunk which is too large. Verifies
     * that the device ends each stream without a response, and still answers a valid
     * request on the same connection.
     */
    @Test
    void malformedRequestsDoNotAffectTheDevice() throws Exception {
        Device b = start("b.db");
        ProfileId bob = b.createProfile("Bob");
        Host client = startHost(new RawProtocol(MessageProtocol.PROTOCOL));
        Connection connection = connect(client, b.network().self());

        for (byte[] data : List.of(new byte[] { 0x7f, 0, 0, 0 }, new byte[] { 0, 0, 0, 1, (byte) 0xff })) {
            try (var stream = client.newStream(List.of(new RawProtocol(MessageProtocol.PROTOCOL)), connection)) {
                stream.getOut().write(data);
                assertThrows(RuntimeException.class,
                        () -> MessageFraming.read(stream.getIn(), DeliveryResponseProto.parser()));
            }
        }
        assertThrows(RuntimeException.class, () -> proof(client, connection, request(8, bob)));
        try (var transfer = new Transfer(client, connection, message(bob, "text").object())) {
            int size = MessageProtocol.MAX_CHUNK_BYTES + 1;
            transfer.sendChunk(0, new byte[size], 0, size);
            assertThrows(RuntimeException.class, transfer::read);
        }

        assertNotNull(proof(client, connection, request(32, bob)));
    }

    private Host startHost(RawProtocol protocol) throws Exception {
        return startHost(PrivKey.generate(KeyType.ED25519), protocol);
    }

    private Host startHost(PrivKey key, RawProtocol... protocols) throws Exception {
        var builder = new HostBuilder().privateKey(key).listenAddress("/ip4/127.0.0.1/tcp/0");
        for (var protocol : protocols)
            builder.protocolHandler(protocol);
        Host host = builder.build();
        hosts.add(host);
        host.start().get(10, TimeUnit.SECONDS);
        return host;
    }

    private static Connection connect(Host host, PeerInfo peer) {
        try {
            return host.network().connect(peer.getPeerId(), peer.getAddresses().toArray(new Multiaddr[0]))
                    .get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Gives access to the streams of a protocol, to misuse it. */
    private static class RawProtocol implements ProtocolBinding<P2PStream, Void> {
        private final String protocol;

        RawProtocol(String protocol) {
            this.protocol = protocol;
        }

        @Override
        public ProtocolDescriptor getProtocolDescriptor() {
            return new ProtocolDescriptor(protocol);
        }

        @Override
        public P2PStream initInitiator(P2PStream stream, String selectedProtocol) {
            return stream;
        }

        @Override
        public Void initResponder(P2PStream stream, String selectedProtocol) {
            stream.close();
            return null;
        }
    }
}
