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

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.profile.DeviceProfileConfigs;
import com.github.ruediste.p2psync.profile.ProfileSignatures;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Common.GuidProto;
import com.github.ruediste.p2psync.proto.Contact.ContactCreateOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;
import com.github.ruediste.p2psync.proto.Contact.ContactUpdateOperationProto;
import com.github.ruediste.p2psync.proto.Contact.ContactUpdateProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.proto.Unit.SignedOperationProto;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.sync.SignedOperations;
import com.github.ruediste.p2psync.sync.TestSyncUnits;
import com.google.protobuf.ByteString;

/**
 * Verifies the contact list of a profile: local mutations through
 * {@link ProfileSyncUnit} within {@link Device#modify}, the signed operations they
 * record, persistence, and the replay semantics of {@link TestSyncUnits#apply}.
 */
public class ContactsTest {
    /**
     * Only used to locate the data parts of an operation, which contacts do not
     * have.
     */
    private static final TimestampP2P OPERATION_TIME = new TimestampP2P(1,
            ParticipantId.generate());

    @TempDir
    Path tempDir;

    private String dbPath;
    private Device device;
    private ProfileId alice;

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

    private void assertStorageConsistent() {
        device.close();
        // creating a device state registers the root handles required by the check
        var storage = new DataStorage();
        new DeviceState(storage);
        var report = StorageCheck.check(storage, dbPath);
        device = new Device();
        device.start(dbPath);
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    private ParticipantId participantId() {
        return device.profileSyncUnit(alice).participantId;
    }

    private List<Contact> contacts() {
        return device.read(() -> device.profileSyncUnit(alice).contacts.list());
    }

    private FullGuid create(ContactProto contact) {
        return device.modify(() -> device.profileSyncUnit(alice).contacts.create(contact));
    }

    private void update(FullGuid id, ContactProto values) {
        device.modify(() -> device.profileSyncUnit(alice).contacts.update(id, values));
    }

    private void delete(FullGuid id) {
        device.modify(() -> device.profileSyncUnit(alice).contacts.delete(id));
    }

    private static ContactProto contact(String firstName, String lastName) {
        return ContactProto.newBuilder().setFirstName(firstName).setLastName(lastName).build();
    }

    private static ProfileId randomProfile() {
        return DeviceProfileConfigs.profileId(DeviceProfileConfigs.generate(""));
    }

    /** All operations but the first one, which adds the device to the unit. */
    /** Without those adding the device, and recording its units. */
    private List<SignedEntry> operations() {
        var result = new ArrayList<SignedEntry>();
        for (var entry : device.profileSyncUnit(alice).operations)
            result.add(new SignedEntry(entry.timestamp(), entry.operation()));
        return result.subList(2, result.size());
    }

    private record SignedEntry(TimestampP2P timestamp, SignedOperationProto operation) {
        ProfileSyncUnitOperationProto parse() throws Exception {
            return ProfileSyncUnitOperationProto.parseFrom(operation.getData());
        }
    }

    /**
     * Creates, updates and deletes contacts, restarting the device in between.
     * Verifies the contact list reflects every change after the restart, that
     * text fields are trimmed, that the contact ids are built from the participant id,
     * and that the storage stays consistent.
     */
    @Test
    void contactChangesSurviveRestart() {
        var bob = create(contact(" Bob ", "Builder"));
        var carol = create(ContactProto.newBuilder().setEmail("carol@example.com").build());
        assertEquals(participantId(), bob.participantId());

        restartDevice();
        var contacts = contacts();
        assertEquals(List.of("Bob Builder", "carol@example.com"),
                contacts.stream().map(Contact::displayName).toList());
        assertEquals(bob, contacts.get(0).id());

        update(bob, contacts.get(0).data().toBuilder().setPhone("123").build());
        delete(carol);
        restartDevice();

        contacts = contacts();
        assertEquals(1, contacts.size());
        assertEquals("123", contacts.get(0).data().getPhone());
        assertEquals("Bob", contacts.get(0).data().getFirstName());
        assertStorageConsistent();
    }

    /**
     * Records a create, an update and a delete. Verifies that each change is stored
     * as an operation with increasing timestamps of the participant id of the unit, that
     * the signature verifies with the profile's public key but not with another key or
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
        var otherKey = DeviceProfileConfigs.publicKey(DeviceProfileConfigs.generate(""));
        for (int i = 0; i < ops.size(); i++) {
            var op = ops.get(i);
            assertEquals(participantId(), op.timestamp().participantId());
            assertTrue(SignedOperations.verify(op.timestamp(), op.operation()));
            assertEquals(alice, SignedOperations.profile(op.operation()));
            assertFalse(SignedOperations.verify(op.timestamp(),
                    op.operation().toBuilder().setProfilePublicKey(ProfileSignatures.toProto(otherKey)).build()));
            assertFalse(SignedOperations.verify(new TimestampP2P(op.timestamp().counter() + 100,
                    op.timestamp().participantId()), op.operation()));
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
     * the owner, a second contact linked to an already linked profile, clearing the
     * last field, and changing an unknown contact. Verifies each is rejected
     * without recording an operation.
     */
    @Test
    void invalidLocalMutationsAreRejected() {
        var dave = randomProfile();
        var bob = create(contact("Bob", "").toBuilder().setProfileId(dave.toProto()).build());
        int opCount = operations().size();

        assertThrows(IllegalArgumentException.class, () -> create(contact("  ", "")));
        assertThrows(IllegalArgumentException.class, () -> create(
                ContactProto.newBuilder().setProfileId(alice.toProto()).build()));
        assertThrows(IllegalArgumentException.class, () -> create(
                ContactProto.newBuilder().setProfileId(dave.toProto()).build()));
        assertThrows(IllegalArgumentException.class,
                () -> update(bob, ContactProto.getDefaultInstance()));
        var unknown = new FullGuid(participantId(), 999);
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
        device.modify(() -> device.profileSyncUnit(alice).contacts.update(bob, shown,
                shown.toBuilder().setFirstName(" Robert ").setEmail("mine").build()));
        assertEquals(contact("Robert", "New").toBuilder().setEmail("mine").build(), contacts().get(0).data());

        delete(bob);
        assertThrows(IllegalArgumentException.class, () -> device.modify(
                () -> device.profileSyncUnit(alice).contacts.update(bob, shown, contact("Robert", ""))));
    }

    /**
     * Applies operations directly, as replay would. Verifies the conflict rules:
     * assigning a profile id already used by another contact unlinks the other
     * contact; a contact left without fields by the unlinking is removed; updates
     * to deleted contacts and malformed operations are ignored; and an update
     * clearing the last field removes the contact.
     */
    @Test
    void replayResolvesConflicts() {
        var unit = device.profileSyncUnit(alice);
        var dave = randomProfile();
        var participantId = participantId();
        var bob = new FullGuid(participantId, 101);
        var onlyLink = new FullGuid(participantId, 102);
        var carol = new FullGuid(participantId, 103);

        TestSyncUnits.apply(unit, OPERATION_TIME,
                createOp(bob, contact("Bob", "").toBuilder().setProfileId(dave.toProto()).build()));
        TestSyncUnits.apply(unit, OPERATION_TIME,
                createOp(onlyLink, ContactProto.newBuilder().setProfileId(randomProfile().toProto()).build()));
        TestSyncUnits.apply(unit, OPERATION_TIME, createOp(carol, contact("Carol", "")));
        assertEquals(3, unit.contacts.list().size());

        // carol takes the link of bob: bob stays, unlinked
        TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(carol, ContactUpdateProto.newBuilder().setHasProfileId(true)
                .setProfileId(dave.toProto()).build()));
        assertNull(unit.contacts.get(bob).profileId());
        assertEquals(dave, unit.contacts.get(carol).profileId());

        // a contact consisting only of its link is removed when the link moves
        var onlyLinkProfile = unit.contacts.get(onlyLink).profileId();
        TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(bob, ContactUpdateProto.newBuilder().setHasProfileId(true)
                .setProfileId(onlyLinkProfile.toProto()).build()));
        assertNull(unit.contacts.get(onlyLink));
        assertEquals(onlyLinkProfile, unit.contacts.get(bob).profileId());

