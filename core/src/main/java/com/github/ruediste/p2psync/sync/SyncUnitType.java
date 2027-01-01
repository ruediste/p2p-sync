package com.github.ruediste.p2psync.sync;

import java.util.HashMap;

/**
 * The kinds of sync units. For the versions, see {@code doc/core-concepts.md#versions}.
 */
public enum SyncUnitType {
    PROFILE(0, 1, 1),
    SHARED_FOLDER(1, 1, 1),
    PHOTO_LIBRARY(2, 1, 1),
    PHOTO_ALBUM(3, 1, 1);

    public final int id;

    /**
     * The highest unit version the application supports. Has to be increased whenever the
     * result of applying operations changes.
     */
    public final int supportedVersion;

    /**
     * The format in which the state of a unit is stored and sent to joining devices. Has to
     * be increased whenever this changes, without changing the meaning of the state.
     */
    public final int stateFormat;

    private SyncUnitType(int id, int supportedVersion, int stateFormat) {
        this.id = id;
        this.supportedVersion = supportedVersion;
        this.stateFormat = stateFormat;
    }

    private static HashMap<Integer, SyncUnitType> idMap = new HashMap<>();
    static {
        for (SyncUnitType type : values()) {
            idMap.put(type.id, type);
        }
    }

    public static SyncUnitType fromId(int id) {
        return idMap.get(id);
    }
}
