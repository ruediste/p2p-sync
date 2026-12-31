package com.github.ruediste.p2psync.photo;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ShortGuid;
import com.github.ruediste.p2psync.proto.Photo.PhotoDeviceProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoHoldingProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.sync.StateCheck;

/**
 * Which devices store which full files, and what they keep. Part of the state of a
 * {@link PhotoSyncUnit}, see {@code doc/photos.md}.
 *
 * <p>
 * A holding only counts if the device is an active participant. This is checked when
 * reading, as operations of a device being removed are still applied.
 */
public final class PhotoHoldingStore {
    /** The number of devices which have to store a photo until it is backed up. */
    public static final int REQUIRED_COPIES = 2;

    /** Sorted by the full file. */
    record HoldingKey(PhotoHash fullHash, int shortParticipantId) {
        static final KeyType<HoldingKey> TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return PhotoHash.LENGTH + Integer.BYTES;
            }

            @Override
            public ByteBuffer serialize(HoldingKey value) {
                var buffer = ByteBuffer.allocate(keySize());
                value.fullHash.writeTo(buffer);
                return buffer.putInt(value.shortParticipantId).flip();
            }

            @Override
            public HoldingKey deserialize(ByteBuffer buffer) {
                return new HoldingKey(PhotoHash.from(buffer), buffer.getInt());
            }
        };
    }

    private static final BTreeConfig<HoldingKey, PhotoHoldingProto> HOLDINGS_CONFIG = BTreeConfig.create(Area.META,
            HoldingKey.TYPE, PhotoHoldingProto.parser());
    private static final BTreeConfig<Long, PhotoDeviceProto> DEVICES_CONFIG = BTreeConfig.create(Area.META,
            KeyType.longs(), PhotoDeviceProto.parser());

    /** The slots of a block referencing the holdings. */
    static final class Slots {
        private final RefSlot holdings;
        private final RefSlot devices;

        Slots(SlotBlock<?> block) {
            holdings = block.refSlot(HOLDINGS_CONFIG);
            devices = block.refSlot(DEVICES_CONFIG);
        }
    }

    private final BTree<HoldingKey, PhotoHoldingProto> holdings;
    /** By the short participant id. */
    private final BTree<Long, PhotoDeviceProto> devices;
    private final PhotoSyncUnit unit;

    PhotoHoldingStore(DataStorage storage, PhotoSyncUnit unit) {
        this.unit = unit;
        holdings = new BTree<>(storage, HOLDINGS_CONFIG, 0);
        devices = new BTree<>(storage, DEVICES_CONFIG, 0);
    }

    void load(Slots slots) {
        holdings.rootOffset = slots.holdings.blockOffset;
        devices.rootOffset = slots.devices.blockOffset;
    }

    void save(Slots slots) {
        slots.holdings.blockOffset = holdings.rootOffset;
        slots.devices.blockOffset = devices.rootOffset;
    }

    /** See {@link PhotoSyncUnit#addChecks}. */
    void addChecks(List<StateCheck<?>> checks, Predicate<PhotoHash> isUsed) {
        checks.add(new StateCheck<>(holdings, key -> participant(key.shortParticipantId) != null
                && isUsed.test(key.fullHash) && holdings.get(key) != null));
        checks.add(new StateCheck<>(devices, id -> id > 0 && id <= Integer.MAX_VALUE
                && participant(id.intValue()) != null && PhotoKeep.fromProto(devices.get(id).getKeep()) != null));
    }

    private ParticipantId participant(int shortId) {
        return unit.shortParticipantIds.toFull(new ShortGuid(shortId, 0)).participantId();
    }

    /** {@code null} if the device never had an entry. */
    private Integer findShort(ParticipantId participant) {
        var result = unit.shortParticipantIds.findShort(new FullGuid(participant, 0));
        return result == null ? null : result.shortParticipantId();
    }

    private int toShort(ParticipantId participant) {
        return unit.shortParticipantIds.toShort(new FullGuid(participant, 0)).shortParticipantId();
    }

    // ------------------------------------------------------------------
    // Holdings
    // ------------------------------------------------------------------

    /** Replaces the holding of a device. */
    void put(PhotoHash fullHash, ParticipantId participant, boolean keep) {
        holdings.put(new HoldingKey(fullHash, toShort(participant)),
                PhotoHoldingProto.newBuilder().setKeep(keep).build());
    }

    void remove(PhotoHash fullHash, ParticipantId participant) {
        Integer id = findShort(participant);
        if (id != null)
            holdings.remove(new HoldingKey(fullHash, id));
    }

    /** Removes the holdings of all devices. */
    void removeAll(PhotoHash fullHash) {
        keys(fullHash).forEach(holdings::remove);
    }

    private List<HoldingKey> keys(PhotoHash fullHash) {
        var result = new ArrayList<HoldingKey>();
        for (var iterator = holdings.rangeIterator(new HoldingKey(fullHash, 0),
                new HoldingKey(fullHash, Integer.MAX_VALUE)); iterator.hasNext();)
            result.add(iterator.next().key);
        return result;
    }

    /**
     * The active devices storing a full file.
     *
     * @param onlyKeeping whether to exclude those which pass it on
     */
    public Set<ParticipantId> holders(PhotoHash fullHash, boolean onlyKeeping) {
        var result = new HashSet<ParticipantId>();
        for (var key : keys(fullHash)) {
            var participant = participant(key.shortParticipantId);
            if (unit.participantStore.isActive(participant) && !(onlyKeeping && !holdings.get(key).getKeep()))
                result.add(participant);
        }
        return result;
    }

    /**
     * The active devices storing the full files, and those of them keeping them. Reads the
     * holdings in ascending order, which is much faster than looking up each full file.
     */
    static final class Overview {
        private static final int STEP = 2000;

        private final Map<PhotoHash, Set<ParticipantId>> holders = new HashMap<>();
        private final Map<PhotoHash, Set<ParticipantId>> keepers = new HashMap<>();
        private HoldingKey position;

        Set<ParticipantId> holders(PhotoHash fullHash) {
            return holders.getOrDefault(fullHash, Set.of());
        }

        Set<ParticipantId> keepers(PhotoHash fullHash) {
            return keepers.getOrDefault(fullHash, Set.of());
        }

        private static void add(Map<PhotoHash, Set<ParticipantId>> map, PhotoHash fullHash, ParticipantId device) {
            map.merge(fullHash, Set.of(device), (previous, added) -> {
                var result = new HashSet<>(previous);
                result.addAll(added);
                return Set.copyOf(result);
            });
        }
    }

    /**
     * Reads the next holdings. The state can change between the calls.
     *
     * @return whether there are more
     */
    boolean readNext(Overview overview) {
        var devices = new HashMap<Integer, Optional<ParticipantId>>();
        var iterator = overview.position == null ? holdings.iterator()
                : holdings.floorOrLowestIterator(overview.position);
        for (int i = 0; i < Overview.STEP && iterator.hasNext(); i++) {
            var entry = iterator.next();
            overview.position = entry.key;
            var device = devices.computeIfAbsent(entry.key.shortParticipantId,
                    id -> Optional.of(participant(id)).filter(unit.participantStore::isActive));
            if (device.isEmpty())
                continue;
            Overview.add(overview.holders, entry.key.fullHash, device.get());
            if (entry.value.getKeep())
                Overview.add(overview.keepers, entry.key.fullHash, device.get());
        }
        return iterator.hasNext();
    }

    /** The holding of a device, {@code null} if it does not store the full file. */
    PhotoHoldingProto get(PhotoHash fullHash, ParticipantId participant) {
        Integer id = findShort(participant);
        return id == null ? null : holdings.get(new HoldingKey(fullHash, id));
    }

    /**
     * The next full file stored by a device according to its holdings.
     *
     * @param after      the previous one, {@code null} for the first
     * @param maxEntries limits how many holdings are examined
     */
    Step next(ParticipantId participant, PhotoHash after, int maxEntries) {
        Integer id = findShort(participant);
        if (id == null)
            return new Step(null, List.of());
        var found = new ArrayList<PhotoHash>();
        var key = holdings.higherKey(after == null ? null : new HoldingKey(after, Integer.MAX_VALUE));
        PhotoHash position = after;
        for (int i = 0; key != null; i++) {
            // the holdings of the same file have to be in the same step
            if (i >= maxEntries && !key.fullHash.equals(position))
                return new Step(position, found);
            position = key.fullHash;
            if (key.shortParticipantId == id)
                found.add(key.fullHash);
            key = holdings.higherKey(key);
        }
        return new Step(null, found);
    }

    /** @param position where to continue, {@code null} at the end */
    record Step(PhotoHash position, List<PhotoHash> fullHashes) {
    }

    // ------------------------------------------------------------------
    // Devices
    // ------------------------------------------------------------------

    void setDevice(ParticipantId participant, PhotoDeviceProto device) {
        devices.put((long) toShort(participant), device);
    }

    /** {@code null} if the device has not recorded it yet. */
    PhotoDeviceProto device(ParticipantId participant) {
        Integer id = findShort(participant);
        return id == null ? null : devices.get((long) id);
    }

    /** The same device in the PROFILE unit, {@code null} if it is not known. */
    ParticipantId profileParticipant(ParticipantId participant) {
        var device = device(participant);
        return device == null || device.getProfileParticipantId().size() != ParticipantId.LENGTH ? null
                : ParticipantId.fromBytes(device.getProfileParticipantId().toByteArray());
    }

    /** What a device stores permanently. */
    public PhotoKeep keep(ParticipantId participant) {
        var device = device(participant);
        return device == null ? PhotoKeep.NONE : PhotoKeep.fromProto(device.getKeep());
    }

    /** Whether a device does not accept further full files. */
    public boolean hasNoSpace(ParticipantId participant) {
        var device = device(participant);
        return device != null && device.getNoSpace();
    }
}
