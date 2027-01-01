package com.github.ruediste.p2psync.sharing;

import com.github.ruediste.p2psync.proto.Sharing.SharedUnitRoleProto;

/** What a member of a folder or an album can do. Each role includes the previous ones. */
public enum SharedUnitRole {
    /** Can read the files, or view and save the photos. */
    VIEWER(SharedUnitRoleProto.VIEWER),
    /** Can change files, or add photos, and delete the own ones. */
    EDITOR(SharedUnitRoleProto.EDITOR),
    /** Can change the members, and delete all photos. */
    MANAGER(SharedUnitRoleProto.MANAGER);

    private final SharedUnitRoleProto proto;

    SharedUnitRole(SharedUnitRoleProto proto) {
        this.proto = proto;
    }

    public SharedUnitRoleProto toProto() {
        return proto;
    }

    /** @throws IllegalArgumentException if the role is unknown */
    public static SharedUnitRole fromProto(SharedUnitRoleProto proto) {
        for (var role : values()) {
            if (role.proto == proto)
                return role;
        }
        throw new IllegalArgumentException("Unknown role " + proto);
    }

    /** For the user, in a list of members. */
    public String label(SharedUnitType type) {
        String change = type == SharedUnitType.ALBUM ? "can add" : "can change";
        return switch (this) {
            case VIEWER -> "can view";
            case EDITOR -> change;
            case MANAGER -> change + " and invite";
        };
    }

    /** Continues a sentence starting with a person. */
    public String description(SharedUnitType type) {
        boolean album = type == SharedUnitType.ALBUM;
        String view = album ? "can view and save the photos" : "can view the files";
        String change = album ? "can view and save the photos, and add own ones" : "can view and change the files";
        return switch (this) {
            case VIEWER -> view;
            case EDITOR -> change;
            case MANAGER -> change + ", and invite others";
        };
    }

    public boolean canWrite() {
        return this != VIEWER;
    }
}
