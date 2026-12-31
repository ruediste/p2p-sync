package com.github.ruediste.p2psync.folder;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Message.SharedFolderInviteProto;

/**
 * Invites the recipient of a message to a shared folder or an album. The sender has added
 * the recipient to the members already.
 *
 * @param label   the name the sender uses. Must not be trusted, see
 *                {@link #safeLabel()}
 * @param role    informational
 * @param members some of the members, from whose devices the folder can be joined
 */
public record SharedFolderInvite(FullGuid folder, String label, SharedFolderRole role, Set<ProfileId> members,
        SharedUnitType type) {
    public static final int MAX_MEMBERS = 20;

    /**
     * @throws IllegalArgumentException if there are too many members, or the label
     *                                  is too long
     */
    public SharedFolderInvite {
        Objects.requireNonNull(folder, "folder");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(type, "type");
        members = Set.copyOf(members);
        if (members.size() > MAX_MEMBERS)
            throw new IllegalArgumentException("Too many members");
        if (label.getBytes(StandardCharsets.UTF_8).length > SharedFolderListStore.MAX_LABEL_BYTES)
            throw new IllegalArgumentException("The name of the folder is too long");
    }

    /** @throws IllegalArgumentException if it is malformed */
    public static SharedFolderInvite fromProto(SharedFolderInviteProto proto) {
        return new SharedFolderInvite(FullGuid.fromProto(proto.getFolderId()), proto.getLabel(),
                SharedFolderRole.fromProto(proto.getRole()),
                proto.getMembersList().stream().map(ProfileId::fromProto).collect(Collectors.toSet()),
                SharedUnitType.fromProto(proto.getType()));
    }

    public SharedFolderInviteProto toProto() {
        return SharedFolderInviteProto.newBuilder().setFolderId(folder.toProto()).setLabel(label)
                .setRole(role.toProto()).setType(type.toProto())
                .addAllMembers(members.stream().sorted().map(ProfileId::toProto).toList()).build();
    }

    /** The label, if it can be used as name of a folder. */
    public String safeLabel() {
        return SharedFolderListStore.isValidLabel(label) ? label : type == SharedUnitType.ALBUM ? "Album" : "Shared folder";
    }
}
