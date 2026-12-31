package com.github.ruediste.p2psync.sync;

import java.util.HashMap;

public enum SyncUnitType {
    PROFILE(0),
    SHARED_FOLDER(1),
    PHOTO_LIBRARY(2),
    PHOTO_ALBUM(3);

    public final int id;

    private SyncUnitType(int id) {
        this.id = id;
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
