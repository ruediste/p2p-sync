package com.github.ruediste.p2psync.contact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.node.Node;
import com.github.ruediste.p2psync.node.NodeState;
import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.proto.Contact.ContactCreateOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Contact.ContactUpdateOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactUpdateProto;
import com.github.ruediste.p2psync.proto.Unit.SignedOperationProto;
import com.github.ruediste.p2psync.proto.User.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.PartsHasher;
import com.github.ruediste.p2psync.sync.SignedOperations;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.github.ruediste.p2psync.user.NodeUserConfigs;
import com.github.ruediste.p2psync.user.UserSyncUnit;
import com.google.protobuf.ByteString;

/**
 * Verifies the contact list of a user: local mutations through
 * {@link UserSyncUnit} within {@link Node#modify}, the signed operations they
 * record, persistence, and the replay semantics of {@link TestSyncUnits#apply}.
 */
public class ContactsTest {
    /**
     * Only used to locate the data parts of an operation, which contacts do not
     * have.
     */
    private static final TimestampP2P OPERATION_TIME = new TimestampP2P(1,
            AuthorId.generate());

    @TempDir
    Path tempDir;

    private String dbPath;
    private Node node;
    private UserId alice;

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

    private void assertStorageConsistent() {
        node.close();
        // creating a node state registers the root handles required by the check
        var storage = new DataStorage();
        new NodeState(storage);
        var report = StorageCheck.check(storage, dbPath);
        node = new Node();
        node.start(dbPath);
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    private AuthorId authorId() {
        return node.userSyncUnit(alice).authorId;
    }

    private List<Contact> contacts() {
        return node.read(() -> node.userSyncUnit(alice).contacts.list());
    }

    private FullGuid create(ContactProto contact) {
        return node.modify(() -> node.userSyncUnit(alice).contacts.create(contact));
    }

    private void update(FullGuid id, ContactProto values) {
        node.modify(() -> node.userSyncUnit(alice).contacts.update(id, values));
    }

    private void delete(FullGuid id) {
        node.modify(() -> node.userSyncUnit(alice).contacts.delete(id));
    }

    private static ContactProto contact(String firstName, String lastName) {
        return ContactProto.newBuilder().setFirstName(firstName).setLastName(lastName).build();
    }

    private static UserId randomUser() {
        return NodeUserConfigs.userId(NodeUserConfigs.generate(""));
    }

    /** All operations but the first one, which adds the node to the unit. */
    private List<SignedEntry> operations() {
        var result = new ArrayList<SignedEntry>();
        for (var entry : node.userSyncUnit(alice).operations)
            result.add(new SignedEntry(entry.timestamp(), entry.operation()));
        return result.subList(1, result.size());
    }

    private record SignedEntry(TimestampP2P timestamp, SignedOperationProto operation) {
        UserSyncUnitOperationProto parse() throws Exception {
            return UserSyncUnitOperationProto.parseFrom(operation.getData());
        }
    }

    /**
     * Creates, updates and deletes contacts, restarting the node in between.
     * Verifies the contact list reflects every change after the restart, that
     * text fields are trimmed, that the contact ids are built from the author id,
     * and that the storage stays consistent.
     */
    @Test
    void contactChangesSurviveRestart() {
        var bob = create(contact(" Bob ", "Builder"));
        var carol = create(ContactProto.newBuilder().setEmail("carol@example.com").build());
        assertEquals(authorId(), bob.authorId());

        restartNode();
        var contacts = contacts();
        assertEquals(List.of("Bob Builder", "carol@example.com"),
                contacts.stream().map(Contact::displayName).toList());
        assertEquals(bob, contacts.get(0).id());

        update(bob, contacts.get(0).data().toBuilder().setPhone("123").build());
        delete(carol);
        restartNode();

        contacts = contacts();
        assertEquals(1, contacts.size());
        assertEquals("123", contacts.get(0).data().getPhone());
        assertEquals("Bob", contacts.get(0).data().getFirstName());
        assertStorageConsistent();
    }

    /**
     * Records a create, an update and a delete. Verifies that each change is stored
     * as an operation with increasing timestamps of the author id of the unit, that
     * the signature verifies with the user's public key but not with another key or
     * another timestamp, and that the update only contains the changed field.
     */
    @Test
    void operationsAreSignedAndMinimal() throws Exception {
        var bob = create(contact("Bob", ""));
        update(bob, contact("Bob", "Builder"));
        update(bob, contact("Bob", "Builder")); // no change: no operation
        delete(bob);

        var ops = operations();
        assertEquals(3, ops.size());
        var publicKey = NodeUserConfigs.publicKey(node.userConfigurations().get(0));
        var otherKey = NodeUserConfigs.publicKey(NodeUserConfigs.generate(""));
        for (int i = 0; i < ops.size(); i++) {
            var op = ops.get(i);
            assertEquals(authorId(), op.timestamp().authorId());
            var list = node.userSyncUnit(alice).operations;
            assertTrue(list.verify(op.timestamp(), publicKey));
            assertFalse(list.verify(op.timestamp(), otherKey));
            byte[] contentHash = new PartsHasher().addPart(op.operation().getData().toByteArray()).finish();
            var signature = op.operation().getSignature();
            assertTrue(SignedOperations.verify(op.timestamp(), contentHash, signature, publicKey));
            assertFalse(SignedOperations.verify(new TimestampP2P(op.timestamp().counter() + 100,
                    op.timestamp().authorId()), contentHash, signature, publicKey));
            if (i > 0)
                assertTrue(ops.get(i - 1).timestamp().compareTo(op.timestamp()) < 0);
        }
        assertTrue(ops.get(0).parse().hasCreate());
        assertEquals(ContactUpdateProto.newBuilder().setLastName("Builder").build(),
                ops.get(1).parse().getUpdate().getUpdate());
        assertTrue(ops.get(2).parse().hasDelete());
    }

    /**
     * Attempts invalid local mutations: an empty contact, a contact linked to
     * the owner, a second contact linked to an already linked user, clearing the
     * last field, and changing an unknown contact. Verifies each is rejected
     * without recording an operation.
     */
    @Test
    void invalidLocalMutationsAreRejected() {
        var dave = randomUser();
        var bob = create(contact("Bob", "").toBuilder().setUserId(dave.toProto()).build());
        int opCount = operations().size();

        assertThrows(IllegalArgumentException.class, () -> create(contact("  ", "")));
        assertThrows(IllegalArgumentException.class, () -> create(
                ContactProto.newBuilder().setUserId(alice.toProto()).build()));
        assertThrows(IllegalArgumentException.class, () -> create(
                ContactProto.newBuilder().setUserId(dave.toProto()).build()));
        assertThrows(IllegalArgumentException.class,
                () -> update(bob, ContactProto.getDefaultInstance()));
        var unknown = new FullGuid(authorId(), 999);
        assertThrows(IllegalArgumentException.class, () -> update(unknown, contact("X", "")));
        assertThrows(IllegalArgumentException.class, () -> delete(unknown));

        assertEquals(opCount, operations().size());
        assertEquals(1, contacts().size());
    }

    /**
     * Changes a contact while the user is editing it, starting with the previous
     * values. Verifies that only the fields changed by the user are updated, and
     * that the contact cannot be updated after it was deleted.
     */
    @Test
    void onlyEditedFieldsAreUpdated() {
        var bob = create(contact("Bob", "Old").toBuilder().setEmail("old").build());
        var shown = contacts().get(0).data();
        update(bob, shown.toBuilder().setLastName("New").setEmail("theirs").build());
        node.modify(() -> node.userSyncUnit(alice).contacts.update(bob, shown,
                shown.toBuilder().setFirstName(" Robert ").setEmail("mine").build()));
        assertEquals(contact("Robert", "New").toBuilder().setEmail("mine").build(), contacts().get(0).data());

        delete(bob);
        assertThrows(IllegalArgumentException.class, () -> node.modify(
                () -> node.userSyncUnit(alice).contacts.update(bob, shown, contact("Robert", ""))));
    }

    /**
     * Applies operations directly, as replay would. Verifies the conflict rules:
     * assigning a user id already used by another contact unlinks the other
     * contact; a contact left without fields by the unlinking is removed; updates
     * to deleted contacts and malformed operations are ignored; and an update
     * clearing the last field removes the contact.
     */
    @Test
    void replayResolvesConflicts() {
        var unit = node.userSyncUnit(alice);
        var dave = randomUser();
        var authorId = authorId();
        var bob = new FullGuid(authorId, 101);
        var onlyLink = new FullGuid(authorId, 102);
        var carol = new FullGuid(authorId, 103);

        TestSyncUnits.apply(unit, OPERATION_TIME,
                createOp(bob, contact("Bob", "").toBuilder().setUserId(dave.toProto()).build()));
        TestSyncUnits.apply(unit, OPERATION_TIME,
                createOp(onlyLink, ContactProto.newBuilder().setUserId(randomUser().toProto()).build()));
        TestSyncUnits.apply(unit, OPERATION_TIME, createOp(carol, contact("Carol", "")));
        assertEquals(3, unit.contacts.list().size());

        // carol takes the link of bob: bob stays, unlinked
        TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(carol, ContactUpdateProto.newBuilder().setHasUserId(true)
                .setUserId(dave.toProto()).build()));
        assertNull(unit.contacts.get(bob).userId());
        assertEquals(dave, unit.contacts.get(carol).userId());

        // a contact consisting only of its link is removed when the link moves
        var onlyLinkUser = unit.contacts.get(onlyLink).userId();
        TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(bob, ContactUpdateProto.newBuilder().setHasUserId(true)
                .setUserId(onlyLinkUser.toProto()).build()));
        assertNull(unit.contacts.get(onlyLink));
        assertEquals(onlyLinkUser, unit.contacts.get(bob).userId());

