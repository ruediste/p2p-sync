package com.github.ruediste.p2psync.contact;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Contact.BlockOperationProto;
import com.github.ruediste.p2psync.proto.Contact.BlockedEntryProto;
import com.github.ruediste.p2psync.proto.Contact.UnblockOperationProto;
import com.github.ruediste.p2psync.proto.Profile.ProfileSyncUnitOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;

/**
 * The people whose messages are not accepted, in the current state of a
 * {@link ProfileSyncUnit}. They do not have to be contacts. See {@code doc/contacts.md}.
 */
public final class BlockedStore {
    static final int MAX_NAME_BYTES = 1000;

    private static final BTreeConfig<ProfileId, BlockedEntryProto> CONFIG = BTreeConfig.create(Area.META,
            ProfileId.KEY_TYPE, BlockedEntryProto.parser());

    /** The slots of a block referencing the list. */
    public static final class Slots {
        private final RefSlot blocked;

        public Slots(SlotBlock<?> block) {
            blocked = block.refSlot(CONFIG);
        }
    }

    /** @param name when blocking, as the contact and the messages can be deleted afterwards */
    public record Blocked(ProfileId person, String name) {
    }

    private final ProfileSyncUnit unit;
    private final BTree<ProfileId, BlockedEntryProto> blocked;

    public BlockedStore(DataStorage storage, ProfileSyncUnit unit) {
        this.unit = unit;
        blocked = new BTree<>(storage, CONFIG, 0);
    }

    public void load(Slots slots) {
        blocked.rootOffset = slots.blocked.blockOffset;
    }

    public void save(Slots slots) {
        slots.blocked.blockOffset = blocked.rootOffset;
    }

    /** See {@link ProfileSyncUnit#addChecks}. */
    public void addChecks(List<StateCheck<?>> checks) {
        checks.add(new StateCheck<>(blocked, person -> isValid(person, blocked.get(person).getName())));
    }

    private boolean isValid(ProfileId person, String name) {
        return !person.equals(unit.owner) && isValidName(name);
    }

    private static boolean isValidName(String name) {
        return name.getBytes(StandardCharsets.UTF_8).length <= MAX_NAME_BYTES;
    }

    public boolean contains(ProfileId person) {
        return blocked.contains(person);
    }

    /** Ordered by name. */
    public List<Blocked> list() {
        var result = new ArrayList<Blocked>();
        blocked.forEach((person, entry) -> result.add(new Blocked(person, entry.getName())));
        result.sort(Comparator.comparing(Blocked::name, String.CASE_INSENSITIVE_ORDER));
        return result;
    }

    /**
     * New messages of the person are not accepted anymore. Does nothing if the person is
     * blocked already.
     *
     * @param name shown in the list
     * @throws IllegalArgumentException if it is the owner
     */
    public void block(ProfileId person, String name) {
        if (person.equals(unit.owner))
            throw new IllegalArgumentException("You cannot block yourself");
        if (contains(person))
            return;
        String shortened = name;
        while (!isValidName(shortened))
            shortened = shortened.substring(0, shortened.offsetByCodePoints(shortened.length(), -1));
        unit.record(ProfileSyncUnitOperationProto.newBuilder()
                .setBlock(BlockOperationProto.newBuilder().setPerson(person.toProto()).setName(shortened)).build());
    }

    /** Accepts messages again, including those the person has sent in the meantime. */
    public void unblock(ProfileId person) {
        if (contains(person))
            unit.record(ProfileSyncUnitOperationProto.newBuilder()
                    .setUnblock(UnblockOperationProto.newBuilder().setPerson(person.toProto())).build());
    }

    /**
     * See {@link ProfileSyncUnit#apply}.
     *
     * @return false if the operation does not concern the blocked people
     * @throws IllegalArgumentException if the operation is malformed
     */
    public boolean apply(ProfileSyncUnitOperationProto operation) {
        switch (operation.getOperationCase()) {
            case BLOCK -> {
                var person = ProfileId.fromProto(operation.getBlock().getPerson());
                String name = operation.getBlock().getName();
                if (isValid(person, name))
                    blocked.put(person, BlockedEntryProto.newBuilder().setName(name).build());
            }
            case UNBLOCK -> blocked.remove(ProfileId.fromProto(operation.getUnblock().getPerson()));
            default -> {
                return false;
            }
        }
        return true;
    }
}
