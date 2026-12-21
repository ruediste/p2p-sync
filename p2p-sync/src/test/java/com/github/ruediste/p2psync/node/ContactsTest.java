package com.github.ruediste.p2psync.node;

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

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Sync.ContactCreateOperationProto;
import com.github.ruediste.p2psync.proto.Sync.ContactProto;
import com.github.ruediste.p2psync.proto.Sync.ContactProtoUpdate;
import com.github.ruediste.p2psync.proto.Sync.ContactUpdateOperationProto;
import com.github.ruediste.p2psync.proto.Sync.GuidProto;
import com.github.ruediste.p2psync.proto.Sync.SignedOperationProto;
import com.github.ruediste.p2psync.proto.Sync.UserSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.google.protobuf.ByteString;

/**
 * Verifies the contact list of a user: local mutations through {@link UserSyncUnit} within {@link Node#modify},
 * the signed operations they record, persistence, and the replay semantics of
 * {@link UserSyncUnit#apply(UserSyncUnitOperationProto)}.
 */
public class ContactsTest {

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
        var report = StorageCheck.check(node.storage, dbPath);
        node = new Node();
        node.start(dbPath);
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    private List<Contact> contacts() {
        return node.read(() -> node.userSyncUnit(alice).contacts());
    }

    private FullGuid create(ContactProto contact) {
        return node.modify(() -> node.userSyncUnit(alice).createContact(contact));
    }

    private void update(FullGuid id, ContactProto values) {
        node.modify(() -> node.userSyncUnit(alice).updateContact(id, values));
    }

    private void delete(FullGuid id) {
        node.modify(() -> node.userSyncUnit(alice).deleteContact(id));
    }

    private static ContactProto contact(String firstName, String lastName) {
        return ContactProto.newBuilder().setFirstName(firstName).setLastName(lastName).build();
    }

    private static UserId randomUser() {
        return NodeUserConfigs.userId(NodeUserConfigs.generate(""));
    }

    private List<SignedEntry> operations() {
        var result = new ArrayList<SignedEntry>();
        for (var entry : node.userSyncUnit(alice).operationTree)
            result.add(new SignedEntry(entry.key, entry.value));
        return result;
    }

    private record SignedEntry(TimestampP2P timestamp, SignedOperationProto operation) {
        UserSyncUnitOperationProto parse() throws Exception {
            return UserSyncUnitOperationProto.parseFrom(operation.getData());
        }
    }

