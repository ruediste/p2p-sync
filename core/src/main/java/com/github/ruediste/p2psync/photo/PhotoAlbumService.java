package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.InboxMessage;
import com.github.ruediste.p2psync.message.Message.InviteAttachment;
import com.github.ruediste.p2psync.message.MessageCursor;
import com.github.ruediste.p2psync.photo.PhotoService.AddObserver;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.photo.PhotoTransferService.TransferObserver;
import com.github.ruediste.p2psync.profile.PersonNames;
import com.github.ruediste.p2psync.profile.PersonNames.PersonName;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.sharing.SharedSyncUnit;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.sharing.SharedUnitInvitation;
import com.github.ruediste.p2psync.sharing.SharedUnitListStore;
import com.github.ruediste.p2psync.sharing.SharedUnitService;
import com.github.ruediste.p2psync.sharing.SharedUnitType;

/**
 * The albums of the profiles of this device, see {@code doc/photos.md}. An album contains
 * copies of the entries of the library, and has members like a shared folder. The photos
 * are accessed by {@link PhotoService}.
 */
public final class PhotoAlbumService extends SharedUnitService<PhotoSyncUnit> {
    /** The number of messages read while holding the device lock. */
    private static final int INBOX_STEP = 100;
    /** Older invitations are only in the conversations. */
    private static final int MAX_INBOX_MESSAGES = 1000;

    private final PhotoService photos;

    public PhotoAlbumService(Device device, PhotoService photos) {
        super(device, SharedUnitType.ALBUM);
        this.photos = photos;
    }

    @Override
    protected SharedUnitListStore listOf(ProfileSyncUnit unit) {
        return unit.albums;
    }

    @Override
    protected PhotoSyncUnit find(FullGuid id) {
        return device.findAlbum(id);
    }

    @Override
    protected Stream<PhotoSyncUnit> all() {
        return device.allAlbums();
    }

    @Override
    protected PhotoSyncUnit createUnit(ProfileId creator) {
        return device.createAlbum(creator);
    }

    @Override
    protected void join(FullGuid id) {
        device.joinAlbum(id);
    }

