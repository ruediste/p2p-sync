package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.message.Draft.DraftAttachment;
import com.github.ruediste.p2psync.message.Message.FileAttachment;
import com.github.ruediste.p2psync.message.SendResult.Reason;
import com.github.ruediste.p2psync.message.SendResult.Rejected;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Draft.DraftCreateOperationProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.DataPart;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;

/**
 * Tests writing and sending drafts. Concurrent changes are
 * tested by applying operations as if they had been authored by another device.
 * Merging the operations of several devices is tested by {@link MergeTest}.
 */
public class DraftsTest {
    @TempDir
    Path tempDir;

    private String dbPath;
    private Device device;
    private ProfileId alice;
    private final ProfileId bob = randomProfile();
    private final ProfileId carol = randomProfile();
    /** The device authoring the applied operations. */
    private final ParticipantId otherDevice = ParticipantId.generate();
    private long otherClock = 1000;

    private static ProfileId randomProfile() {
        return ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
    }

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("device.db").toString();
        device = new Device();
        device.start(dbPath);
        alice = device.createProfile("Alice");
    }

    @AfterEach
    void tearDown() {
        device.close();
    }

    private void restartDevice() {
        device.close();
        device = new Device();
        device.start(dbPath);
    }

    private void checkStorage() {
        device.close();
        var storage = new DataStorage();
        new DeviceState(storage);
        var report = StorageCheck.check(storage, dbPath);
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    private ProfileSyncUnit unit() {
        return device.profileSyncUnit(alice);
    }

    private Draft draft(FullGuid id) {
        return device.read(() -> unit().messages.drafts.get(id));
    }

    private String text(FullGuid id) {
        return device.drafts.text(alice, id);
    }

    private List<Draft> drafts() {
        return device.read(() -> unit().messages.drafts.list(null, 1000));
    }

    private List<Message> outbox() {
        return device.read(() -> unit().messages.outbox(null, 1000));
    }

    private int storedAttachments() {
        return device.read(() -> count(unit().messages.drafts.attachments));
    }

    private int operationCount() {
        return device.read(() -> count(unit().operations));
    }

    private static int count(Iterable<?> entries) {
        int count = 0;
        for (var iterator = entries.iterator(); iterator.hasNext(); iterator.next())
            count++;
        return count;
    }

    /**
     * Applies an operation of another device. {@code content} is the data part, if
     * any.
     */
    private void apply(ByteString operation, byte[] content) {
        device.modify(() -> {
            var timestamp = new TimestampP2P(++otherClock, otherDevice);
            unit().operations.log.write(timestamp, 0, 0, operation.toByteArray());
            if (content != null)
                unit().operations.log.write(timestamp, 1, 0, content);
            try {
                TestSyncUnits.apply(unit(), timestamp, ProfileSyncUnitOperationProto.parseFrom(operation));
            } catch (InvalidProtocolBufferException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private void applySend(FullGuid id, ProfileId recipient, String text, List<Message.Attachment> attachments,
            List<FullGuid> attachmentIds) {
        var message = new Message(new MessageKey(alice, id), "", recipient, 5, describe(text), "", attachments);
        apply(MessageStore.sendOperation(message.toProto(), attachmentIds), text.getBytes(StandardCharsets.UTF_8));
    }

    private static DataPart describe(String text) {
        return DataPart.of(text.getBytes(StandardCharsets.UTF_8));
    }

    private Path file(String name, byte[] content) throws Exception {
        return Files.write(tempDir.resolve(name), content);
    }

    /**
     * Writes a draft step by step with restarts in between: a text larger than the
     * chunks used to store it, files, an invite, and removes one of the files. The
     * attached original is deleted. Verifies the draft after each step, that the
     * sent message has the same id and content, and that nothing of the draft
     * remains.
     */
    @Test
    void draftIsEditedAndSent() throws Exception {
        byte[] content = new byte[1_500_000];
        new Random(1).nextBytes(content);
        FullGuid id = device.drafts.create(alice, null, "");
        assertEquals("", text(id));
        assertNull(draft(id).recipient());

        String large = "\u00e4".repeat(700_000);
        device.drafts.update(alice, id, bob, large);
        restartDevice();
        assertEquals(large, text(id));
        assertEquals(bob, draft(id).recipient());

        FullGuid removed = device.drafts.addFile(alice, id, file("removed.txt", new byte[10]));
        Path original = file("large.bin", content);
        FullGuid kept = device.drafts.addFile(alice, id, original);
        Files.delete(original);
        FullGuid invite = device.modify(() -> unit().messages.drafts.addAttachment(id, TestMessages.invite("join")));
        device.modify(() -> unit().messages.drafts.removeAttachment(id, removed));
        restartDevice();
        assertEquals(List.of(new DraftAttachment(kept, new FileAttachment("large.bin",
                draftFile(id).mediaType(), DataPart.of(content), 2)),
                new DraftAttachment(invite, TestMessages.invite("join"))), draft(id).attachments());

        Message message = TestMessages.send(device, alice, id);
        restartDevice();
        assertEquals(new MessageKey(alice, id), message.key());
        assertEquals(List.of(), drafts());
        assertEquals(message.attachments(), outbox().get(0).attachments());
        device.read(() -> {
            assertArrayEquals(large.getBytes(StandardCharsets.UTF_8),
                    unit().messages.readContent(MessageBox.OUTGOING, message.key(), 1, 0, Integer.MAX_VALUE));
            assertArrayEquals(content,
                    unit().messages.readContent(MessageBox.OUTGOING, message.key(), 2, 0, Integer.MAX_VALUE));
            assertFalse(unit().messages.partialMessages.messages.iterator().hasNext());
            assertFalse(unit().messages.drafts.times.iterator().hasNext());
            return null;
        });
        assertEquals(0, storedAttachments()); // also not the removed one
        checkStorage();
    }

    private FileAttachment draftFile(FullGuid id) {
        return (FileAttachment) draft(id).attachments().get(0).content();
    }

    /**
     * Verifies that the signature of a message sent from a draft with files is
     * valid, and that the signed object contains the hashes of the stored text and
     * files.
     */
    @Test
    void sentDraftIsSigned() throws Exception {
        FullGuid id = device.drafts.create(alice, bob, "text");
        device.drafts.addFile(alice, id, file("a", new byte[] { 1, 2 }));
        device.drafts.addFile(alice, id, file("b", new byte[0]));
        Message message = TestMessages.send(device, alice, id);
        device.read(() -> {
            unit().messages.copyFromOutbox(message.key(), unit().messages.partialMessages);
            var object = unit().messages.partialMessages.object(message.key());
            MessageSignatures.verify(object);
            var parts = new ArrayList<DataPart>();
            for (int part = 1; part <= message.lastPart(); part++)
                parts.add(DataPart.of(unit().messages.partialMessages.read(message.key(), part, 0, 10)));
            assertEquals(parts, Message.fromProto(object, "").dataParts());
            return null;
        });
    }

    /**
     * Changes drafts in another order than they were created. Verifies that the one
     * changed last comes first, that the pages contain each draft once, and that
     * saving without a change does not author an operation.
     */
    @Test
    void draftsAreListedByChangeTimeInPages() throws Exception {
        var ids = new ArrayList<FullGuid>();
        for (int i = 0; i < 5; i++)
            ids.add(device.drafts.create(alice, null, "draft " + i));
        Thread.sleep(2); // changes the wall clock
        device.drafts.update(alice, ids.get(1), null, "changed");
        var expected = List.of(ids.get(1), ids.get(4), ids.get(3), ids.get(2), ids.get(0));

        var paged = new ArrayList<Draft>();
        MessageCursor cursor = null;
        List<Draft> page;
        do {
            MessageCursor before = cursor;
            page = device.read(() -> unit().messages.drafts.list(before, 2));
            paged.addAll(page);
            if (!page.isEmpty())
                cursor = new MessageCursor(page.getLast().changedAtMillis(),
                        new MessageKey(alice, page.getLast().id()));
        } while (!page.isEmpty());
        assertEquals(drafts(), paged);
        assertEquals(expected.get(0), paged.get(0).id());
        assertEquals(Set.copyOf(expected), Set.copyOf(paged.stream().map(Draft::id).toList()));

        int operations = operationCount();
        device.drafts.update(alice, ids.get(1), null, "changed");
        assertEquals(operations, operationCount());
    }

    /**
     * Adds the maximum number of attachments to a draft. Verifies that neither a
     * file nor an invite can be added afterwards, until one has been removed.
     */
    @Test
    void numberOfAttachmentsIsLimited() throws Exception {
        FullGuid id = device.drafts.create(alice, bob, "text");
        var invite = TestMessages.invite("join");
        device.modify(() -> {
            for (int i = 0; i < Message.MAX_ATTACHMENTS; i++)
                unit().messages.drafts.addAttachment(id, invite);
        });
        Path file = file("a", new byte[1]);
        assertThrows(IllegalArgumentException.class, () -> device.drafts.addFile(alice, id, file));
        assertThrows(IllegalArgumentException.class,
                () -> device.modify(() -> unit().messages.drafts.addAttachment(id, invite)));
        assertEquals(Message.MAX_ATTACHMENTS, draft(id).attachments().size());

        FullGuid removed = draft(id).attachments().get(0).id();
        device.modify(() -> unit().messages.drafts.removeAttachment(id, removed));
        device.drafts.addFile(alice, id, file);
        assertEquals(Message.MAX_ATTACHMENTS, draft(id).attachments().size());
    }

    /**
     * Sends an empty draft and one without recipient, attaches a missing file, and
     * uses a deleted draft. Verifies that each is rejected, that the drafts are
     * kept, and that no partial messages remain.
     */
    @Test
    void invalidActionsAreRejected() throws Exception {
        FullGuid empty = device.drafts.create(alice, bob, " \n");
        FullGuid noRecipient = device.drafts.create(alice, null, "text");
        assertEquals(new Rejected(Reason.EMPTY), device.messages.sendDraft(alice, empty));
        assertEquals(new Rejected(Reason.NO_RECIPIENT), device.messages.sendDraft(alice, noRecipient));
        assertThrows(IllegalArgumentException.class,
                () -> device.drafts.addFile(alice, empty, tempDir.resolve("missing")));
        assertEquals(2, drafts().size());
        assertEquals(List.of(), outbox());

        Path file = file("a", new byte[1]);
        device.modify(() -> unit().messages.drafts.delete(empty));
        assertThrows(NoSuchElementException.class, () -> device.drafts.update(alice, empty, bob, "new"));
        assertThrows(NoSuchElementException.class, () -> device.drafts.addFile(alice, empty, file));
        assertEquals(new Rejected(Reason.DRAFT_MISSING), device.messages.sendDraft(alice, empty));
        assertEquals(List.of(noRecipient), drafts().stream().map(Draft::id).toList());
        assertFalse(device.read(() -> unit().messages.partialMessages.messages.iterator().hasNext()));
    }

    /**
     * Another device changes the recipient, then the text, and adds a file. Verifies
     * that the changes are independent of each other and of the local ones.
     */
    @Test
    void concurrentChangesAreMerged() throws Exception {
        FullGuid id = device.drafts.create(alice, bob, "text");
        FullGuid local = device.drafts.addFile(alice, id, file("local", new byte[3]));
        apply(DraftOperations.update(id, true, carol, null), null);
        assertEquals("text", text(id));
        apply(DraftOperations.update(id, false, null, describe("other text")),
                "other text".getBytes(StandardCharsets.UTF_8));
        var remote = new FullGuid(otherDevice, 1);
        apply(DraftOperations.addAttachment(id, remote, new FileAttachment("remote", "", DataPart.of(new byte[2]), 2)),
                new byte[2]);
        assertEquals("other text", text(id));
        assertEquals(carol, draft(id).recipient());
        assertEquals(List.of(local, remote), draft(id).attachments().stream().map(DraftAttachment::id).toList());
        apply(DraftOperations.update(id, true, null, null), null);
        assertNull(draft(id).recipient());
    }

    /**
     * Another device sends a draft with two files, not knowing that one of them was
     * removed, that the draft was deleted, and using a file which was added after
     * the deletion. Verifies that the message is sent with all files.
     */
    @Test
    void draftDeletedConcurrentlyIsSent() throws Exception {
        device.modify(() -> TestSyncUnits.addParticipant(unit(), otherDevice));
        FullGuid id = device.drafts.create(alice, bob, "text");
        FullGuid first = device.drafts.addFile(alice, id, file("first", new byte[] { 1 }));
        var firstFile = draftFile(id);
        device.modify(() -> unit().messages.drafts.removeAttachment(id, first));
        device.modify(() -> unit().messages.drafts.delete(id));
        var second = new FullGuid(otherDevice, 1);
        var secondFile = new FileAttachment("second", "", DataPart.of(new byte[] { 2, 3 }), 3);
        apply(DraftOperations.addAttachment(id, second, secondFile), new byte[] { 2, 3 });
        assertEquals(List.of(), drafts());
        assertEquals(2, storedAttachments());

        applySend(id, bob, "sent", List.of(firstFile, secondFile), List.of(first, second));
        assertEquals(List.of("sent"), outbox().stream().map(Message::textPreview).toList());
        device.read(() -> {
            var key = new MessageKey(alice, id);
            assertArrayEquals(new byte[] { 1 }, unit().messages.readContent(MessageBox.OUTGOING, key, 2, 0, 10));
            assertArrayEquals(new byte[] { 2, 3 }, unit().messages.readContent(MessageBox.OUTGOING, key, 3, 0, 10));
            return null;
        });
        assertEquals(0, storedAttachments());
    }

    /**
     * Another device changes, extends and sends a draft which has been sent already.
     * Verifies that only the first message exists, and that no draft or attachment
     * comes back.
     */
    @Test
    void sentDraftCannotBeChanged() {
        FullGuid id = device.drafts.create(alice, bob, "text");
        device.messages.sendDraft(alice, id);
        apply(DraftOperations.update(id, true, carol, describe("changed")), "changed".getBytes(StandardCharsets.UTF_8));
        apply(DraftOperations.addAttachment(id, new FullGuid(otherDevice, 1),
                new FileAttachment("a", "", DataPart.of(new byte[1]), 2)),
                new byte[1]);
        applySend(id, carol, "changed", List.of(), List.of());
        assertEquals(List.of("text"), outbox().stream().map(Message::textPreview).toList());
        assertEquals(bob, outbox().get(0).recipient());
        assertEquals(List.of(), drafts());
        assertEquals(0, storedAttachments());
        assertEquals(new Rejected(Reason.DRAFT_MISSING), device.messages.sendDraft(alice, id));
    }

    /**
     * Applies operations which are not possible: creating an existing draft,
     * changing missing ones, and messages whose files are missing, belong to
     * another draft or do not match the attachment. Verifies that none of them has
     * an effect.
     */
    @Test
    void impossibleOperationsAreIgnored() throws Exception {
        FullGuid id = device.drafts.create(alice, bob, "text");
        FullGuid other = device.drafts.create(alice, bob, "other");
        FullGuid attachment = device.drafts.addFile(alice, id, file("a", new byte[1]));
        FullGuid otherAttachment = device.drafts.addFile(alice, other, file("a", new byte[1]));
        var file = draftFile(id);
        var before = drafts();

        apply(DraftOperations.create(id, null, describe("")), new byte[0]); // exists already
        apply(DraftOperations.removeAttachment(new FullGuid(otherDevice, 2)), null);
        apply(DraftOperations.delete(new FullGuid(otherDevice, 1)), null);
        applySend(id, bob, "text", List.of(file), List.of());
        applySend(id, bob, "text", List.of(file), List.of(new FullGuid(otherDevice, 2)));
        applySend(id, bob, "text", List.of(file), List.of(otherAttachment));
        applySend(id, bob, "text", List.of(new FileAttachment("b", file.mediaType(), file.content(), 2)),
                List.of(attachment));
        var changed = new FileAttachment("a", file.mediaType(), DataPart.of(new byte[] { 1 }), 2);
        applySend(id, bob, "text", List.of(changed), List.of(attachment)); // other content
        applySend(id, bob, "text", List.of(), List.of(attachment));
        assertEquals(before, drafts());
        assertEquals(List.of(), outbox());

        applySend(id, bob, "text", List.of(file), List.of(attachment));
        assertEquals(1, outbox().size());
        checkStorage();
    }

    /**
     * Records operations without the text or file they describe, with one of the
     * wrong length, with data they do not describe, and with a description without
     * hash. Verifies that each is rejected and nothing is changed.
     */
    @Test
    void operationsWithWrongDataPartsAreRejected() {
        FullGuid id = device.drafts.create(alice, bob, "text");
        int operations = operationCount();
        var before = drafts();
        var newId = new FullGuid(otherDevice, 1);
        var text = describe("other");
        var file = new FileAttachment("a", "", DataPart.of(new byte[2]), 2);
        var key = device.modify(() -> unit().messages.partialMessages.nextKey());
        device.modify(() -> unit().messages.partialMessages.write(key, 1, 0, new byte[1], 0));
        var create = DraftOperations.create(newId, null, text);
        var update = DraftOperations.update(id, false, null, text);
        var attach = DraftOperations.addAttachment(id, newId, file);
        for (var operation : List.of(create, update, attach)) {
            assertRejected(operation, null);
            assertRejected(operation, key);
        }
        assertRejected(DraftOperations.update(id, true, carol, null), key);
        assertRejected(DraftOperations.addAttachment(id, newId, TestMessages.invite("a")), key);
        assertRejected(DraftOperations.delete(id), key);
        assertRejected(ProfileSyncUnitOperationProto.newBuilder()
                .setDraftCreate(DraftCreateOperationProto.newBuilder().setId(newId.toProto())).build().toByteString(),
                key);
        assertEquals(operations, operationCount());
        assertEquals(before, drafts());
    }

    private void assertRejected(ByteString operation, MessageKey content) {
        // caught inside of the modification, as an exception would block the device
        device.modify(() -> {
            assertThrows(IllegalArgumentException.class, () -> unit().messages.drafts.record(operation, content));
        });
    }

    /**
     * Verifies that a draft to oneself with a file arrives in the inbox and the
     * sent messages.
     */
    @Test
    void draftToOneself() throws Exception {
        FullGuid id = device.drafts.create(alice, alice, "note");
        device.drafts.addFile(alice, id, file("a", new byte[] { 7 }));
        Message message = TestMessages.send(device, alice, id);
        for (var box : MessageBox.values())
            assertArrayEquals(new byte[] { 7 },
                    device.read(() -> unit().messages.readContent(box, message.key(), 2, 0, 10)));
        checkStorage();
    }
}