    /**
     * Creates, updates and deletes contacts, restarting the node in between.
     * Verifies the contact list reflects every change after the restart, that
     * text fields are trimmed, that the contact ids are built from the node id,
     * and that the storage stays consistent.
     */
    @Test
    void contactChangesSurviveRestart() {
        var bob = create(contact(" Bob ", "Builder"));
        var carol = create(ContactProto.newBuilder().setEmail("carol@example.com").build());
        assertEquals(node.nodeId(), bob.nodeId());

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
     * Records a create, an update and a delete. Verifies that each change is
     * stored as an operation with increasing timestamps authored by this node,
     * that the signature verifies with the user's public key but not with
     * another key or another timestamp, and that the update only contains the
     * changed field.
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
            assertEquals(node.nodeId(), op.timestamp().nodeId());
            assertTrue(SignedOperations.verify(op.timestamp(), op.operation(), publicKey));
            assertFalse(SignedOperations.verify(op.timestamp(), op.operation(), otherKey));
            assertFalse(SignedOperations.verify(new TimestampP2P(op.timestamp().counter() + 100,
                    op.timestamp().nodeId()), op.operation(), publicKey));
            if (i > 0)
                assertTrue(ops.get(i - 1).timestamp().compareTo(op.timestamp()) < 0);
        }
        assertTrue(ops.get(0).parse().hasCreate());
        assertEquals(ContactProtoUpdate.newBuilder().setLastName("Builder").build(),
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
        var bob = create(contact("Bob", "").toBuilder().setUserId(Contact.toProto(dave)).build());
        int opCount = operations().size();

        assertThrows(IllegalArgumentException.class, () -> create(contact("  ", "")));
        assertThrows(IllegalArgumentException.class, () -> create(
                ContactProto.newBuilder().setUserId(Contact.toProto(alice)).build()));
        assertThrows(IllegalArgumentException.class, () -> create(
                ContactProto.newBuilder().setUserId(Contact.toProto(dave)).build()));
        assertThrows(IllegalArgumentException.class,
                () -> update(bob, ContactProto.getDefaultInstance()));
        var unknown = new FullGuid(node.nodeId(), 999);
        assertThrows(IllegalArgumentException.class, () -> update(unknown, contact("X", "")));
        assertThrows(IllegalArgumentException.class, () -> delete(unknown));

        assertEquals(opCount, operations().size());
        assertEquals(1, contacts().size());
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
        var nodeId = node.nodeId();
        var bob = new FullGuid(nodeId, 101);
        var onlyLink = new FullGuid(nodeId, 102);
        var carol = new FullGuid(nodeId, 103);

        unit.apply(createOp(bob, contact("Bob", "").toBuilder().setUserId(Contact.toProto(dave)).build()));
        unit.apply(createOp(onlyLink, ContactProto.newBuilder().setUserId(Contact.toProto(randomUser())).build()));
        unit.apply(createOp(carol, contact("Carol", "")));
        assertEquals(3, unit.contacts().size());

        // carol takes the link of bob: bob stays, unlinked
        unit.apply(updateOp(carol, ContactProtoUpdate.newBuilder().setHasUserId(true)
                .setUserId(Contact.toProto(dave)).build()));
        assertNull(unit.contact(bob).userId());
        assertEquals(dave, unit.contact(carol).userId());

        // a contact consisting only of its link is removed when the link moves
        var onlyLinkUser = unit.contact(onlyLink).userId();
        unit.apply(updateOp(bob, ContactProtoUpdate.newBuilder().setHasUserId(true)
                .setUserId(Contact.toProto(onlyLinkUser)).build()));
        assertNull(unit.contact(onlyLink));
        assertEquals(onlyLinkUser, unit.contact(bob).userId());

        // updates to a deleted contact are ignored
        unit.apply(updateOp(onlyLink, ContactProtoUpdate.newBuilder().setFirstName("Ghost").build()));
        assertNull(unit.contact(onlyLink));

        // malformed operations are ignored
        unit.apply(UserSyncUnitOperationProto.newBuilder().setCreate(ContactCreateOperationProto.newBuilder()
                .setId(GuidProto.newBuilder().setData(ByteString.copyFrom(new byte[3])))
                .setContact(contact("Bad", ""))).build());
        unit.apply(UserSyncUnitOperationProto.getDefaultInstance());
        assertEquals(2, unit.contacts().size());

        // clearing the last field removes the contact
        unit.apply(updateOp(carol, ContactProtoUpdate.newBuilder().setFirstName("").setHasUserId(true).build()));
        assertNull(unit.contact(carol));
        assertEquals(1, unit.contacts().size());
    }

    /**
     * Removes a user with contacts. Verifies its sync unit is removed from the
     * node and the storage, and the storage stays consistent.
     */
    @Test
    void removingUserRemovesSyncUnit() {
        create(contact("Bob", ""));
        var id = UserSyncUnit.syncUnitId(alice);
        assertTrue(node.nodeState.syncUnitTree.contains(id));

        node.removeUser(alice);
        restartNode();

        assertFalse(node.nodeState.syncUnitTree.contains(id));
        assertFalse(node.nodeState.syncUnits.containsKey(id));
        assertStorageConsistent();
    }

    private static UserSyncUnitOperationProto createOp(FullGuid id, ContactProto contact) {
        return UserSyncUnitOperationProto.newBuilder().setCreate(ContactCreateOperationProto.newBuilder()
                .setId(UserSyncUnit.toProto(id)).setContact(contact)).build();
    }

    private static UserSyncUnitOperationProto updateOp(FullGuid id, ContactProtoUpdate update) {
        return UserSyncUnitOperationProto.newBuilder().setUpdate(ContactUpdateOperationProto.newBuilder()
                .setId(UserSyncUnit.toProto(id)).setUpdate(update)).build();
    }
}
