package com.github.ruediste.p2psync.folder;

import com.github.ruediste.p2psync.proto.SharedFolder.SharedFolderRoleProto;

/** What a member of a folder can do. Each role includes the previous ones. */
public enum SharedFolderRole {
    /** Can read the files. */
    VIEWER(SharedFolderRoleProto.VIEWER),
    /** Can change files. */
    EDITOR(SharedFolderRoleProto.EDITOR),
    /** Can change the members. */
    MANAGER(SharedFolderRoleProto.MANAGER);

    private final SharedFolderRoleProto proto;

    SharedFolderRole(SharedFolderRoleProto proto) {
        this.proto = proto;
    }

    public SharedFolderRoleProto toProto() {
        return proto;
    }

    /** @throws IllegalArgumentException if the role is unknown */
    public static SharedFolderRole fromProto(SharedFolderRoleProto proto) {
        for (var role : values()) {
            if (role.proto == proto)
                return role;
        }
        throw new IllegalArgumentException("Unknown role " + proto);
    }

    /** For the user, in a list of members. */
    public String label() {
        return switch (this) {
            case VIEWER -> "can view";
            case EDITOR -> "can change";
            case MANAGER -> "can change and invite";
        };
    }

    /** Continues a sentence starting with a person. */
    public String description() {
        return switch (this) {
            case VIEWER -> "can view the files";
            case EDITOR -> "can view and change the files";
            case MANAGER -> "can view and change the files, and invite others";
        };
    }

    public boolean canWrite() {
        return this != VIEWER;
    }
}
