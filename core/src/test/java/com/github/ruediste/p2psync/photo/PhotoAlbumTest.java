package com.github.ruediste.p2psync.photo;

import static com.github.ruediste.p2psync.photo.TestPhotos.hash;
import static com.github.ruediste.p2psync.photo.TestPhotos.isStored;
import static com.github.ruediste.p2psync.photo.TestPhotos.photo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.NetworkConfig;
import com.github.ruediste.p2psync.device.TestDevices;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.photo.PhotoAlbumService.Album;
import com.github.ruediste.p2psync.photo.PhotoContentStore.Kind;
import com.github.ruediste.p2psync.photo.PhotoService.AddObserver;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo.State;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.sharing.SharedUnitRole;
import com.github.ruediste.p2psync.sharing.SharedUnitType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/** Tests sharing albums between the devices of several people, connected by the network. */
@Tag("integration") // most of the tests take longer than a second
class PhotoAlbumTest {
    @TempDir
    Path tempDir;

    private final List<Device> devices = new ArrayList<>();
    private Device a;
    private Device b;
    private ProfileId alice;
    private ProfileId bob;
    private FullGuid album;

    @BeforeEach
    void setUp() {
        a = start("a", PhotoKeep.ALL);
        b = start("b", PhotoKeep.NONE);
        alice = a.createProfile("Alice");
        bob = b.createProfile("Bob");
        TestPhotos.add(a, alice, photo(1), 1);
        TestPhotos.add(a, alice, photo(2), 2);
        album = a.albums.create(alice, "Trip");
        a.albums.addFromLibrary(alice, album, List.of(hash(photo(1))));
        connect();
    }

    @AfterEach
    void tearDown() {
        for (var device : devices) {
            assertNull(device.haltedBy());
            String path = device.databaseFile().toString();
            device.close();
            var storage = new DataStorage();
            TestDevices.registerRoots(storage);
            var report = StorageCheck.check(storage, path);
            assertTrue(report.isOk(), () -> "Storage errors: " + report.errors);
        }
    }

    private Device start(String name, PhotoKeep keep) {
        var device = new Device();
        devices.add(device);
        device.photoContents.setSource(new TestPhotos.TestSource());
        device.photoContents.setDisk(() -> 100_000_000_000L, () -> 100_000_000_000L);
        device.photos.setDefaultKeep(keep);
        device.start(tempDir.resolve(name + ".db").toString());
        device.startNetwork(NetworkConfig.loopback());
        return device;
    }

    private void connect() {
        for (var device : devices) {
            for (var other : devices) {
                if (device != other)
                    device.network().peerFound(other.network().self());
            }
        }
    }

