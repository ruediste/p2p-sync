package com.github.ruediste.p2psync.sharing;

import com.github.ruediste.p2psync.proto.Message.SharedUnitTypeProto;

/** What can be shared with other people by making them members. */
public enum SharedUnitType {
    FOLDER(SharedUnitTypeProto.SHARED_UNIT_FOLDER),
    /** An album of photos. */
    ALBUM(SharedUnitTypeProto.SHARED_UNIT_ALBUM);

    private final SharedUnitTypeProto proto;

    SharedUnitType(SharedUnitTypeProto proto) {
        this.proto = proto;
    }

    public SharedUnitTypeProto toProto() {
        return proto;
    }

    /** @throws IllegalArgumentException if the type is unknown */
    public static SharedUnitType fromProto(SharedUnitTypeProto proto) {
        for (var type : values()) {
            if (type.proto == proto)
                return type;
        }
        throw new IllegalArgumentException("Unknown type " + proto);
    }
}