        // updates to a deleted contact are ignored
        TestSyncUnits.apply(unit, OPERATION_TIME,
                updateOp(onlyLink, ContactUpdateProto.newBuilder().setFirstName("Ghost").build()));
        assertNull(unit.contacts.get(onlyLink));

        // malformed operations are ignored
        TestSyncUnits.apply(unit, OPERATION_TIME,
                UserSyncUnitOperationProto.newBuilder().setCreate(ContactCreateOperationProto.newBuilder()
                        .setId(GuidProto.newBuilder().setData(ByteString.copyFrom(new byte[3])))
                        .setContact(contact("Bad", ""))).build());
        TestSyncUnits.apply(unit, OPERATION_TIME, UserSyncUnitOperationProto.getDefaultInstance());
        assertEquals(2, unit.contacts.list().size());

        // clearing the last field removes the contact
        TestSyncUnits.apply(unit, OPERATION_TIME,
                updateOp(carol, ContactUpdateProto.newBuilder().setFirstName("").setHasUserId(true).build()));
        assertNull(unit.contacts.get(carol));
        assertEquals(1, unit.contacts.list().size());
    }

    private static UserSyncUnitOperationProto createOp(FullGuid id, ContactProto contact) {
        return UserSyncUnitOperationProto.newBuilder().setCreate(ContactCreateOperationProto.newBuilder()
                .setId(id.toProto()).setContact(contact)).build();
    }

    private static UserSyncUnitOperationProto updateOp(FullGuid id, ContactUpdateProto update) {
        return UserSyncUnitOperationProto.newBuilder().setUpdate(ContactUpdateOperationProto.newBuilder()
                .setId(id.toProto()).setUpdate(update)).build();
    }

    /**
     * A contact with all text fields at their maximum size, using a character of
     * two bytes.
     */
    private static ContactProto largestContact() {
        String text = "\u00e4".repeat(Contact.MAX_FIELD_BYTES / 2);
        return ContactProto.newBuilder().setFirstName(text).setLastName(text).setEmail(text).setPhone(text)
                .setNotes("\u00e4".repeat(Contact.MAX_NOTES_BYTES / 2)).build();
    }

    /**
     * For each text field, an update setting only this field to one byte more than
     * possible.
     */
    private static List<ContactUpdateProto> tooLongUpdates() {
        String text = "n".repeat(Contact.MAX_FIELD_BYTES + 1);
        return List.of(
                ContactUpdateProto.newBuilder().setFirstName(text).build(),
                ContactUpdateProto.newBuilder().setLastName(text).build(),
                ContactUpdateProto.newBuilder().setEmail(text).build(),
                ContactUpdateProto.newBuilder().setPhone(text).build(),
                ContactUpdateProto.newBuilder().setNotes("n".repeat(Contact.MAX_NOTES_BYTES + 1)).build());
    }

    /**
     * Creates several contacts with all fields at the maximum size and linked to a
     * user, so the blocks of the tree have to be split. Then creates and updates
     * contacts with a single field which is one byte longer. Verifies that only the
     * latter are rejected, without recording an operation, and that the storage is
     * consistent.
     */
    @Test
    void sizeOfFieldsIsLimited() {
        for (int i = 0; i < 20; i++)
            create(largestContact().toBuilder().setUserId(randomUser().toProto()).build());
        var bob = create(contact("Bob", ""));
        int opCount = operations().size();

        for (var update : tooLongUpdates()) {
            var values = Contact.apply(contact("Bob", ""), update);
            assertThrows(IllegalArgumentException.class, () -> create(values));
            assertThrows(IllegalArgumentException.class, () -> update(bob, values));
        }

        assertEquals(opCount, operations().size());
        assertEquals(21, contacts().size());
        assertStorageConsistent();
    }

    /**
     * Applies updates which set each field of a contact to its maximum size, as if
     * they were authored concurrently by several nodes, once in the reverse order.
     * Verifies that all of them survive. Then applies creates and updates with a
     * field which is too long, and verifies that they are ignored, including the
     * other changes they contain.
     */
    @Test
    void replayedFieldsAreLimitedIndividually() {
        var expected = largestContact();
        var updates = List.of(
                ContactUpdateProto.newBuilder().setFirstName(expected.getFirstName()).build(),
                ContactUpdateProto.newBuilder().setLastName(expected.getLastName()).build(),
                ContactUpdateProto.newBuilder().setEmail(expected.getEmail()).build(),
                ContactUpdateProto.newBuilder().setPhone(expected.getPhone()).build(),
                ContactUpdateProto.newBuilder().setNotes(expected.getNotes()).build());
        var bob = new FullGuid(authorId(), 101);
        var carol = new FullGuid(authorId(), 102);
        var unknown = new FullGuid(authorId(), 103);

        node.modify(() -> {
            var unit = node.userSyncUnit(alice);
            TestSyncUnits.apply(unit, OPERATION_TIME, createOp(bob, contact("Bob", "")));
            TestSyncUnits.apply(unit, OPERATION_TIME, createOp(carol, contact("Carol", "")));
            updates.forEach(update -> TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(bob, update)));
            updates.reversed().forEach(update -> TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(carol, update)));
            assertEquals(expected, unit.contacts.get(bob).data());
            assertEquals(expected, unit.contacts.get(carol).data());

            for (var update : tooLongUpdates()) {
                var withLink = update.toBuilder().setHasUserId(true).setUserId(randomUser().toProto()).build();
                TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(bob, withLink));
                TestSyncUnits.apply(unit, OPERATION_TIME,
                        createOp(unknown, Contact.apply(ContactProto.getDefaultInstance(), withLink)));
            }
            assertEquals(expected, unit.contacts.get(bob).data());
            assertNull(unit.contacts.get(unknown));
        });
        assertStorageConsistent();
    }
}
