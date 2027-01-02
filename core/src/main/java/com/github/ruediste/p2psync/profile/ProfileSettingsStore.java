package com.github.ruediste.p2psync.profile;

import java.util.List;

import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.proto.Reception.ProfileSettingsSetOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;

/**
 * The settings of a profile which are the same on all of its devices, in the current state
 * of the {@link ProfileSyncUnit}. The latest change wins, separately for each setting.
 */
public final class ProfileSettingsStore {
    public static final int DEFAULT_WARNING_DAYS = 7;
    public static final int MAX_WARNING_DAYS = 365;

    private static final BTreeConfig<Long, ProfileSettingsSetOperationProto> CONFIG = BTreeConfig.create(Area.META,
            KeyType.longs(), ProfileSettingsSetOperationProto.parser());
    /** There is a single entry. */
    private static final long KEY = 0;

    /** The slots of a block referencing the settings. */
    public static final class Slots {
        private final RefSlot settings;

        public Slots(SlotBlock<?> block) {
            settings = block.refSlot(CONFIG);
        }
    }

    private final ProfileSyncUnit unit;
    private final BTree<Long, ProfileSettingsSetOperationProto> settings;

    public ProfileSettingsStore(DataStorage storage, ProfileSyncUnit unit) {
        this.unit = unit;
        settings = new BTree<>(storage, CONFIG, 0);
    }

    public void load(Slots slots) {
        settings.rootOffset = slots.settings.blockOffset;
    }

    public void save(Slots slots) {
        slots.settings.blockOffset = settings.rootOffset;
    }

    /** See {@link ProfileSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(settings, key -> key == KEY && isValid(settings.get(key))));
    }

    private static boolean isValid(ProfileSettingsSetOperationProto settings) {
        return isValidWarningDays(settings.getMissingChangesWarningDays());
    }

    private static boolean isValidWarningDays(int days) {
        return days >= 0 && days <= MAX_WARNING_DAYS;
    }

    /**
     * After how many days to warn if a device is missing the changes of another one. 0 to
     * never warn.
     */
    public int missingChangesWarningDays() {
        var current = settings.get(KEY);
        return current == null || !current.hasMissingChangesWarningDays() ? DEFAULT_WARNING_DAYS
                : current.getMissingChangesWarningDays();
    }

    /**
     * See {@link #missingChangesWarningDays()}.
     *
     * @throws IllegalArgumentException if the value is negative or above
     *                                  {@link #MAX_WARNING_DAYS}
     */
    public void setMissingChangesWarningDays(int days) {
        if (!isValidWarningDays(days))
            throw new IllegalArgumentException("Invalid number of days " + days);
        if (days != missingChangesWarningDays())
            unit.record(ProfileSyncUnitOperationProto.newBuilder().setSettingsSet(
                    ProfileSettingsSetOperationProto.newBuilder().setMissingChangesWarningDays(days)).build());
    }

    /**
     * See {@link ProfileSyncUnit#apply}.
     *
     * @return false if it is another operation
     */
    boolean apply(ProfileSyncUnitOperationProto operation) {
        if (!operation.hasSettingsSet())
            return false;
        var current = settings.get(KEY);
        var changed = current == null ? ProfileSettingsSetOperationProto.newBuilder() : current.toBuilder();
        if (isValid(operation.getSettingsSet()) && operation.getSettingsSet().hasMissingChangesWarningDays())
            settings.put(KEY, changed.setMissingChangesWarningDays(
                    operation.getSettingsSet().getMissingChangesWarningDays()).build());
        return true;
    }
}
