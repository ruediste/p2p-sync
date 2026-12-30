package com.github.ruediste.p2psync.sync;

import java.util.Optional;

public class SyncUnit {
    public final SyncUnitType type;

    public SyncUnit(SyncUnitType type) {
        this.type = type;
    }

    /** Whether the unit has been modified since it was last saved. */
    public boolean hasUnsavedChanges() {
        return false;
    }

    public Optional<Long> save(SaveArgs args) {
        return Optional.empty();
    }
}
