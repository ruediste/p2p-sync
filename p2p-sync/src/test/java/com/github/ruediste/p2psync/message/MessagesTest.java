package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.Message.SampleInvite;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.NodeState;
import com.github.ruediste.p2psync.proto.Message.DeliveryRejectionProto;
import com.github.ruediste.p2psync.proto.Message.InboxStateProto;
import com.github.ruediste.p2psync.proto.Message.MessageDeliveredOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageProto;
import com.github.ruediste.p2psync.proto.Message.MessageReceiveOperationProto;
import com.github.ruediste.p2psync.proto.Message.MessageSendOperationProto;
import com.github.ruediste.p2psync.proto.User.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.github.ruediste.p2psync.user.UserSyncUnit;

/**
 * Verifies direct messages without a network: signatures of messages and
 * receipts, the outbox, sent messages and inbox of
 * {@link UserSyncUnit} including replay and persistence, and the delivery
 * between users of the same node.
 */
public class MessagesTest {
    @TempDir
    Path tempDir;

    private String dbPath;
    private Node node;
    private UserId alice;
    /** A user who is not hosted by the node. */
    private final PrivKey bobKey = PrivKey.generate(KeyType.ED25519);
    private final UserId bob = UserId.fromPublicKey(bobKey.publicKey());

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("node.db").toString();
        node = new Node();
        node.start(dbPath);
        alice = node.createUser("Alice");
    }

    @AfterEach
    void tearDown() {
        node.close();
    }

    private void restartNode() {
        node.close();
        node = new Node();
        node.start(dbPath);
    }

    private UserSyncUnit unit() {
        return node.userSyncUnit(alice);
    }

    private Message send(UserId recipient, String text) {
        return TestMessages.send(node, alice, recipient, text);
    }

    /** Receives a message as if all of its parts had been transferred. */
    private MessageReceipt receive(SignedMessage message, long time) {
        return node.modify(() -> {
            for (int part = 0; part <= message.parts().size(); part++)
                unit().messages.partialMessages.write(message.key(), part, 0, message.part(part), 0);
            var result = unit().messages.receive(message.key(), MessageStore.receiveOperation(message.object(), time),
                    null);
            return assertInstanceOf(ReceiveResult.Received.class, result).receipt();
        });
    }

    private SignedMessage fromBob(long counter, String text, long time) {
        return SignedMessage.create(bobKey, counter, alice, time, text);
    }

    private String text(MessageBox box, MessageKey key) {
        return new String(
                node.read(() -> unit().messages.readContent(box, key, Message.TEXT_PART, 0, Integer.MAX_VALUE)),
                StandardCharsets.UTF_8);
    }

    private void checkStorage() {
        node.close();
        // creating a node state registers the root handles required by the check
        var storage = new DataStorage();
        new NodeState(storage);
        var report = StorageCheck.check(storage, dbPath);
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    private static AuthorId randomNode() {
        return AuthorId.generate();
    }

    private List<String> outboxTexts() {
        return node.read(() -> unit().messages.outbox(null, 1000).stream().map(Message::textPreview).toList());
    }

    private List<String> sentTexts() {
        return node.read(() -> unit().messages.sent(null, 1000).stream().map(m -> m.message().textPreview()).toList());
    }

    private List<String> inboxTexts() {
        return node.read(() -> unit().messages.inbox(null, 1000).stream().map(m -> m.message().textPreview()).toList());
    }

    /**
     * Signs a message and a receipt. Verifies that both verify unmodified, but not
     * if the content was changed or the public key was replaced by the one of
     * another user.
     */
    @Test
    void tamperedMessagesAndReceiptsAreRejected() {
        SignedMessage message = SignedMessage.create(bobKey, 1, alice, 5, "hello", new byte[] { 1 });
        message.verify();

        var other = fromBob(1, "other", 5);
        assertThrows(IllegalArgumentException.class, () -> message.withObject(other.object()).verify());
        for (byte[] file : List.of(new byte[] { 2 }, new byte[0]))
            assertThrows(IllegalArgumentException.class,
                    () -> new SignedMessage(message.object(), List.of(message.part(1), file)).verify());
        var mallory = SignedMessage.create(PrivKey.generate(KeyType.ED25519), 1, alice, 5, "hello");
        // signed by mallory, but claims to be from bob
        assertThrows(IllegalArgumentException.class, () -> mallory.withObject(
                mallory.object().toBuilder().setSender(message.object().getSender()).build()).verify());
        assertThrows(IllegalArgumentException.class,
                () -> message.withObject(MessageProto.getDefaultInstance()).verify());

        MessageReceipt receipt = MessageReceipt.create(message.key(), 7, bobKey);
        assertEquals(receipt, MessageReceipt.verify(receipt.signed()));
        var otherReceipt = MessageReceipt.create(message.key(), 8, bobKey);
        assertThrows(IllegalArgumentException.class, () -> MessageReceipt.verify(
                receipt.signed().toBuilder().setReceipt(otherReceipt.signed().getReceipt()).build()));
    }

    /**
     * Sends messages to a user on another node, one of them with a text larger than
     * the chunks used to write it. Verifies that they are in the outbox,
     * move to the sent messages with the receipt of the recipient but not with one
     * of somebody else, and that all of this survives restarts with a consistent
     * storage.
     */
    @Test
    void messageMovesFromOutboxToSentWithReceipt() {
        String large = "\u00e4".repeat(1024 * 1024);
        Message first = send(bob, large);
        send(bob, "second");
        restartNode();
        assertEquals(List.of("second", "\u00e4".repeat(128)), outboxTexts());
        assertEquals(large, text(MessageBox.OUTGOING, first.key()));
        assertEquals(List.of(), sentTexts());

        var forged = MessageReceipt.create(first.key(), 300, PrivKey.generate(KeyType.ED25519));
        assertThrows(IllegalArgumentException.class, () -> node.modify(() -> unit().messages.markDelivered(forged)));
        assertEquals(2, outboxTexts().size());

        var receipt = MessageReceipt.create(first.key(), 300, bobKey);
        node.modify(() -> unit().messages.markDelivered(receipt));
        node.modify(() -> unit().messages.markDelivered(receipt)); // no effect
        restartNode();
        assertEquals(List.of("second"), outboxTexts());
        assertEquals(large, text(MessageBox.OUTGOING, first.key()));
        assertEquals(1, sentTexts().size());
        assertEquals(300, node.read(() -> unit().messages.sent(null, 1000).get(0).deliveredAtMillis()));

        checkStorage();
    }

    /**
     * Sends a message without text but with an empty file, a file of several
     * chunks, and an invite to another user of the node. Verifies that the
     * recipient can save identical files, even after the sender deleted the message
     * and the node was restarted, and that the storage is consistent.
     */
    @Test
    void attachmentsAreDelivered() throws Exception {
        byte[] content = new byte[2_500_000];
        new Random(1).nextBytes(content);
        Path empty = Files.createFile(tempDir.resolve("empty.txt"));
        Path large = Files.write(tempDir.resolve("large.bin"), content);
        UserId carol = node.createUser("Carol");
        Message sent = TestMessages.send(node, alice, carol, "", List.of(empty, large),
                new SampleInvite("join us"));
        node.modify(() -> unit().messages.deleteOutgoingMessage(sent.key().messageId()));
        restartNode();

        Message received = node.read(() -> node.userSyncUnit(carol).messages.inbox(null, 1000)).get(0).message();
        assertEquals("", received.textPreview());
        assertEquals(new SampleInvite("join us"), received.attachments().get(2));
        assertEquals(List.of("empty.txt", "large.bin"), received.files().stream().map(FileAttachment::name).toList());
        assertEquals(List.of(0L, 2_500_000L), received.files().stream().map(FileAttachment::size).toList());
        Path target = tempDir.resolve("target");
        node.messages.saveContent(carol, MessageBox.INBOX, received.key(), received.files().get(0).part(), target);
        assertEquals(0, Files.size(target));
        // replaces the existing file
        node.messages.saveContent(carol, MessageBox.INBOX, received.key(), received.files().get(1).part(), target);
        assertArrayEquals(content, Files.readAllBytes(target));

        node.modify(() -> node.userSyncUnit(carol).messages.deleteInboxMessage(received.key()));
        assertThrows(NoSuchElementException.class, () -> node.messages.saveContent(carol, MessageBox.INBOX,
                received.key(), Message.TEXT_PART, target));
        checkStorage();
    }

    /**
     * Converts a message with all kinds of attachments to a message object and
     * back. Verifies that nothing is lost, and that files with wrong part numbers
     * are rejected.
     */
    @Test
    void messageObjectRoundTrip() {
        var first = new FileAttachment("a", "text/plain", 5, 2);
        var second = new FileAttachment("b", "", 0, 3);
        var key = fromBob(1, "", 1).key();
        var message = new Message(key, alice, 7, "", List.of(first, new SampleInvite("join"), second));
        assertEquals(message, Message.fromProto(message.toProto(), ""));
        for (var files : List.of(List.of(second), List.of(first, first), List.of(second, first)))
            assertThrows(IllegalArgumentException.class,
                    () -> new Message(key, alice, 7, "", List.copyOf(files)));
    }

    /**
     * Verifies that a message with the maximum number of attachments is valid, but
     * not one with more.
     */
    @Test
    void numberOfAttachmentsIsLimited() {
        var key = fromBob(1, "", 1).key();
        var max = Collections.nCopies(Message.MAX_ATTACHMENTS, new SampleInvite("join"));
        var proto = new Message(key, alice, 7, "", List.copyOf(max)).toProto();
        assertEquals(max, Message.fromProto(proto, "").attachments());
        var tooMany = proto.toBuilder().addAttachments(proto.getAttachments(0)).build();
        assertThrows(IllegalArgumentException.class, () -> Message.fromProto(tooMany, ""));
    }

    /**
     * Verifies that names chosen by the sender are turned into plain file names.
     */
    @Test
    void fileNamesAreSanitized() {
        var names = Map.of("../../etc/passwd", "passwd", "C:\\temp\\a.txt", "a.txt", "..", "attachment", ".bashrc",
                "bashrc", "a\nb?.txt", "a_b_.txt", "/", "attachment");
        names.forEach((name, expected) -> assertEquals(expected,
                new FileAttachment(name, "", 0, 2).safeName(), name));
    }

    /**
     * Leaves a message being written, a message received recently and one received
     * long ago. Verifies that a restart only keeps the one received recently, and
     * that the cleanup of a running node keeps the message being written.
     */
    @Test
    void abandonedPartialMessagesAreRemoved() {
        var recent = fromBob(1, "", 1).key();
        var old = fromBob(2, "", 1).key();
        var written = node.modify(() -> {
            var key = unit().messages.partialMessages.nextKey();
            for (var partial : List.of(recent, old, key))
                unit().messages.partialMessages.write(partial, 0, 0, new byte[5000], 0);
            unit().messages.partialMessages.setState(recent, 0, 5000, System.currentTimeMillis());
            unit().messages.partialMessages.setState(old, 0, 5000, 1000);
            return key;
        });
        node.modify(() -> unit().messages.partialMessages.removeAbandoned(500, false));
        assertEquals(Set.of(recent, old, written), partialMessages());
        node.modify(() -> unit().messages.partialMessages.removeAbandoned(2000, false));
        assertEquals(Set.of(recent, written), partialMessages());
        restartNode();
        assertEquals(Set.of(recent), partialMessages());
    }

    private Set<MessageKey> partialMessages() {
        var result = new HashSet<MessageKey>();
        node.read(() -> {
            unit().messages.partialMessages.messages.forEach(result::add);
            return null;
        });
        return result;
    }

    /**
     * Receives the same message repeatedly. Verifies that it is stored once, that
     * each receipt is identical, and that a message deleted by the user does not
     * come back when it is delivered again.
     */
    @Test
    void repeatedDeliveryIsDetected() {
        SignedMessage message = fromBob(1, "hello", 5);
        MessageReceipt receipt = receive(message, 10);
        assertTrue(receipt.confirms(message.message()));
        assertEquals(receipt, receive(message, 20));
        assertEquals(List.of("hello"), inboxTexts());

        node.modify(() -> unit().messages.deleteInboxMessage(message.key()));
        restartNode();
        assertEquals(receipt, receive(message, 30));
        assertEquals(List.of(), inboxTexts());
        assertEquals(0, node.read(() -> unit().messages.unreadCount()));
    }

    /**
     * Receives messages in another order than they were sent, two of them at the
     * same time. Verifies that the inbox is ordered by the time of reception, that
     * no message is lost, and that the send time is available.
     */
    @Test
    void inboxIsOrderedByReceiveTime() {
        receive(fromBob(1, "sent last, received first", 99), 1000);
        receive(fromBob(2, "tie", 1), 2000);
        receive(fromBob(3, "tie", 2), 2000);
        receive(fromBob(4, "latest", 3), 3000);
        assertEquals(List.of("latest", "tie", "tie", "sent last, received first"), inboxTexts());
        var oldest = node.read(() -> unit().messages.inbox(null, 1000).get(3));
        assertEquals(1000, oldest.receivedAtMillis());
        assertEquals(99, oldest.message().sentAtMillis());
    }

    /**
     * Reads the inbox and the outbox in pages, with several messages received at
     * the same time, and deletes the message at the end of a page before reading
     * the next one. Verifies that the pages contain all messages exactly once in
     * the right order, also when reading the outbox from the oldest message on.
     */
    @Test
    void messagesAreReadInPages() {
        for (int i = 0; i < 12; i++) {
            receive(fromBob(i, "in " + i, 1), 1000 + i / 5);
            send(bob, "out " + i);
        }
        var expectedInbox = inboxTexts();
        var expectedOutbox = outboxTexts();
        assertEquals(12, Set.copyOf(expectedInbox).size());

        var received = new ArrayList<String>();
        List<InboxMessage> inbox = List.of();
        do {
            var before = inbox.isEmpty() ? null : MessageCursor.of(inbox.getLast());
            inbox = node.read(() -> unit().messages.inbox(before, 5));
            inbox.forEach(m -> received.add(m.message().textPreview()));
            if (!inbox.isEmpty()) {
                var last = inbox.getLast().message().key();
                node.modify(() -> unit().messages.deleteInboxMessage(last));
                assertFalse(node.read(() -> unit().messages.contains(MessageBox.INBOX, last)));
            }
        } while (inbox.size() == 5);
        assertEquals(expectedInbox, received);

        var latest = node.read(() -> unit().messages.outbox(null, 5));
        var rest = node.read(() -> unit().messages.outbox(MessageCursor.of(latest.getLast()), 100));
        assertEquals(expectedOutbox, Stream.concat(latest.stream(), rest.stream()).map(Message::textPreview).toList());
        var oldest = node.read(() -> unit().messages.oldestOutbox(null, 5));
        var newer = node.read(() -> unit().messages.oldestOutbox(MessageCursor.of(oldest.getLast()), 100));
        assertEquals(expectedOutbox.reversed(),
                Stream.concat(oldest.stream(), newer.stream()).map(Message::textPreview).toList());
        assertTrue(node.read(() -> unit().messages.isPending(oldest.get(0).key())));
        assertEquals(List.of(), node.read(() -> unit().messages.sent(null, 5)));
    }

    /**
     * Processes more pending messages than read at once, deleting some of them in
     * between. Verifies that each message to another node is processed once, oldest
     * first, and that the processing can be stopped.
     */
    @Test
    @Tag("integration") // takes longer than a second
    void pendingMessagesAreProcessedInPages() {
        // the network is not used to process the pending messages
        var delivery = new MessageDeliveryService(node, null, node.messageReception, null, null);
        var expected = new ArrayList<String>();
        for (int i = 0; i < 2 * MessageDeliveryService.PENDING_PAGE_SIZE + 5; i++) {
            send(bob, "message " + i);
            expected.add("message " + i);
        }
        var processed = new ArrayList<String>();
        delivery.forEachPendingMessage(message -> {
            processed.add(message.textPreview());
            if (processed.size() % 2 == 0)
                node.modify(() -> unit().messages.deleteOutgoingMessage(message.key().messageId()));
            return true;
        });
        assertEquals(expected, processed);
        assertEquals(MessageDeliveryService.PENDING_PAGE_SIZE + 3, outboxTexts().size());

        processed.clear();
        delivery.forEachPendingMessage(message -> {
            processed.add(message.textPreview());
            return processed.size() < 3;
        });
        assertEquals(List.of("message 0", "message 2", "message 4"), processed);
    }

    /**
     * Sends a message to another user of the node whose inbox cannot be read.
     * Verifies that the message counts as sent and remains pending, that it does
     * not prevent the delivery to others, and that it is delivered once the inbox
     * can be read again.
     */
    @Test
    void failedLocalDeliveryIsRetried() {
        // the network is not used to process the pending messages
        var delivery = new MessageDeliveryService(node, null, node.messageReception, null, null);
        UserId carol = node.createUser("Carol");
        var inboxIndex = node.read(() -> node.userSyncUnit(carol).messages.inboxIndex);
        long rootOffset = inboxIndex.rootOffset;
        inboxIndex.rootOffset = Long.MAX_VALUE;

        send(carol, "to carol");
        send(bob, "to bob");
        assertEquals(List.of("to bob", "to carol"), outboxTexts());
        assertEquals(List.of(), node.read(() -> unit().messages.drafts.list(null, 10)));
        var processed = new ArrayList<String>();
        delivery.forEachPendingMessage(message -> processed.add(message.textPreview()));
        assertEquals(List.of("to bob"), processed);

        inboxIndex.rootOffset = rootOffset;
        delivery.forEachPendingMessage(message -> true);
        assertEquals(List.of("to bob"), outboxTexts());
        assertEquals(List.of("to carol"), sentTexts());
        assertEquals("to carol", node.read(() -> node.userSyncUnit(carol).messages.inbox(null, 10)).get(0).message()
                .textPreview());
        checkStorage();
    }

    /**
     * Verifies that marking a message as read is persisted and lowers the unread
     * count.
     */
    @Test
    void readFlagIsPersisted() {
        SignedMessage first = fromBob(1, "first", 1);
        receive(first, 1);
        receive(fromBob(2, "second", 2), 2);
        assertEquals(2, node.read(() -> unit().messages.unreadCount()));
        node.modify(() -> unit().messages.markRead(first.key()));
        restartNode();
        assertEquals(1, node.read(() -> unit().messages.unreadCount()));
        assertEquals(List.of(false, true),
                node.read(() -> unit().messages.inbox(null, 1000).stream().map(InboxMessage::read).toList()));
    }

    /**
     * Verifies that the stored number of unread messages stays correct: messages
     * are received, read and deleted, each of it repeatedly, and the node is
     * restarted. After each step, the counter is compared to the expected number
     * and to the number of unread entries in the index.
     */
    @Test
    void unreadCountFollowsTheInboxIndex() {
        SignedMessage read = fromBob(1, "read", 1);
        SignedMessage deletedUnread = fromBob(2, "deleted unread", 2);
        SignedMessage unread = fromBob(3, "unread", 3);
        checkUnreadCount(0);
        receive(read, 1);
        receive(deletedUnread, 2);
        receive(unread, 3);
        checkUnreadCount(3);
        receive(unread, 4);
        checkUnreadCount(3);

        for (int i = 0; i < 2; i++) {
            node.modify(() -> unit().messages.markRead(read.key()));
            checkUnreadCount(2);
        }
        for (int i = 0; i < 2; i++) {
            node.modify(() -> unit().messages.deleteInboxMessage(deletedUnread.key()));
            checkUnreadCount(1);
        }
        node.modify(() -> unit().messages.deleteInboxMessage(read.key()));
        checkUnreadCount(1);

        // deleted messages do not come back
        node.modify(() -> unit().messages.markRead(deletedUnread.key()));
        receive(deletedUnread, 5);
        checkUnreadCount(1);

        restartNode();
        checkUnreadCount(1);
        node.modify(() -> unit().messages.markRead(unread.key()));
        checkUnreadCount(0);
    }

    private void checkUnreadCount(int expected) {
        node.read(() -> {
            int counted = 0;
            for (var entry : unit().messages.inboxIndex) {
                if (entry.value.getState() == InboxStateProto.UNREAD)
                    counted++;
            }
            assertEquals(expected, counted);
            assertEquals(expected, unit().messages.unreadCount());
            return null;
        });
    }

    /**
     * Sends a message to oneself. Verifies that it is in the sent messages and,
     * already read, in the inbox, is not pending, and is not accepted from another
     * node.
     */
    @Test
    void messageToOneselfIsDeliveredInstantly() {
        Message message = TestMessages.send(node, alice, alice, "note");
        assertEquals(List.of(), outboxTexts());
        assertEquals(List.of("note"), sentTexts());
        assertEquals(List.of("note"), inboxTexts());
        assertEquals(0, node.read(() -> unit().messages.unreadCount()));
        assertEquals(new ReceiveResult.Rejected(DeliveryRejectionProto.INVALID), node.modify(() -> unit().messages
                .receive(message.key(), MessageStore.receiveOperation(message.toProto(), 1), null)));
    }

    /**
     * Receives messages without text, for another recipient and with a file of the
     * wrong size, and sends a message for a missing draft text. Verifies that each
     * is rejected without an exception, and that no message was added.
     */
    @Test
    void invalidMessagesAreRejectedWithoutChanges() {
        var valid = fromBob(1, "text", 1);
        var other = SignedMessage.create(bobKey, 2, UserId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey()),
                1, "text");
        var file = new Message(fromBob(3, "", 1).key(), alice, 1, "", List.of(new FileAttachment("a", "", 5, 2)));
        node.modify(() -> {
            var partial = unit().messages.partialMessages;
            partial.write(other.key(), 1, 0, other.part(1), 0);
            partial.write(file.key(), 1, 0, new byte[0], 0);
            partial.write(file.key(), 2, 0, new byte[4], 4);
        });
        for (var object : List.of(valid.object(), other.object(), file.toProto())) {
            var key = Message.fromProto(object, "").key();
            assertEquals(new ReceiveResult.Rejected(DeliveryRejectionProto.INVALID), node.modify(
                    () -> unit().messages.receive(key, MessageStore.receiveOperation(object, 1), null)));
        }
        FullGuid draft = node.drafts.create(alice, bob, "draft");
        var message = new Message(new MessageKey(alice, draft), bob, 1, "", List.of());
        assertEquals(new SendResult.Rejected(SendResult.Reason.INVALID), node.modify(() -> unit().messages.send(draft,
                new MessageKey(alice, draft), MessageStore.sendOperation(message.toProto(), List.of()), null)));
        assertEquals(List.of(), inboxTexts());
        assertEquals(List.of(), outboxTexts());
        checkStorage();
    }

    /**
     * Sends a message to another user of the same node. Verifies that it is
     * delivered without a network.
     */
    @Test
    void messageToUserOfSameNodeIsDelivered() {
        UserId carol = node.createUser("Carol");
        TestMessages.send(node, alice, carol, "hi");
        assertEquals(List.of(), outboxTexts());
        assertEquals(List.of("hi"), sentTexts());
        var inbox = node.read(() -> node.userSyncUnit(carol).messages.inbox(null, 1000));
        assertEquals("hi", inbox.get(0).message().textPreview());
        assertEquals(alice, inbox.get(0).message().sender());
    }

    /**
     * Deletes a pending and a delivered message. Verifies that both are gone, and
     * that a receipt arriving later has no effect.
     */
    @Test
    void deletingOutgoingMessages() {
        Message pending = send(bob, "pending");
        Message delivered = send(bob, "delivered");
        node.modify(() -> unit().messages.markDelivered(MessageReceipt.create(delivered.key(), 3, bobKey)));
        node.modify(() -> {
            unit().messages.deleteOutgoingMessage(pending.key().messageId());
            unit().messages.deleteOutgoingMessage(delivered.key().messageId());
        });
        node.modify(() -> unit().messages.markDelivered(MessageReceipt.create(pending.key(), 3, bobKey)));
        restartNode();
        assertEquals(List.of(), outboxTexts());
        assertEquals(List.of(), sentTexts());
    }

    /**
     * Replays operations which are duplicated, addressed to or sent by somebody
     * else, forged, or malformed. Verifies that only valid ones change the state.
     */
    @Test
    void replayIgnoresInvalidOperations() {
        var carolKey = PrivKey.generate(KeyType.ED25519);
        SignedMessage toAlice = fromBob(1, "valid", 1);
        SignedMessage toBob = SignedMessage.create(carolKey, 1, bob, 1, "not for alice");
        SignedMessage file = SignedMessage.create(bobKey, 2, alice, 1, "wrong parts", new byte[10]);
        Message sent = send(bob, "pending");
        node.read(() -> {
            applyReceive(toAlice, 10);
            applyReceive(toAlice, 20); // received by another node as well
            applyReceive(toBob, 10);
            applyReceive(new SignedMessage(file.object(), List.of(file.part(1))), 10); // missing file
            applyReceive(new SignedMessage(file.object(), List.of(file.part(1), new byte[9])), 10); // wrong size
            applyReceive(new SignedMessage(toAlice.object(), List.of()), 10); // missing text
            applyReceive(toAlice.withObject(MessageProto.getDefaultInstance()), 10);
            apply(UserSyncUnitOperationProto.newBuilder()
                    .setMessageSend(MessageSendOperationProto.newBuilder().setMessage(toBob.object())).build(),
                    toBob.parts());
            apply(UserSyncUnitOperationProto.newBuilder()
                    .setMessageDelivered(MessageDeliveredOperationProto.newBuilder()
                            .setReceipt(MessageReceipt.create(sent.key(), 5, carolKey).signed()))
                    .build(), List.of());
            return null;
        });
        assertEquals(List.of("valid"), inboxTexts());
        assertEquals(10, node.read(() -> unit().messages.inbox(null, 1000).get(0).receivedAtMillis()));
        assertEquals(List.of("pending"), outboxTexts());
        assertEquals(List.of(), sentTexts());
    }

    private void applyReceive(SignedMessage message, long receivedAt) {
        apply(UserSyncUnitOperationProto.newBuilder().setMessageReceive(MessageReceiveOperationProto.newBuilder()
                .setMessage(message.object()).setReceivedAtMillis(receivedAt)).build(), message.parts());
    }

    /** Applies an operation of another node with the given data parts. */
    private void apply(UserSyncUnitOperationProto operation, List<byte[]> parts) {
        var timestamp = new TimestampP2P(1000, randomNode());
        for (int i = 0; i < parts.size(); i++)
            unit().operations.log.write(timestamp, i + 1, 0, parts.get(i));
        TestSyncUnits.apply(unit(), timestamp, operation);
    }
}
