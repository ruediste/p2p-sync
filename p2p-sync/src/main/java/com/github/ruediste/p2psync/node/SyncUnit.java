package com.github.ruediste.p2psync.node;

import java.util.Optional;

public class SyncUnit {
    public final SyncUnitType type;

    public SyncUnit(SyncUnitType type) {
        this.type = type;
    }

    public Optional<Long> save(SaveArgs args) {
        return Optional.empty();
    }
}
