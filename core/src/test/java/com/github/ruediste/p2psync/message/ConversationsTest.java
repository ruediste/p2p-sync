package com.github.ruediste.p2psync.message;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.contact.ContactCode;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.ConversationMessage.State;
import com.github.ruediste.p2psync.profile.PersonNames;
import com.github.ruediste.p2psync.profile.PersonNames.Kind;
import com.github.ruediste.p2psync.profile.PersonNames.PersonName;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/**
 * Tests the messages grouped by person, and the names shown for these. Whether the
 * conversations remain consistent while merging is tested by {@link MergeTest}.
 */
class ConversationsTest {
    @TempDir
    Path tempDir;

    private Device device;
    private ProfileId alice;
    private ProfileId bob;
    /** Not hosted by the device. */
    private final PrivKey carolKey = PrivKey.generate(KeyType.ED25519);
    private final ProfileId carol = ProfileId.fromPublicKey(carolKey.publicKey());

    @BeforeEach
    void setUp() {
        device = new Device();
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
        bob = device.createProfile("Bob\u202E");
    }

    @AfterEach
    void tearDown() {
        device.close();
    }

    private MessageStore messages(ProfileId profile) {
        return device.profileSyncUnit(profile).messages;
    }

    private void check() {
        device.read(() -> {
            TestMessages.checkConversations(messages(alice));
            TestMessages.checkConversations(messages(bob));
            return null;
        });
    }

    /** The texts of the messages with their state, latest first. */
    private List<String> conversation(ProfileId profile, ProfileId person) {
        return device.read(() -> messages(profile).messages(person, null, 100)).stream()
                .map(message -> message.state() + " " + message.message().textPreview()).toList();
    }

    private List<ProfileId> persons(ProfileId profile) {
        return device.read(() -> messages(profile).conversations(null, 100)).stream().map(Conversation::person)
                .toList();
    }

    /**
     * Alice and Bob write to each other, and Alice to Carol and herself. Verifies the
     * order of the conversations and messages, and the states before and after reading.
     * Then deletes messages, and verifies that a conversation disappears with the last
     * one, but not while there is a draft. The storage is checked at the end.
     */
    @Test
    void messagesAreGroupedByPerson() throws Exception {
        TestMessages.send(device, alice, carol, "to Carol");
        Thread.sleep(2); // changes the wall clock
        TestMessages.send(device, alice, bob, "Hi");
        Thread.sleep(2);
        TestMessages.send(device, bob, alice, "Hello");
        check();
        assertEquals(List.of(bob, carol), persons(alice));
        assertEquals(List.of("UNREAD Hello", "DELIVERED Hi"), conversation(alice, bob));
        assertEquals(List.of("DELIVERED Hello", "UNREAD Hi"), conversation(bob, alice));
        assertEquals(List.of("WAITING to Carol"), conversation(alice, carol));

        Thread.sleep(2);
        Message note = TestMessages.send(device, alice, alice, "note");
        assertEquals(List.of(alice, bob, carol), persons(alice));
        assertEquals(List.of("DELIVERED note"), conversation(alice, alice));
        var unread = device.read(() -> messages(alice).messages(bob, null, 1)).get(0);
        assertEquals(State.UNREAD, unread.state());
        device.modify(() -> messages(alice).markRead(unread.key()));
        assertEquals(List.of("READ Hello", "DELIVERED Hi"), conversation(alice, bob));
        check();

        Thread.sleep(2);
        var draft = device.drafts.create(alice, carol, "draft");
        assertEquals(List.of(carol, alice, bob), persons(alice));
        device.modify(() -> {
            messages(alice).deleteOutgoingMessage(note.key().messageId());
            messages(alice).deleteInboxMessage(unread.key());
            var toCarol = messages(alice).messages(carol, null, 1).get(0);
            messages(alice).deleteOutgoingMessage(toCarol.key().messageId());
        });
        assertEquals(List.of(carol, bob), persons(alice));
        check();
        device.modify(() -> messages(alice).drafts.delete(draft));
        assertEquals(List.of(bob), persons(alice));
        check();

        device.close();
        var storage = new DataStorage();
        new DeviceState(storage); // registers the root handles required by the check
        var report = StorageCheck.check(storage, tempDir.resolve("device.db").toString());
        assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
    }

    /**
     * Bob writes to Alice, who does not have him in the contacts. Verifies that the name he
     * has sent is shown without special characters, and marked. Then adds him as a contact
     * with another name, and verifies that this one is shown instead. A person who has never
     * written is shown by the ID, and Alice as herself.
     */
    @Test
    void nameOfContactTakesPrecedence() {
        TestMessages.send(device, bob, alice, "Hello");
        assertEquals(new PersonName("Bob", Kind.NOT_IN_CONTACTS), name(bob));
        assertEquals("Bob (not in contacts)", name(bob).text());
        assertEquals("Profile " + carol.hex().substring(0, 8), name(carol).name());
        assertEquals(Kind.MYSELF, name(alice).kind());

        device.modify(() -> device.profileSyncUnit(alice).contacts.add(new ContactCode(bob, "Robert")));
        assertEquals(new PersonName("Robert", Kind.CONTACT), name(bob));
        assertEquals("Robert", name(bob).text());
    }

    /**
     * Receives a message with a sender name which is too long. Verifies that it is
     * rejected.
     */
    @Test
    void longSenderNameIsRejected() {
        var message = SignedMessage.create(carolKey, 1, alice, 1, "text");
        var object = MessageSignatures.sign(message.object().toBuilder().setSenderName("x".repeat(201)).build(),
                carolKey);
        assertInstanceOf(ReceiveResult.Rejected.class, device.modify(() -> messages(alice).receive(message.key(),
                MessageStore.receiveOperation(object, 1))));
    }

    private PersonName name(ProfileId person) {
        return device.read(() -> new PersonNames(device.profileSyncUnit(alice)).get(person));
    }
}