    private static void waitFor(String description, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 15_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout: " + description);
            Thread.sleep(5);
        }
    }

    private static SharedUnitInvitation invite(Device device, ProfileId profile) {
        return device.read(() -> device.profileSyncUnit(profile).messages.inbox(null, 10)).stream()
                .flatMap(message -> message.message().attachments().stream())
                .filter(InviteAttachment.class::isInstance).map(attachment -> ((InviteAttachment) attachment).invite())
                .findFirst().orElse(null);
    }

    private void join(Device device, ProfileId profile, SharedUnitRole role) throws InterruptedException {
        a.albums.invite(alice, album, profile, role, "");
        waitFor("the invitation", () -> invite(device, profile) != null);
        assertEquals(SharedUnitType.ALBUM, invite(device, profile).type());
        assertThrows(IllegalArgumentException.class, () -> device.folders.accept(profile, invite(device, profile)));
        device.albums.accept(profile, invite(device, profile));
        waitFor("joining", () -> state(device, profile) == State.AVAILABLE);
        // it is only possible to make changes once the profile has been recorded
        waitFor("taking part", () -> device.read(() -> device.findAlbum(album).isParticipating(profile)
                && device.findAlbum(album).canRecord()));
    }

    private State state(Device device, ProfileId profile) {
        return device.albums.list(profile).stream().filter(info -> info.id().equals(album)).findFirst()
                .map(info -> info.state()).orElse(null);
    }

    private PhotoCollection album(ProfileId profile) {
        return PhotoCollection.album(profile, album);
    }

    private static final AddObserver OBSERVER = new AddObserver() {
        @Override
        public void progress(int completed, boolean waiting) {
        }

        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    /**
     * Shares one of two photos. Verifies that the other person sees only this one, that the
     * full file is only transferred when saving it, and is then stored in both the library and
     * the backup of this person, using the hash of the received file. Then verifies that a photo added by this person
     * arrives at the first one, without being added to the library there.
     */
    @Test
    void photosAreShared() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        assertEquals("Trip", b.albums.list(bob).get(0).label());
        assertEquals(1, b.photos.timeline(album(bob)).size());
        assertEquals(0, b.photos.timeline(bob).size());
        var photo = b.photos.get(album(bob), hash(photo(1)));
        assertEquals(alice, photo.addedBy());
        assertNotNull(b.photos.thumbnail(album(bob), photo.id()));
        assertNotNull(b.photos.displayPreview(album(bob), photo));
        assertFalse(isStored(b, photo.fullHash()));
        assertEquals(List.of(photo.id()), b.albums.notInLibrary(bob, album));

        assertEquals(List.of(AddResult.ADDED), b.albums.saveToLibrary(bob, album, List.of(photo.id()), OBSERVER));
        assertArrayEquals(photo(1), b.photoContents.fullFile(photo.fullHash()).read(0, 10_000));
        assertEquals(bob, b.photos.get(bob, photo.fullHash()).addedBy());
        assertFalse(b.read(() -> b.photoContentStore().isHeld(album, photo.fullHash(), Kind.FULL)));
        assertEquals(List.of(AddResult.PRESENT), b.albums.saveToLibrary(bob, album, List.of(photo.id()), OBSERVER));
        assertEquals(List.of(), b.albums.notInLibrary(bob, album));

        b.photos.add(album(bob), List.of(TestPhotos.file(photo(3), 3)));
        waitFor("the photo of bob", () -> isStored(a, hash(photo(3))));
        assertEquals(2, a.photos.timeline(album(alice)).size());
        assertEquals(2, a.photos.timeline(alice).size());
    }

    /**
     * The album is shared with a viewer. Verifies that nothing can be added, and that the
     * other photos of the library, and everything after the removal of the member, are not
     * supplied.
     */
    @Test
    void accessIsLimited() throws Exception {
        join(b, bob, SharedUnitRole.VIEWER);
        assertThrows(IllegalStateException.class,
                () -> b.photos.add(album(bob), List.of(TestPhotos.file(photo(3), 3))));
        // the album does not contain it
        var secret = a.photos.get(alice, hash(photo(2)));
        assertNull(b.photos.displayPreview(album(bob), secret));
        assertNull(b.network().photos.retrieveFullFile(b.read(() -> b.findAlbum(album)), secret, new PhotoTransferService.TransferObserver() {
            @Override
            public boolean isStopped() {
                return false;
            }

            @Override
            public void received(long bytes) {
            }
        }));
        a.albums.removeMember(alice, album, bob);
        var photo = b.photos.get(album(bob), hash(photo(1)));
        assertNull(b.photos.displayPreview(album(bob), photo));
        waitFor("the exclusion", () -> state(b, bob) == State.EXCLUDED);
        // what has been received remains
        assertNotNull(b.photos.thumbnail(album(bob), photo.id()));
    }

    /**
     * Bob, whose device is the only one with the full files of two photos, is removed from the
     * album. Verifies that exactly these are reported before, also if Bob's device cannot be
     * reached, that one can be saved then, and that the other one is reported as not
     * available anymore afterwards, instead of suggesting to try again. Finally, the album can be removed.
     */
    @Test
    void photosOfRemovedMember() throws Exception {
        // does not retrieve the photos of others
        a.photos.setKeep(alice, PhotoKeep.IMPORTED);
        waitFor("the setting", () -> a.read(() -> a.findAlbum(album).keep()) == PhotoKeep.IMPORTED);
        join(b, bob, SharedUnitRole.EDITOR);
        b.photos.add(album(bob), List.of(TestPhotos.file(photo(3), 3), TestPhotos.file(photo(4), 4)));
        var saved = hash(photo(3));
        var notSaved = hash(photo(4));
        waitFor("the photos of bob", () -> a.photos.timeline(album(alice)).size() == 3);
        assertEquals(List.of(notSaved, saved), a.albums.onlyFromMember(alice, album, bob));
        assertEquals(List.of(hash(photo(1))), b.albums.onlyFromMember(bob, album, alice));

        assertEquals(List.of(AddResult.ADDED), a.albums.saveToLibrary(alice, album, List.of(saved), OBSERVER));
        assertEquals(List.of(notSaved), a.albums.onlyFromMember(alice, album, bob));
        b.stopNetwork();
        // can be tried again
        assertEquals(List.of(AddResult.FAILED), a.albums.saveToLibrary(alice, album, List.of(notSaved), OBSERVER));
        assertEquals(List.of(notSaved), a.albums.onlyFromMember(alice, album, bob));
        assertTrue(a.photos.canBeSupplied(album(alice), notSaved));

        a.albums.removeMember(alice, album, bob);
        assertFalse(a.photos.canBeSupplied(album(alice), notSaved));
        assertEquals(List.of(AddResult.UNAVAILABLE, AddResult.PRESENT),
                a.albums.saveToLibrary(alice, album, List.of(notSaved, saved), OBSERVER));
        assertArrayEquals(photo(3), a.photoContents.fullFile(saved).read(0, 10_000));
        a.albums.remove(alice, album);
        waitFor("the removal", () -> a.read(() -> a.findAnyUnit(album)) == null);
        assertEquals(3, a.photos.timeline(alice).size());
    }

    /**
     * Bob adds a photo and leaves the album. Verifies that Alice, who could not be asked
     * before, is told that the photo is not available anymore.
     */
    @Test
    void photosOfMemberWhoLeft() throws Exception {
        a.photos.setKeep(alice, PhotoKeep.IMPORTED);
        waitFor("the setting", () -> a.read(() -> a.findAlbum(album).keep()) == PhotoKeep.IMPORTED);
        join(b, bob, SharedUnitRole.EDITOR);
        b.photos.add(album(bob), List.of(TestPhotos.file(photo(3), 3)));
        waitFor("the photo of bob", () -> a.photos.timeline(album(alice)).size() == 2);
        b.albums.remove(bob, album);
        waitFor("leaving", () -> a.read(() -> a.findAlbum(album).members.profiles()).equals(Set.of(alice)));
        assertEquals(List.of(AddResult.UNAVAILABLE),
                a.albums.saveToLibrary(alice, album, List.of(hash(photo(3))), OBSERVER));
    }

    /**
     * Previews are switched on for the album. Verifies that they are downloaded, and
     * remain when others are viewed.
     */
    @Test
    void previewsInAdvance() throws Exception {
        join(b, bob, SharedUnitRole.VIEWER);
        assertFalse(b.albums.isPreviewsInAdvance(album));
        b.albums.setPreviewsInAdvance(album, true);
        waitFor("the preview", () -> b.read(() -> b.photoContentStore().isHeld(album, hash(photo(1)), Kind.DISPLAY)));
    }

    /**
     * A second device of the first person joins the profile. Verifies that it joins the
     * album by itself, and keeps its photos as well as those of the library. Then the second
     * person leaves, and the first one removes the album: it disappears from all devices, while the photos of the library
     * remain and are stored once.
     */
    @Test
    void leavingAndRemoving() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        b.photos.add(album(bob), List.of(TestPhotos.file(photo(3), 3)));
        var c = start("c", PhotoKeep.ALL);
        c.importAccessKey(a.exportAccessKey(alice));
        connect();
        waitFor("the photos", () -> List.of(1, 2, 3).stream().allMatch(seed -> isStored(c, hash(photo(seed)))));
        waitFor("the album", () -> state(c, alice) == State.AVAILABLE);
        waitFor("the holdings", () -> c.read(() -> c.photoContentStore().holdings(hash(photo(1)), Kind.FULL)) == 2);

        assertThrows(IllegalArgumentException.class, () -> a.albums.remove(alice, album));
        b.albums.remove(bob, album);
        waitFor("leaving", () -> b.read(() -> b.findAnyUnit(album)) == null
                && a.read(() -> a.findAlbum(album).members.profiles()).equals(Set.of(alice)));
        waitFor("the release", () -> !b.read(() -> b.photoContentStore().heldUnits()).contains(album));
        a.albums.remove(alice, album);
        for (var device : List.of(a, c)) {
            waitFor("the removal", () -> device.read(() -> device.findAnyUnit(album)) == null);
            waitFor("the release", () -> device
                    .read(() -> device.photoContentStore().holdings(hash(photo(1)), Kind.FULL)) == 1);
            assertEquals(2, device.photos.timeline(alice).size());
        }
    }

    /**
     * Invites a person several times, who postpones the first invitation, accepts a later one, and finally removes
     * the album. Verifies which invitations are shown as open, also on another device of this person, and who the
     * owner of the album is.
     */
    @Test
    void openInvitations() throws Exception {
        assertEquals(List.of(true), a.albums.albums(alice).stream().map(Album::isOwn).toList());
        a.albums.invite(alice, album, bob, SharedUnitRole.EDITOR, "first");
        waitFor("the invitation", () -> b.albums.openInvitations(bob).size() == 1);
        var invitation = b.albums.openInvitations(bob).getFirst();
        assertEquals("Trip", invitation.invite().label());
        assertEquals("Alice", invitation.sender().name());
        b.albums.postponeInvitation(bob, album);
        assertEquals(List.of(), b.albums.openInvitations(bob));

        var c = start("c", PhotoKeep.NONE);
        c.importAccessKey(b.exportAccessKey(bob));
        connect();
        a.albums.invite(alice, album, bob, SharedUnitRole.EDITOR, "second");
        for (var device : List.of(b, c))
            waitFor("the second invitation", () -> device.localProfiles().size() == 1
                    && device.read(() -> device.findProfileSyncUnit(bob)) != null
                    && device.albums.openInvitations(bob).size() == 1);
        assertTrue(b.albums.openInvitations(bob).getFirst().receivedAtMillis() > invitation.receivedAtMillis());
        b.albums.accept(bob, invitation.invite());
        for (var device : List.of(b, c))
            waitFor("the answer", () -> device.albums.openInvitations(bob).isEmpty());
        waitFor("joining", () -> state(b, bob) == State.AVAILABLE);
        var shown = b.albums.albums(bob).getFirst();
        assertFalse(shown.isOwn());
        assertEquals("Alice", shown.owner().name());

        // only the message about an album the profile already has
        a.albums.invite(alice, album, bob, SharedUnitRole.EDITOR, "third");
        waitFor("the third message", () -> b.read(() -> b.profileSyncUnit(bob).messages.inbox(null, 10)).size() == 3);
        assertEquals(List.of(), b.albums.openInvitations(bob));
        b.albums.remove(bob, album);
        for (var device : List.of(b, c)) {
            waitFor("the removal", () -> device.albums.list(bob).isEmpty());
            assertEquals(List.of(), device.albums.openInvitations(bob));
        }
    }

    /**
     * Removes a profile which takes part in an album. Verifies that the album is left before
     * the profile and its data are removed.
     */
    @Test
    void profileIsRemoved() throws Exception {
        join(b, bob, SharedUnitRole.EDITOR);
        assertTrue(b.folders.removal(bob).passOn());
        b.folders.startRemovingProfile(bob);
        waitFor("removing the profile", () -> b.read(() -> b.allUnits().count()) == 0);
        waitFor("leaving", () -> a.read(() -> a.findAlbum(album).participants().stream()
                .filter(participant -> !participant.removing()).count()) == 1);
    }
}
