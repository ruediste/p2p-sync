package com.github.ruediste.p2psync.device;

import java.util.ArrayList;
import java.util.Map;
import java.util.function.Consumer;

import com.github.ruediste.p2psync.device.DeviceState.SyncUnitEntry;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.NewerVersionException;
import com.github.ruediste.p2psync.sync.SyncUnitType;

/**
 * Converts the units of a file to the current {@link SyncUnitType#stateFormat} when it is
 * opened, step by step from format to format. See {@code doc/data-storage.md}.
 */
final class StateMigrations {
    /** Up to now, there is only one format of each type. */
    static final StateMigrations DEFAULT = new StateMigrations(Map.of());

    /** Converts the state of a unit to the next format. */
    interface Step {
        /**
         * Called within a transaction. Must not change the meaning of the state.
         *
         * @param rootBlockOffset of the unit in the previous format
         * @return the one in the next format, with a single reference
         */
        long migrate(DataStorage storage, long rootBlockOffset);
    }

    /** @param format the previous one */
    record Key(SyncUnitType type, int format) {
    }

    private final Map<Key, Step> steps;

    StateMigrations(Map<Key, Step> steps) {
        this.steps = steps;
    }

    /**
     * Each step of each unit is a transaction of its own, so an interrupted migration
     * continues with the next one.
     *
     * @throws NewerVersionException if the format of any unit is not supported. Nothing has
     *                               been changed in this case
     */
    void migrate(DataStorage storage, DeviceState state, Consumer<MigrationProgress> progress) {
        var tree = state.syncUnitTree;
        tree.rootOffset = state.syncUnitMapRef.blockOffset;
        var outdated = new ArrayList<Map.Entry<FullGuid, SyncUnitEntry>>();
        for (var entry : tree) {
            SyncUnitType type = entry.value.type();
            if (entry.value.stateFormat() > type.stateFormat)
                throw new NewerVersionException("format of " + type, entry.value.stateFormat(), type.stateFormat);
            if (entry.value.stateFormat() < type.stateFormat)
                outdated.add(Map.entry(entry.key, entry.value));
        }
        for (int i = 0; i < outdated.size(); i++) {
            progress.accept(new MigrationProgress(i, outdated.size()));
            SyncUnitEntry entry = outdated.get(i).getValue();
            while (entry.stateFormat() < entry.type().stateFormat) {
                Step step = steps.get(new Key(entry.type(), entry.stateFormat()));
                if (step == null)
                    throw new IllegalStateException(
                            "The format " + entry.stateFormat() + " of " + entry.type() + " is not supported anymore");
                entry = new SyncUnitEntry(entry.type(), entry.stateFormat() + 1,
                        step.migrate(storage, entry.rootBlockOffset()));
                tree.put(outdated.get(i).getKey(), entry);
                state.syncUnitMapRef.blockOffset = tree.rootOffset;
                storage.commit();
            }
        }
    }
}
