package com.github.ruediste.p2psync.sharing;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.folder.SharedFolderService;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.message.SendResult;
import com.github.ruediste.p2psync.photo.PhotoAlbumService;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.sync.Participant;

/**
 * What {@link SharedFolderService} and {@link PhotoAlbumService} have in common: the
 * list of each profile, the members, and which units this device takes part in. In the
 * following, a folder can also be an album. The methods must not be called while holding
 * the device lock.
 */
public abstract class SharedUnitService<U extends SharedSyncUnit<?>> {
    protected final Device device;
    private final SharedUnitType type;

    protected SharedUnitService(Device device, SharedUnitType type) {
        this.device = device;
        this.type = type;
    }

    // ------------------------------------------------------------------
    // Differences
    // ------------------------------------------------------------------

    protected abstract SharedUnitListStore listOf(ProfileSyncUnit unit);

    /** See {@link Device#findFolder}. */
    protected abstract U find(FullGuid id);

    /** See {@link Device#allFolders}. */
    protected abstract Stream<U> all();

    /** See {@link Device#createFolder}. */
    protected abstract U createUnit(ProfileId creator);

    /** See {@link Device#joinFolder}. */
    protected abstract void join(FullGuid id);

    /** The profiles of this device which have the unit in their list. */
    protected abstract Set<ProfileId> localProfiles(FullGuid id);

    /** Whether the unit is available on this device, if it is in the list of a profile. */
    protected boolean isSelected(FullGuid id) {
        return true;
    }

    /**
     * The profile has accepted the invitations to a unit, or removed the unit from the list.
     * Called within a modification.
     */
    protected void answered(ProfileId profile, FullGuid id) {
        // the invitations are only in the conversations
    }

    /** Makes the unit available on this device. */
    protected void select(FullGuid id) {
        // all of them are
    }

    // ------------------------------------------------------------------
    // List
    // ------------------------------------------------------------------

    /** All folders of a profile, also those which are not downloaded. */
    public List<SharedUnitInfo> list(ProfileId profile) {
        return device.read(() -> {
            var profileUnit = device.findProfileSyncUnit(profile);
            return profileUnit == null ? List.of()
                    : listOf(profileUnit).list().stream().map(folder -> info(profile, folder)).toList();
        });
    }

    private SharedUnitInfo info(ProfileId profile, SharedUnitListStore.Folder folder) {
        var unit = all().filter(candidate -> candidate.id.equals(folder.id())).findFirst().orElse(null);
        var state = state(profile, unit);
        boolean available = state == SharedUnitInfo.State.AVAILABLE;
        return new SharedUnitInfo(folder.id(), folder.label(), state, isSelected(folder.id()),
                available && unit.hasOtherParticipants(), available ? unit.members.role(profile) : null,
                available && unit.canWrite(profile), available ? unit.members.profiles().size() : 0);
    }

    /** @param unit {@code null} if the folder is not on this device */
    private static SharedUnitInfo.State state(ProfileId profile, SharedSyncUnit<?> unit) {
        if (unit == null)
            return SharedUnitInfo.State.NOT_DOWNLOADED;
        if (unit.isJoining())
            return SharedUnitInfo.State.JOINING;
        if (unit.hasLeft())
            return SharedUnitInfo.State.LEAVING;
        if (unit.isAccessRestored() && unit.needsReplacementConfirmation())
            return SharedUnitInfo.State.REPLACEABLE;
        return unit.isExcluded() || unit.members.role(profile) == null ? SharedUnitInfo.State.EXCLUDED
                : SharedUnitInfo.State.AVAILABLE;
    }

    /**
     * Creates a folder. It is always available on this device.
     *
     * @throws IllegalArgumentException if the label is not valid
     */
    public FullGuid create(ProfileId profile, String label) {
        checkLabel(label);
        return device.modify(() -> {
            var list = listOf(device.profileSyncUnit(profile));
            var unit = createUnit(profile);
            list.set(unit.id, label);
            select(unit.id);
            return unit.id;
        });
    }

    /** @throws NoSuchElementException if it is not available */
    protected U require(FullGuid id) {
        var unit = find(id);
        if (unit == null)
            throw new NoSuchElementException(type == SharedUnitType.ALBUM ? "The album is not available on this device"
                    : "The folder is not available on this device");
        return unit;
    }

    static void checkLabel(String label) {
        if (!SharedUnitListStore.isValidLabel(label))
            throw new IllegalArgumentException("The name must not be empty, too long, or contain a slash");
    }

    /**
     * Changes the label a profile sees.
     *
     * @throws IllegalArgumentException if the label is not valid
     */
    public void setLabel(ProfileId profile, FullGuid folder, String label) {
        checkLabel(label);
        device.modify(() -> {
            var list = listOf(device.profileSyncUnit(profile));
            if (list.get(folder) != null)
                list.set(folder, label);
        });
    }

