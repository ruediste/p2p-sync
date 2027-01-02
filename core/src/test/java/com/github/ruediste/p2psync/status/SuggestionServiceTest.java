package com.github.ruediste.p2psync.status;

import static com.github.ruediste.p2psync.status.Suggestion.ADD_CONTACT;
import static com.github.ruediste.p2psync.status.Suggestion.ADD_DEVICE;
import static com.github.ruediste.p2psync.status.Suggestion.ADD_FOLDER;
import static com.github.ruediste.p2psync.status.Suggestion.BACK_UP_PHOTOS;
import static com.github.ruediste.p2psync.status.Suggestion.WRITE_MESSAGE;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.contact.ContactCode;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;

class SuggestionServiceTest {
    @TempDir
    Path tempDir;

    private static ProfileId newProfile() {
        return ProfileId.fromPublicKey(PrivKey.generate(KeyType.ED25519).publicKey());
    }

    /**
     * Does each suggested step. Verifies that it is not suggested anymore afterwards, that writing
     * a message is only suggested once there is a contact, that notes to oneself do not count as
     * a conversation, and that a device which has not received the data yet is not suggested again.
     */
    @Test
    void onlyMissingStepsAreSuggested() {
        try (Device device = new Device(); Device joining = new Device()) {
            device.start(tempDir.resolve("device.db").toString());
            joining.start(tempDir.resolve("joining.db").toString());
            var alice = device.createProfile("Alice");
            assertEquals(List.of(ADD_DEVICE, ADD_CONTACT, ADD_FOLDER, BACK_UP_PHOTOS),
                    device.suggestions.suggestions(alice));
            device.messages.sendDraft(alice, device.drafts.create(alice, alice, "A note"));
            var bob = newProfile();
            device.modify(() -> device.profileSyncUnit(alice).contacts.add(new ContactCode(bob, "Bob")));
            assertEquals(List.of(ADD_DEVICE, WRITE_MESSAGE, ADD_FOLDER, BACK_UP_PHOTOS),
                    device.suggestions.suggestions(alice));

            TestDevices.importAndJoin(joining, device.exportAccessKey(alice), device);
            assertEquals(List.of(WRITE_MESSAGE, ADD_FOLDER, BACK_UP_PHOTOS), device.suggestions.suggestions(alice));
            device.folders.create(alice, "Documents");
            assertEquals(List.of(WRITE_MESSAGE, BACK_UP_PHOTOS), device.suggestions.suggestions(alice));
            device.photos.setSettings(alice, settings -> settings.withBackup(true, Set.of("camera")));
            assertEquals(List.of(WRITE_MESSAGE), device.suggestions.suggestions(alice));
            device.drafts.create(alice, bob, "Hi");
            assertEquals(List.of(), device.suggestions.suggestions(alice));
        }
    }

    /**
     * Writes to somebody while nothing else has been done. Verifies that only the most important
     * step is suggested then, so the conversations remain visible.
     */
    @Test
    void conversationLeavesOneSuggestion() {
        try (Device device = new Device()) {
            device.start(tempDir.resolve("device.db").toString());
            var alice = device.createProfile("Alice");
            device.drafts.create(alice, newProfile(), "Hi");
            assertEquals(List.of(ADD_DEVICE), device.suggestions.suggestions(alice));
        }
    }

    /**
     * Hides the suggestions of one of two profiles. Verifies that they remain hidden after
     * restarting, that the other profile still has them, that the warning about the single
     * device remains, and that nothing is suggested before the data is available.
     */
    @Test
    void suggestionsCanBeHidden() {
        String file = tempDir.resolve("device.db").toString();
        ProfileId alice;
        try (Device device = new Device()) {
            device.start(file);
            alice = device.createProfile("Alice");
            device.suggestions.hide(alice);
            assertEquals(List.of(), device.suggestions.suggestions(alice));
        }
        try (Device device = new Device(); Device joining = new Device()) {
            device.start(file);
            assertEquals(List.of(), device.suggestions.suggestions(alice));
            assertEquals(Optional.of(new StatusHint.SingleDevice()), device.status.hint(alice, true, true, 0));
            assertEquals(4, device.suggestions.suggestions(device.createProfile("Second")).size());

            joining.start(tempDir.resolve("joining.db").toString());
            joining.importAccessKey(device.exportAccessKey(alice));
            assertEquals(List.of(), joining.suggestions.suggestions(alice));
        }
    }
}
