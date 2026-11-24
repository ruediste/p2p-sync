package com.github.ruediste.p2psync.syncunit.user;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.keys.Ed25519PrivateKey;
import com.github.ruediste.p2psync.proto.Sync;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BlobTree;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.storage.StorageCheck.BlockKind;
import com.github.ruediste.p2psync.syncunit.OperationId;
import com.google.protobuf.ByteString;

class UserInboxTest {
    private static final int HANDLE_ID = 1;
    private static final byte[] SIGNATURE = { 1, 2, 3 };

    @TempDir
    Path tempDir;

    private final PrivKey senderKey = Ed25519PrivateKey.generateKeyPair();
    private final PrivKey recipientKey = Ed25519PrivateKey.generateKeyPair();
    private final UserId senderId = UserId.fromPublicKey(senderKey.publicKey());
    private final UserId recipientId = UserId.fromPublicKey(recipientKey.publicKey());

    private Path file;
    private DataStorage storage;
    private DataStorage.RootRefHandle<BTree.NodeBlock> handle;
    private UserInbox inbox;

    @BeforeEach
    void setUp() {
        file = tempDir.resolve("inbox.db");
        open(true);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private void open(boolean format) {
        storage = new DataStorage();
        handle = storage.getRootRefHandle(HANDLE_ID, Area.META, BlobTree.BLOCK_TYPE);
        if (format)
            storage.format(file.toString());
        else
            storage.open(file.toString());
        inbox = new UserInbox(storage, recipientId, handle.blockOffset);
    }

    private void commit() {
        handle.blockOffset = inbox.rootOffset();
        storage.commit();
    }

    private StorageCheck.Report closeAndCheck() {
        storage.close();
        var checkStorage = new DataStorage();
        checkStorage.getRootRefHandle(HANDLE_ID, Area.META, BlobTree.BLOCK_TYPE);
        return StorageCheck.check(checkStorage, file.toString());
    }

    private static OperationId op(long clock) {
        return new OperationId(clock, NodeId.fromBytes(new byte[NodeId.LENGTH]));
    }

    private Sync.UserMessageProto message(String messageId, UserId recipient, String body) {
        return Sync.UserMessageProto.newBuilder()
                .setMessageId(messageId)
                .setSenderUserId(ByteString.copyFrom(senderId.bytes()))
                .setRecipientUserId(ByteString.copyFrom(recipient.bytes()))
                .setType(Sync.UserMessageProto.Type.CHAT)
                .setBody(body)
                .build();
    }

    private static byte[] operation(Sync.UserOperationProto.Kind kind, String operationMessageId,
            Sync.UserMessageProto message) {
        return Sync.UserOperationProto.newBuilder()
                .setKind(kind)
                .setMessageId(operationMessageId)
                .setRecipientUserId(message.getRecipientUserId())
                .setMessagePayload(message.toByteString())
                .build().toByteArray();
    }

    private byte[] directMessage(String messageId, String body) {
        return operation(Sync.UserOperationProto.Kind.DIRECT_MESSAGE, messageId,
                message(messageId, recipientId, body));
    }

    private Set<String> messageIds() {
        var result = new TreeSet<String>();
        inbox.messages().forEach(message -> result.add(message.messageId()));
        return result;
    }

    /**
     * Stores a message whose body spans several DATA blocks next to a small one.
     * Reading either back must return the exact signed operation (clock, payload,
     * signature, sender key) together with the parsed message, an absent ID must
     * yield null, and the iteration must visit every message once.
     */
    @Test
    void storesMessagesOfAnySizeAndReadsThemBack() {
        String largeBody = "x".repeat(storage.blockSize(Area.DATA) * 3);
        byte[] large = directMessage("large", largeBody);
        byte[] small = directMessage("small", "hello");

        assertTrue(inbox.add(op(5), large, SIGNATURE, senderKey.publicKey()));
        assertTrue(inbox.add(op(6), small, SIGNATURE, senderKey.publicKey()));

        var stored = inbox.get("large");
        assertEquals("large", stored.messageId());
        assertEquals(op(5), stored.operationId());
        assertArrayEquals(large, stored.operationPayload());
        assertArrayEquals(SIGNATURE, stored.signature());
        assertArrayEquals(senderKey.publicKey().bytes(), stored.senderPublicKey().bytes());
        assertEquals(largeBody, stored.message().getBody());
        assertEquals("hello", inbox.get("small").message().getBody());
        assertNull(inbox.get("absent"));

        var visited = new ArrayList<String>();
        inbox.messages().forEach(message -> visited.add(message.messageId()));
        assertEquals(Set.of("large", "small"), new TreeSet<>(visited));
        assertEquals(2, visited.size());
    }

    /**
     * Adds the same operation twice, which must be reported as already stored, and
     * then a different operation under the same message ID, which must be rejected
     * and leave the stored message untouched.
     */
    @Test
    void duplicateIsIgnoredAndConflictingMessageIsRejected() {
        byte[] original = directMessage("m", "first");
        assertTrue(inbox.add(op(1), original, SIGNATURE, senderKey.publicKey()));
        assertFalse(inbox.add(op(1), original, SIGNATURE, senderKey.publicKey()));

        byte[] different = directMessage("m", "second");
        var conflict = assertThrows(IllegalArgumentException.class,
                () -> inbox.add(op(2), different, SIGNATURE, senderKey.publicKey()));
        assertTrue(conflict.getMessage().contains("Conflicting"));
        assertThrows(IllegalArgumentException.class,
                () -> inbox.add(op(1), original, new byte[] { 9 }, senderKey.publicKey()));

        assertEquals("first", inbox.get("m").message().getBody());
        assertEquals(Set.of("m"), messageIds());
    }

    /**
     * Offers operations that are not a direct message from the given sender to the
     * owner of the inbox: another kind, a message for somebody else, a public key
     * that is not the sender's, mismatching or blank message IDs and unparsable
     * bytes. Every one must be rejected and nothing may be stored.
     */
    @Test
    void operationsThatAreNotDirectMessagesToTheOwnerAreRejected() {
        var key = senderKey.publicKey();
        var valid = message("m", recipientId, "body");
        byte[] notDirect = operation(Sync.UserOperationProto.Kind.RECEIVE_MESSAGE, "m", valid);
        byte[] forSomebodyElse = operation(Sync.UserOperationProto.Kind.DIRECT_MESSAGE, "m",
                message("m", senderId, "body"));
        byte[] mismatchingId = operation(Sync.UserOperationProto.Kind.DIRECT_MESSAGE, "other", valid);
        byte[] blankId = operation(Sync.UserOperationProto.Kind.DIRECT_MESSAGE, "", message("", recipientId, "body"));

        for (byte[] payload : Arrays.asList(notDirect, forSomebodyElse, mismatchingId, blankId, new byte[] { 99, 1 }))
            assertThrows(IllegalArgumentException.class, () -> inbox.add(op(1), payload, SIGNATURE, key));
        assertThrows(IllegalArgumentException.class,
                () -> inbox.add(op(1), directMessage("m", "body"), SIGNATURE, recipientKey.publicKey()));

        assertEquals(Set.of(), messageIds());
        assertEquals(0, inbox.rootOffset());
    }

    /**
     * Commits an inbox with a multi-block message, reopens the file and verifies
     * that the message is read back from the stored root and that the storage check
     * finds the chain referenced and nothing unreferenced.
     */
    @Test
    void messagesSurviveReopen() {
        String body = "y".repeat(storage.blockSize(Area.DATA) * 2);
        inbox.add(op(3), directMessage("m", body), SIGNATURE, senderKey.publicKey());
        commit();
        storage.close();

        open(false);
        assertEquals(body, inbox.get("m").message().getBody());
        assertEquals(op(3), inbox.get("m").operationId());

        var report = closeAndCheck();
        assertTrue(report.isOk(), () -> String.join("\n", report.errors));
        assertEquals(0, report.stats.get(Area.DATA).blocks(BlockKind.UNREFERENCED));
        assertTrue(report.stats.get(Area.DATA).blocks(BlockKind.REFERENCED) > 0);
    }
}