    /**
     * Removes a folder from the list of a profile. All devices on which no other profile
     * has the folder remove the files. The profile is not a member afterwards.
     *
     * @throws IllegalArgumentException if the profile is the only manager, and there
     *                                  are other members
     */
    public void remove(ProfileId profile, FullGuid folder) {
        device.modify(() -> {
            var unit = find(folder);
            if (unit != null && unit.canManage(profile) && unit.members.profiles().size() > 1
                    && !unit.members.canRemove(profile, profile))
                throw new IllegalArgumentException("Make another member manager first, or remove the other members");
            listOf(device.profileSyncUnit(profile)).remove(folder);
            answered(profile, folder);
        });
    }

    // ------------------------------------------------------------------
    // Members
    // ------------------------------------------------------------------

    /**
     * The members of a folder, the profile first. Empty if it is not available on this
     * device or the
     * profile is not a member.
     */
    public List<SharedUnitMember> members(ProfileId profile, FullGuid folder) {
        return device.read(() -> {
            var unit = find(folder);
            if (unit == null || unit.isExcluded() || unit.members.role(profile) == null)
                return List.of();
            var devices = unit.participants();
            return unit.members.profiles().stream()
                    .sorted(Comparator.comparing((ProfileId member) -> !member.equals(profile))
                            .thenComparing(Comparator.naturalOrder()))
                    .map(member -> new SharedUnitMember(member, unit.members.role(member),
                            devices.stream().filter(other -> other.profiles().contains(member) && !other.removing())
                                    .map(Participant::name).toList()))
                    .toList();
        });
    }

    /** Whether a profile may change the members of a folder. */
    public boolean canManage(ProfileId profile, FullGuid folder) {
        return device.read(() -> find(folder) != null && find(folder).canManage(profile));
    }

    /**
     * Makes another profile a member, and sends a message with the invitation. An
     * existing member is only sent the message.
     *
     * @throws IllegalArgumentException if the profile may not do this
     */
    public void invite(ProfileId profile, FullGuid folder, ProfileId invited, SharedUnitRole role, String text) {
        var invite = device.modify(() -> {
            var unit = require(folder);
            var label = listOf(device.profileSyncUnit(profile)).get(folder).label();
            if (!unit.canManage(profile))
                throw new IllegalArgumentException("Only a manager can invite others");
            if (unit.members.role(invited) == null)
                unit.setMember(profile, invited, role);
            // the sender is always contained
            var members = Stream.concat(Stream.of(profile), unit.members.profiles().stream()
                    .filter(member -> !member.equals(profile) && !member.equals(invited)).sorted())
                    .limit(SharedUnitInvitation.MAX_MEMBERS).collect(Collectors.toSet());
            return new SharedUnitInvitation(folder, label, unit.members.role(invited), members, type);
        });
        var draft = device.drafts.create(profile, invited, text);
        device.drafts.addInvite(profile, draft, invite);
        if (!(device.messages.sendDraft(profile, draft) instanceof SendResult.Sent))
            throw new IllegalStateException("The invitation could not be sent");
    }

    /** Whether the folder is in the list of the profile, and still accessible. */
    public boolean isAccepted(ProfileId profile, SharedUnitInvitation invite) {
        return list(profile).stream().anyMatch(folder -> folder.id().equals(invite.folder())
                && folder.state() != SharedUnitInfo.State.EXCLUDED
                && folder.state() != SharedUnitInfo.State.REPLACEABLE);
    }

    /**
     * Whether this device has been removed from a folder, and has a copy with changes
     * nobody has received. The copy is only replaced after calling
     * {@link #replaceCopy}.
     */
    public boolean needsReplacementConfirmation(FullGuid folder) {
        return device.read(() -> {
            var unit = find(folder);
            return unit != null && unit.needsReplacementConfirmation();
        });
    }

    /**
     * Agrees to replace the copy of a removed device as soon as the profile is a member.
     * The changes nobody has received are lost.
     */
    public void replaceCopy(FullGuid folder) {
        device.modify(() -> {
            var unit = find(folder);
            if (unit != null)
                unit.confirmReplacement();
        });
        device.foldersChanged.trigger(device);
    }

    /**
     * Adds the folder to the list of the profile, and downloads it to this device. See
     * {@link #needsReplacementConfirmation}, which should be checked before.
     */
    public void accept(ProfileId profile, SharedUnitInvitation invite) {
        if (invite.type() != type)
            throw new IllegalArgumentException("Not an invitation of this type");
        device.modify(() -> {
            var list = listOf(device.profileSyncUnit(profile));
            var existing = list.get(invite.folder());
            list.set(invite.folder(), existing == null ? invite.safeLabel() : existing.label(), invite.members());
            select(invite.folder());
            answered(profile, invite.folder());
        });
        // if this device has been excluded, it joins again when it contacts the others
        device.foldersChanged.trigger(device);
    }

    /** @throws IllegalArgumentException if the profile may not do this */
    public void setRole(ProfileId profile, FullGuid folder, ProfileId member, SharedUnitRole role) {
        device.modify(() -> {
            var unit = require(folder);
            if (unit.members.role(member) == null)
                throw new IllegalArgumentException("Not a member anymore");
            unit.setMember(profile, member, role);
        });
    }