    @Override
    protected Set<ProfileId> localProfiles(FullGuid id) {
        return device.albumLocalProfiles(id);
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /**
     * An album in the list.
     *
     * @param photos the number of photos which are not in the recycle bin
     * @param cover  the latest photo, {@code null} if there is none
     * @param owner  who has created it, {@link PersonNames.Kind#MYSELF} for the own albums
     */
    public record Album(SharedUnitInfo info, int photos, PhotoHash cover, PersonName owner) {
        public boolean isOwn() {
            return owner.kind() == PersonNames.Kind.MYSELF;
        }
    }

    /** The albums of a profile by name. Counts the photos, so it can take a moment. */
    public List<Album> albums(ProfileId profile) {
        return describe(profile, list(profile)).sorted(Comparator.comparing(album -> album.info.label(),
                String.CASE_INSENSITIVE_ORDER)).toList();
    }

    /** {@code null} if it is not in the list of the profile. */
    public Album album(ProfileId profile, FullGuid id) {
        return describe(profile, list(profile).stream().filter(info -> info.id().equals(id)).toList()).findFirst()
                .orElse(null);
    }

    private Stream<Album> describe(ProfileId profile, List<SharedUnitInfo> albums) {
        var owners = device.read(() -> {
            var unit = device.findProfileSyncUnit(profile);
            if (unit == null)
                return List.<PersonName>of();
            var names = new PersonNames(unit);
            return albums.stream().map(info -> names.get(SharedSyncUnit.creator(info.id()))).toList();
        });
        return IntStream.range(0, owners.size()).mapToObj(i -> {
            var info = albums.get(i);
            var timeline = photos.timeline(PhotoCollection.album(profile, info.id()));
            return new Album(info, timeline.size(), timeline.isEmpty() ? null : timeline.get(0).original(),
                    owners.get(i));
        });
    }

    // ------------------------------------------------------------------
    // Invitations
    // ------------------------------------------------------------------

    /**
     * An invitation to an album the profile has neither accepted nor postponed.
     *
     * @param receivedAtMillis when the message containing it was received
     */
    public record OpenInvitation(SharedUnitInvitation invite, PersonName sender, long receivedAtMillis) {
    }

    private record Received(SharedUnitInvitation invite, ProfileId sender, long receivedAtMillis) {
    }

    /** The invitations which are not answered yet, the last one received first. Only one for each album. */
    public List<OpenInvitation> openInvitations(ProfileId profile) {
        var received = received(profile);
        return device.read(() -> {
            var unit = device.findProfileSyncUnit(profile);
            if (unit == null || received.isEmpty())
                return List.of();
            var names = new PersonNames(unit);
            return received.values().stream()
                    .filter(invitation -> !unit.answeredInvitations.isAnswered(invitation.invite.folder(),
                            invitation.receivedAtMillis) && !unit.blocked.contains(invitation.sender)
                            && !isAccepted(profile, invitation.invite))
                    .map(invitation -> new OpenInvitation(invitation.invite, names.get(invitation.sender),
                            invitation.receivedAtMillis))
                    .toList();
        });
    }

    /** The last invitation to each album, among the last messages of the inbox. */
    private Map<FullGuid, Received> received(ProfileId profile) {
        var result = new LinkedHashMap<FullGuid, Received>();
        MessageCursor position = null;
        for (int count = 0; count < MAX_INBOX_MESSAGES; count += INBOX_STEP) {
            var before = position;
            var step = device.read(() -> {
                var unit = device.findProfileSyncUnit(profile);
                return unit == null ? List.<InboxMessage>of() : unit.messages.inbox(before, INBOX_STEP);
            });
            for (var message : step) {
                for (var attachment : message.message().attachments()) {
                    if (attachment instanceof InviteAttachment invitation
                            && invitation.invite().type() == SharedUnitType.ALBUM)
                        result.putIfAbsent(invitation.invite().folder(), new Received(invitation.invite(),
                                message.message().sender(), message.receivedAtMillis()));
                }
            }
            if (step.size() < INBOX_STEP)
                break;
            position = MessageCursor.of(step.get(step.size() - 1));
        }
        return result;
    }

    /**
     * Does not show the invitations to an album in the list of the albums anymore, on all devices of the
     * profile. They can still be accepted in the conversation, and a later one is shown again.
     */
    public void postponeInvitation(ProfileId profile, FullGuid album) {
        device.modify(() -> answered(profile, album));
    }

    @Override
    protected void answered(ProfileId profile, FullGuid id) {
        var invitation = received(profile).get(id);
        if (invitation != null)
            device.profileSyncUnit(profile).answeredInvitations.answer(id, invitation.receivedAtMillis);
    }

    // ------------------------------------------------------------------
    // Copies
    // ------------------------------------------------------------------

    /**
     * An album containing some of the photos of the library.
     *
     * @param photos    their ids in the album
     * @param mayDelete whether the profile may delete all of them there
     */
    public record Containing(SharedUnitInfo album, List<PhotoHash> photos, boolean mayDelete) {
    }

    /** The albums which contain photos of the library. */
    public List<Containing> containing(ProfileId profile, List<PhotoHash> originals) {
        var result = new ArrayList<Containing>();
        for (var info : list(profile)) {
            if (info.state() != SharedUnitInfo.State.AVAILABLE)
                continue;
            var contained = device.read(() -> {
                var album = find(info.id());
                var library = device.findLibrary(profile);
                return album == null || library == null ? List.<PhotoHash>of()
                        : originals.stream().map(library.photos::entry).filter(Objects::nonNull)
                                .flatMap(entry -> counterparts(album, PhotoEntry.of(entry)).stream()).distinct().toList();
            });
            if (!contained.isEmpty())
                result.add(new Containing(info, contained, contained.stream()
                        .allMatch(photo -> photos.mayModify(PhotoCollection.album(profile, info.id()), photo))));
        }
        return result;
    }

    /** The same photo in another unit, except in its recycle bin. */
    private static List<PhotoHash> counterparts(PhotoSyncUnit unit, PhotoEntry photo) {
        return Stream.concat(Stream.ofNullable(unit.photos.entry(photo.id())),
                unit.photos.entriesOf(photo.fullHash()).stream()).filter(entry -> !entry.hasDeletion())
                .map(entry -> PhotoEntry.of(entry).id()).distinct().toList();
    }

    /** The photos of an album which are not in the library of the profile, the latest first. */
    public List<PhotoHash> notInLibrary(ProfileId profile, FullGuid album) {
        var timeline = photos.timeline(PhotoCollection.album(profile, album));
        return device.read(() -> {
            var unit = find(album);
            var library = device.findLibrary(profile);
            return unit == null || library == null ? List.of()
                    : timeline.stream().map(PhotoStore.Position::original).filter(original -> {
                        var entry = unit.photos.get(original);
                        return entry != null && counterparts(library, entry).isEmpty();
                    }).toList();
        });
    }

    /**
     * The photos which cannot be retrieved anymore once a member has been removed, as only the
     * devices of this member have the full files. Without those in the library of the profile.
     * They should be {@link #saveToLibrary saved} before. The latest first.
     */
    public List<PhotoHash> onlyFromMember(ProfileId profile, FullGuid album, ProfileId member) {
        return device.read(() -> {
            var unit = find(album);
            var library = device.findLibrary(profile);
            return unit == null ? List.of() : unit.onlyFrom(member).stream().filter(original -> library == null
                    || counterparts(library, PhotoEntry.of(unit.photos.entry(original))).isEmpty()).toList();
        });
    }

    // ------------------------------------------------------------------
    // Changes
    // ------------------------------------------------------------------

    /**
     * Adds photos of the library to an album. They are neither copied nor retrieved. See
     * {@link PhotoService#add} for files.
     *
     * @throws IllegalStateException if the profile may not do this
     */
    public void addFromLibrary(ProfileId profile, FullGuid album, List<PhotoHash> originals) {
        photos.imports.addFromLibrary(PhotoCollection.album(profile, album), originals);
    }

    /**
     * Copies photos of an album to the library of the profile. Retrieves the full files if
     * necessary, so this can take long.
     *
     * @return the results in the order of the photos, until it was cancelled.
     *         {@link AddResult#FAILED} if no reachable device has the full file,
     *         {@link AddResult#UNAVAILABLE} if trying again cannot help
     */
    public List<AddResult> saveToLibrary(ProfileId profile, FullGuid album, List<PhotoHash> originals,
            AddObserver observer) {
        var collection = PhotoCollection.album(profile, album);
        var results = new ArrayList<AddResult>();
        for (var original : originals) {
            if (observer.isCancelled())
                break;
            observer.progress(results.size(), false);
            results.add(saveToLibrary(collection, original, observer));
        }
        return results;
    }

    private AddResult saveToLibrary(PhotoCollection album, PhotoHash original, AddObserver observer) {
        var photo = photos.get(album, original);
        if (photo == null)
            return AddResult.FAILED;
        try (var file = photos.fullFile(album, photo, new TransferObserver() {
            @Override
            public boolean isStopped() {
                return observer.isCancelled();
            }

            @Override
            public void received(long bytes) {
                // only the photos are counted
            }
        })) {
            if (file == null)
                return photos.canBeSupplied(album, original) ? AddResult.FAILED : AddResult.UNAVAILABLE;
        } catch (IOException e) {
            return AddResult.NO_SPACE;
        }
        return photos.imports.addToLibrary(album.profile(), photo);
    }

    // ------------------------------------------------------------------
    // Settings of this device
    // ------------------------------------------------------------------

    /** Whether the display previews are downloaded in advance. */
    public boolean isPreviewsInAdvance(FullGuid album) {
        return device.read(() -> device.photoSources().settings(album).previews() != PhotoPreviews.OFF);
    }

    public void setPreviewsInAdvance(FullGuid album, boolean inAdvance) {
        device.modify(() -> {
            require(album);
            device.photoSources().setSettings(album, device.photoSources().settings(album)
                    .withPreviews(inAdvance ? PhotoPreviews.ALL : PhotoPreviews.OFF));
        });
    }

    // ------------------------------------------------------------------
    // Devices
    // ------------------------------------------------------------------

    /** Also records what this device keeps, which is decided by the libraries. */
    @Override
    public void update() {
        super.update();
        if (device.haltedBy() != null || device.isClosed())
            return;
        while (device.read(() -> device.allAlbums().anyMatch(unit -> nextChange(unit) != null)))
            device.modify(() -> device.allAlbums().map(this::nextChange).filter(Objects::nonNull).toList()
                    .forEach(Runnable::run));
    }

    /** {@code null} if there is nothing to be done. */
    private Runnable nextChange(PhotoSyncUnit unit) {
        if (!unit.canRecord())
            return null;
        var profiles = unit.participatingProfiles().stream().sorted().toList();
        PhotoKeep keep = null;
        for (var profile : profiles) {
            var library = device.findLibrary(profile);
            // what the user has chosen is not known yet
            if (library == null || library.isExcluded() || library.holdings.device(library.participantId) == null)
                continue;
            if (keep == null || library.keep().compareTo(keep) > 0)
                keep = library.keep();
        }
        if (keep == null)
            return null;
        var recorded = unit.holdings.device(unit.participantId);
        var profileParticipant = profileParticipant(profiles.get(0));
        var recordedParticipant = unit.holdings.profileParticipant(unit.participantId);
        if (recorded == null || unit.keep() != keep
                || profileParticipant != null && !profileParticipant.equals(recordedParticipant)) {
            var next = keep;
            return () -> unit.setDevice(next, recorded != null && recorded.getNoSpace(),
                    profileParticipant == null ? recordedParticipant : profileParticipant);
        }
        // the user only removes a lost device from the profile
        for (var participant : unit.participants()) {
            var other = unit.holdings.profileParticipant(participant.id());
            if (participant.local() || participant.removing() || other == null)
                continue;
            for (var profile : profiles) {
                var profileUnit = device.findProfileSyncUnit(profile);
                if (profileUnit != null && !profileUnit.isExcluded() && profileUnit.isRemoved(other)
                        && new HashSet<>(participant.profiles()).equals(Set.of(profile))
                        && unit.canChangeParticipant(participant.id(), profile))
                    return () -> unit.removeParticipant(participant.id(), profile);
            }
        }
        return null;
    }

    private ParticipantId profileParticipant(ProfileId profile) {
        var unit = device.findProfileSyncUnit(profile);
        return unit == null || unit.isExcluded() ? null : unit.participantId;
    }
}
