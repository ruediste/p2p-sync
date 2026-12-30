package com.github.ruediste.p2psync.folder;

import java.util.Locale;

import com.github.ruediste.p2psync.proto.Folder.FolderRoleProto;

/** What a member of a folder can do. Each role includes the previous ones. */
public enum FolderRole {
    /** Can read the files. */
    READER(FolderRoleProto.READER),
    /** Can change files. */
    WRITER(FolderRoleProto.WRITER),
    /** Can change the members. */
    MANAGER(FolderRoleProto.MANAGER);

    private final FolderRoleProto proto;

    FolderRole(FolderRoleProto proto) {
        this.proto = proto;
    }

    public FolderRoleProto toProto() {
        return proto;
    }

    /** @throws IllegalArgumentException if the role is unknown */
    public static FolderRole fromProto(FolderRoleProto proto) {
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
        return this != READER;
    }
}