    /**
     * Removes another member. The devices of the member keep the files, but do not
     * get any further changes.
     *
     * @throws IllegalArgumentException if the profile may not do this
     */
    public void removeMember(ProfileId profile, FullGuid folder, ProfileId member) {
        device.modify(() -> {
            var unit = require(folder);
            if (unit.members.role(member) != null)
                unit.removeMember(profile, member);
        });
    }

    // ------------------------------------------------------------------
    // Joining and leaving
    // ------------------------------------------------------------------

    /**
     * Joins the units to be downloaded, and leaves the others. Called whenever something
     * has changed.
     */
    public void update() {
        if (device.haltedBy() != null || device.isClosed() || !device.read(() -> applyChanges(false)))
            return;
        device.modify(() -> applyChanges(true));
        device.foldersChanged.trigger(device);
    }

    /**
     * @param change whether to make the changes, or only to check whether there are
     *               any
     */
    protected boolean applyChanges(boolean change) {
        boolean changes = false;
        var wanted = new HashSet<FullGuid>();
        boolean complete = true;
        for (var profile : device.localProfiles()) {
            if (profile.config().getRemoving())
                continue;
            var unit = device.findProfileSyncUnit(profile.id());
            if (unit == null)
                complete = false; // its folders are not known yet
            else
                listOf(unit).list().stream().map(SharedUnitListStore.Folder::id).filter(this::isSelected)
                        .forEach(wanted::add);
        }
        for (FullGuid id : wanted) {
            // if it is still being left, it is joined again afterwards
            if (device.findAnyUnit(id) != null)
                continue;
            changes = true;
            if (change)
                join(id);
        }
        for (FullGuid id : wanted) {
            if (find(id) != null)
                changes |= updateProfiles(find(id), change);
        }
        if (complete)
            for (var unit : all().filter(unit -> !wanted.contains(unit.id)).toList())
                changes |= leave(unit, change);
        return changes;
    }

    /**
     * Updates which profiles of this device take part in a folder, while there is at
     * least one.
     */
    private boolean updateProfiles(SharedSyncUnit<?> unit, boolean change) {
        if (!unit.isActive())
            return false;
        var profiles = unit.participantProfiles(unit.participantId);
        var localProfiles = localProfiles(unit.id).stream()
                .filter(profile -> unit.members.role(profile) != null).collect(Collectors.toSet());
        boolean changes = false;
        for (var profile : localProfiles) {
            if (profiles.contains(profile) || isRemoving(profile))
                continue;
            changes = true;
            if (change)
                unit.addParticipantProfile(profile);
        }
        // only somebody who is not a member anymore still has the folder in the list
        if (localProfiles.isEmpty())
            return leave(unit, change);
        if (!profiles.stream().anyMatch(localProfiles::contains))
            return changes; // continues once the operations above have been recorded
        for (var profile : profiles) {
            if (localProfiles.contains(profile))
                continue;
            if (unit.accessKey(profile) != null && device.findProfileSyncUnit(profile) == null)
                continue; // the folders of the profile are not known yet
            changes = true;
            if (!change)
                continue;
            // the profile has either removed the folder, or has been removed from this device
            if (unit.accessKey(profile) != null && unit.canRemoveMember(profile, profile))
                unit.removeMember(profile, profile);
            else
                unit.removeParticipantProfile(profile);
        }
        return changes;
    }

    /** Ends the membership of the profiles which have removed the folder. */
    private static void removeMembers(SharedSyncUnit<?> unit) {
        for (var profile : unit.participantProfiles(unit.participantId)) {
            if (unit.accessKey(profile) != null && unit.canRemoveMember(profile, profile))
                unit.removeMember(profile, profile);
        }
    }

    private boolean leave(SharedSyncUnit<?> unit, boolean change) {
        var localProfiles = localProfiles(unit.id).stream()
                .filter(profile -> unit.isJoining() || unit.members.role(profile) != null).collect(Collectors.toSet());
        // Removed from all lists, so the other devices remove it as well. They would wait
        // for each other
        boolean deleted = localProfiles.isEmpty()
                && unit.members.profiles().stream().allMatch(profile -> unit.accessKey(profile) != null);
        if (unit.isJoining() || unit.isExcluded() || deleted) {
            if (change)
                device.removeUnitData(unit.id);
        } else if (!unit.isActive())
            return false; // has left, or has been removed and joins again
        else if (unit.hasOtherParticipants()) {
            if (change) {
                if (localProfiles.isEmpty())
                    removeMembers(unit);
                if (!unit.hasLeft())
                    unit.leave();
            }
        } else if (localProfiles.stream().allMatch(this::isRemoving)) {
            if (change)
                device.removeUnitData(unit.id);
        } else if (change)
            // the other devices have left concurrently, this is the only copy
            select(unit.id);
        return true;
    }

    private boolean isRemoving(ProfileId profile) {
        return device.localProfiles().stream()
                .anyMatch(local -> local.config().getRemoving() && local.id().equals(profile));
    }
}
