package com.github.ruediste.p2psync.sharing;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Message.SharedUnitInvitationProto;

/**
 * Invites the recipient of a message to a shared folder or an album. The sender has added
 * the recipient to the members already.
 *
 * @param label   the name the sender uses. Must not be trusted, see
 *                {@link #safeLabel()}
 * @param role    informational
 * @param members some of the members, from whose devices the folder can be joined
 */
public record SharedUnitInvitation(FullGuid folder, String label, SharedUnitRole role, Set<ProfileId> members,
        SharedUnitType type) {
    public static final int MAX_MEMBERS = 20;

    /**
     * @throws IllegalArgumentException if there are too many members, or the label
     *                                  is too long
     */
    public SharedUnitInvitation {
        Objects.requireNonNull(folder, "folder");
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(type, "type");
        members = Set.copyOf(members);
        if (members.size() > MAX_MEMBERS)
            throw new IllegalArgumentException("Too many members");
        if (label.getBytes(StandardCharsets.UTF_8).length > SharedUnitListStore.MAX_LABEL_BYTES)
            throw new IllegalArgumentException("The name of the folder is too long");
    }

    /** @throws IllegalArgumentException if it is malformed */
    public static SharedUnitInvitation fromProto(SharedUnitInvitationProto proto) {
        return new SharedUnitInvitation(FullGuid.fromProto(proto.getFolderId()), proto.getLabel(),
                SharedUnitRole.fromProto(proto.getRole()),
                proto.getMembersList().stream().map(ProfileId::fromProto).collect(Collectors.toSet()),
                SharedUnitType.fromProto(proto.getType()));
    }

    public SharedUnitInvitationProto toProto() {
        return SharedUnitInvitationProto.newBuilder().setFolderId(folder.toProto()).setLabel(label)
                .setRole(role.toProto()).setType(type.toProto())
                .addAllMembers(members.stream().sorted().map(ProfileId::toProto).toList()).build();
    }

    /** The label, if it can be used as name of a folder. */
    public String safeLabel() {
        return SharedUnitListStore.isValidLabel(label) ? label : type == SharedUnitType.ALBUM ? "Album" : "Shared folder";
    }
}
