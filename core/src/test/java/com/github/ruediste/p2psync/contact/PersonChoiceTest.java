package com.github.ruediste.p2psync.contact;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.contact.PersonChoice.Person;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.proto.Contact.ContactProto;

/** Tests which people are offered when choosing one, their order, and the search. */
class PersonChoiceTest {
    @TempDir
    Path tempDir;

    private Device device;
    private ProfileId alice;

    @BeforeEach
    void setUp() {
        device = new Device();
        device.start(tempDir.resolve("device.db").toString());
        alice = device.createProfile("Alice");
    }

    @AfterEach
    void tearDown() {
        device.close();
    }

    private static ProfileId newProfile() {
        return ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
    }

    private ProfileId addContact(String name) {
        var id = newProfile();
        device.modify(() -> device.profileSyncUnit(alice).contacts.add(new ContactCode(id, name)));
        return id;
    }

    private void write(ProfileId person) throws InterruptedException {
        Thread.sleep(2); // the conversations are ordered by time
        device.messages.sendDraft(alice, device.drafts.create(alice, person, "Hello"));
    }

    private List<String> recipients() {
        return device.read(() -> PersonChoice.recipients(device.profileSyncUnit(alice), "Myself (notes)")).stream()
                .map(Person::name).toList();
    }

    private static boolean matches(String text, String name) {
        return new PersonSearch(text).matches(name);
    }

    /**
     * Searches for parts of names. Verifies that all words have to occur, in any order, and that
     * case and accents do not matter, neither in the name nor in the search text.
     */
    @Test
    void allWordsHaveToOccur() {
        assertTrue(matches("", "Bob"));
        assertTrue(new PersonSearch(" \t").isEmpty());
        assertTrue(matches("  mül  ANN ", "Anna Müller"));
        assertFalse(matches("anna meier", "Anna Müller"));
        assertTrue(matches("muller", "Anna Müller"));
        assertTrue(matches("Müller", "Anna Muller"));
        assertTrue(matches("mu\u0308ller", "Anna M\u00FCller"));
        assertTrue(matches("strasse", "Jan Straße"));
        assertTrue(matches("soren lukasz", "Łukasz Sørensen"));
        assertTrue(matches("ΝΙΚΟΣ", "Νίκος"));
        assertTrue(matches("νικοσ", "Νίκος"));
        assertTrue(matches("ilker", "İlker"));
        assertEquals(List.of("Anna", "Joanna"), new PersonSearch("anna").filter(List.of("Anna", "Bob", "Joanna"),
                name -> name));
    }

    /**
     * Writes to some of the contacts and to somebody who is not in the contacts. Verifies that the
     * latest conversations are first, followed by the owner and the others by name, and that
     * neither the stranger nor a contact without a contact code is offered.
     */
    @Test
    void recentPeopleAreFirst() throws Exception {
        var anna = addContact("Anna");
        addContact("bob");
        var carol = addContact("Carol");
        addContact("Dora");
        device.modify(() -> device.profileSyncUnit(alice).contacts
                .create(ContactProto.newBuilder().setFirstName("No code").build()));
        assertEquals(List.of("Myself (notes)", "Anna", "bob", "Carol", "Dora"), recipients());

        write(anna);
        write(alice);
        write(carol);
        write(newProfile());
        assertEquals(List.of("Carol", "Anna", "Myself (notes)", "bob", "Dora"), recipients());
    }

    /** Writes to many contacts. Verifies that the number of recent people is limited. */
    @Test
    void recentPeopleAreLimited() throws Exception {
        for (int i = 1; i <= 7; i++)
            write(addContact("Person " + i));
        assertEquals(List.of("Person 7", "Person 6", "Person 5", "Person 4", "Person 3", "Myself (notes)", "Person 1",
                "Person 2"), recipients());
    }

    /** Verifies that members cannot be invited again, and that the owner is not offered. */
    @Test
    void membersAreNotOfferedForInvitation() throws Exception {
        var anna = addContact("Anna");
        var bob = addContact("Bob");
        var carol = addContact("Carol");
        write(carol);
        assertEquals(List.of(new Person(carol, "Carol"), new Person(bob, "Bob")), device.read(() -> PersonChoice
                .invitees(device.profileSyncUnit(alice), Set.of(alice, anna))));
    }
}