        // updates to a deleted contact are ignored
        TestSyncUnits.apply(unit, OPERATION_TIME,
                updateOp(onlyLink, ContactUpdateProto.newBuilder().setFirstName("Ghost").build()));
        assertNull(unit.contacts.get(onlyLink));

        // malformed operations are ignored
        TestSyncUnits.apply(unit, OPERATION_TIME,
                ProfileSyncUnitOperationProto.newBuilder().setCreate(ContactCreateOperationProto.newBuilder()
                        .setId(GuidProto.newBuilder().setData(ByteString.copyFrom(new byte[3])))
                        .setContact(contact("Bad", ""))).build());
        TestSyncUnits.apply(unit, OPERATION_TIME, ProfileSyncUnitOperationProto.getDefaultInstance());
        assertEquals(2, unit.contacts.list().size());

        // clearing the last field removes the contact
        TestSyncUnits.apply(unit, OPERATION_TIME,
                updateOp(carol, ContactUpdateProto.newBuilder().setFirstName("").setHasProfileId(true).build()));
        assertNull(unit.contacts.get(carol));
        assertEquals(1, unit.contacts.list().size());
    }

    private static ProfileSyncUnitOperationProto createOp(FullGuid id, ContactProto contact) {
        return ProfileSyncUnitOperationProto.newBuilder().setCreate(ContactCreateOperationProto.newBuilder()
                .setId(id.toProto()).setContact(contact)).build();
    }

    private static ProfileSyncUnitOperationProto updateOp(FullGuid id, ContactUpdateProto update) {
        return ProfileSyncUnitOperationProto.newBuilder().setUpdate(ContactUpdateOperationProto.newBuilder()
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
     * profile, so the blocks of the tree have to be split. Then creates and updates
     * contacts with a single field which is one byte longer. Verifies that only the
     * latter are rejected, without recording an operation, and that the storage is
     * consistent.
     */
    @Test
    void sizeOfFieldsIsLimited() {
        for (int i = 0; i < 20; i++)
            create(largestContact().toBuilder().setProfileId(randomProfile().toProto()).build());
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
     * they were authored concurrently by several devices, once in the reverse order.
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
        var bob = new FullGuid(participantId(), 101);
        var carol = new FullGuid(participantId(), 102);
        var unknown = new FullGuid(participantId(), 103);

        device.modify(() -> {
            var unit = device.profileSyncUnit(alice);
            TestSyncUnits.apply(unit, OPERATION_TIME, createOp(bob, contact("Bob", "")));
            TestSyncUnits.apply(unit, OPERATION_TIME, createOp(carol, contact("Carol", "")));
            updates.forEach(update -> TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(bob, update)));
            updates.reversed().forEach(update -> TestSyncUnits.apply(unit, OPERATION_TIME, updateOp(carol, update)));
            assertEquals(expected, unit.contacts.get(bob).data());
            assertEquals(expected, unit.contacts.get(carol).data());

            for (var update : tooLongUpdates()) {
                var withLink = update.toBuilder().setHasProfileId(true).setProfileId(randomProfile().toProto()).build();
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
