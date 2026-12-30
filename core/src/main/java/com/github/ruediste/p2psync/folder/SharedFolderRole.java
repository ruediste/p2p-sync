package com.github.ruediste.p2psync.folder;

import java.util.Locale;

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

    /** The name shown to the user. */
    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    public boolean canWrite() {
        return this != VIEWER;
    }
}
