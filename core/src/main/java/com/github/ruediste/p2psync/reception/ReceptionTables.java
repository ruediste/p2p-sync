package com.github.ruediste.p2psync.reception;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Reception.ReceivedUntilEntryProto;
import com.github.ruediste.p2psync.proto.Reception.ReceivedUntilProto;
import com.github.ruediste.p2psync.proto.Reception.ReceptionRowProto;
import com.github.ruediste.p2psync.proto.Reception.ReceptionTableProto;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.google.protobuf.ByteString;

/**
 * Up to when each device of a profile has received the changes of each other one, separately
 * for each unit. See {@code doc/core-concepts.md}.
 *
 * <p>
 * An entry {@code table[x][y] = t} tells that device x has received all operations of the unit
 * which device y had authored when the clock of y showed t. The entries are true, but possibly
 * outdated, so two tables are merged by using the later time of each entry. They are only
 * informative, and must not be used to decide what can be deleted.
 *
 * <p>
 * Not part of the replicated state. The tables change all the time, therefore they are kept in
 * memory, and only written from time to time using {@link #write()}. All other methods do not
 * modify the unit, so they can be called within
 * {@link com.github.ruediste.p2psync.device.Device#read}. They never cause a notification.
 */
public final class ReceptionTables {
    private static final BlobPartMap.Config<FullGuid> CONFIG = new BlobPartMap.Config<>(Area.META,
            FullGuid.KEY_TYPE);

    /** The slots of a block referencing the tables. */
    public static final class Slots {
        private final RefSlot tables;

        public Slots(SlotBlock<?> block) {
            tables = block.refSlot(CONFIG);
        }
    }

    private final ProfileSyncUnit unit;
    private final TypedBlobPartMap<FullGuid, ReceptionTableProto> stored;
    /** By the unit, the device which has received the changes, and their author. */
    private final Map<FullGuid, Map<ParticipantId, Map<ParticipantId, Long>>> tables = new HashMap<>();
    /** Whether something has not been written yet. */
    private boolean modified;

    public ReceptionTables(DataStorage storage, ProfileSyncUnit unit) {
        this.unit = unit;
        stored = new TypedBlobPartMap<>(storage, CONFIG, ReceptionTableProto.parser());
    }

    public void load(Slots slots) {
        stored.setRootOffset(slots.tables.blockOffset);
        tables.clear();
        for (var id = stored.higherKey(null); id != null; id = stored.higherKey(id))
            tables.put(id, rows(stored.readObject(id)));
        modified = false;
    }

    public void save(Slots slots) {
        slots.tables.blockOffset = stored.rootOffset();
    }

    /**
     * The participants of the devices of the profile in each unit, see {@link DeviceUnitsStore}.
     * Nothing is stored about others, such as devices which have been removed.
     */
    private Map<FullGuid, Set<ParticipantId>> participants() {
        var result = new HashMap<FullGuid, Set<ParticipantId>>();
        unit.devices.all().values().forEach(device -> device.units()
                .forEach((id, participant) -> result.computeIfAbsent(id, key -> new HashSet<>()).add(participant)));
        return result;
    }

    /** Up to when a device has the changes of an author, {@code null} if it is not known. */
    public Long receivedUntil(FullGuid unitId, ParticipantId device, ParticipantId author) {
        return tables.getOrDefault(unitId, Map.of()).getOrDefault(device, Map.of()).get(author);
    }

    /**
     * What is sent together with the operations of a unit: the row of this device, at the same
     * time as its clocks are read.
     *
     * @param self this device in the unit
     */
    public ReceivedUntilProto localRow(FullGuid unitId, ParticipantId self, long now) {
        merge(unitId, self, Map.of(self, now), participants().getOrDefault(unitId, Set.of()));
        var result = ReceivedUntilProto.newBuilder().setProfileId(unit.owner.toProto());
        tables.getOrDefault(unitId, Map.of()).getOrDefault(self, Map.of())
                .forEach((author, until) -> result.addEntries(ReceivedUntilEntryProto.newBuilder()
                        .setParticipantId(ByteString.copyFrom(author.bytes())).setUntilMillis(until)));
        return result.build();
    }

    /**
     * Has to be called after everything the other device had has been received. This device then
     * has the same changes.
     *
     * @param self this device in the unit
     * @param row  the one of the other device at the start of the transfer
     * @throws IllegalArgumentException if the row is malformed
     */
    public void received(FullGuid unitId, ParticipantId self, ReceivedUntilProto row) {
        var entries = new HashMap<ParticipantId, Long>();
        for (var entry : row.getEntriesList())
            entries.put(ParticipantId.fromBytes(entry.getParticipantId().toByteArray()), entry.getUntilMillis());
        entries.remove(self);
        merge(unitId, self, entries, participants().getOrDefault(unitId, Set.of()));
    }

    /** Records that this device is running. */
    void updateLocal(long now) {
        var local = unit.devices.get(unit.participantId);
        if (local == null)
            return;
        var participants = participants();
        local.units().forEach((id, self) -> merge(id, self, Map.of(self, now), participants.get(id)));
    }

    /**
     * Adds what another device knows.
     *
     * @throws IllegalArgumentException if a table is malformed. Nothing is changed
     */
    void merge(Collection<ReceptionTableProto> received) {
        var parsed = new ArrayList<Map.Entry<FullGuid, Map<ParticipantId, Map<ParticipantId, Long>>>>();
        for (var table : received)
            parsed.add(Map.entry(FullGuid.fromProto(table.getUnitId()), rows(table)));
        var participants = participants();
        for (var table : parsed)
            table.getValue().forEach((device, row) -> merge(table.getKey(), device, row,
                    participants.getOrDefault(table.getKey(), Set.of())));
    }

    private void merge(FullGuid unitId, ParticipantId device, Map<ParticipantId, Long> row, Set<ParticipantId> known) {
        if (!known.contains(device))
            return;
        row.forEach((author, until) -> {
            if (until <= 0 || !known.contains(author))
                return;
            var current = tables.computeIfAbsent(unitId, key -> new HashMap<>())
                    .computeIfAbsent(device, key -> new HashMap<>());
            if (current.getOrDefault(author, 0L) < until) {
                current.put(author, until);
                modified = true;
            }
        });
    }

    /** Everything this device knows. */
    List<ReceptionTableProto> all() {
        removeUnknown();
        return tables.entrySet().stream().map(entry -> toProto(entry.getKey(), entry.getValue())).toList();
    }

    /** Removes the entries about devices which do not take part anymore. */
    private void removeUnknown() {
        var participants = participants();
        modified |= tables.keySet().retainAll(participants.keySet());
        tables.forEach((id, rows) -> {
            modified |= rows.keySet().retainAll(participants.get(id));
            rows.values().forEach(row -> modified |= row.keySet().retainAll(participants.get(id)));
        });
    }

    boolean isModified() {
        return modified;
    }

    /** Writes the changes. Has to be called within a modification of the device. */
    void write() {
        if (!modified)
            return;
        removeUnknown();
        var removed = new ArrayList<FullGuid>();
        for (var id = stored.higherKey(null); id != null; id = stored.higherKey(id)) {
            if (!tables.containsKey(id))
                removed.add(id);
        }
        removed.forEach(stored::remove);
        tables.forEach((id, rows) -> stored.writeObject(id, toProto(id, rows)));
        modified = false;
        unit.markChanged();
    }

    private static ReceptionTableProto toProto(FullGuid unitId, Map<ParticipantId, Map<ParticipantId, Long>> rows) {
        var participants = new HashSet<>(rows.keySet());
        rows.values().forEach(row -> participants.addAll(row.keySet()));
        var order = List.copyOf(participants);
        var result = ReceptionTableProto.newBuilder().setUnitId(unitId.toProto());
        order.forEach(participant -> result.addParticipantIds(ByteString.copyFrom(participant.bytes())));
        rows.forEach((device, row) -> result.addRows(ReceptionRowProto.newBuilder().setParticipant(order.indexOf(device))
                .addAllReceivedUntilMillis(order.stream().map(author -> row.getOrDefault(author, 0L)).toList())));
        return result.build();
    }

    private static Map<ParticipantId, Map<ParticipantId, Long>> rows(ReceptionTableProto table) {
        var participants = table.getParticipantIdsList().stream()
                .map(id -> ParticipantId.fromBytes(id.toByteArray())).toList();
        var result = new HashMap<ParticipantId, Map<ParticipantId, Long>>();
        for (var row : table.getRowsList()) {
            if (row.getParticipant() < 0 || row.getParticipant() >= participants.size()
                    || row.getReceivedUntilMillisCount() != participants.size())
                throw new IllegalArgumentException("Malformed table");
            var entries = new HashMap<ParticipantId, Long>();
            for (int i = 0; i < participants.size(); i++) {
                if (row.getReceivedUntilMillis(i) > 0)
                    entries.put(participants.get(i), row.getReceivedUntilMillis(i));
            }
            result.put(participants.get(row.getParticipant()), entries);
        }
        return result;
    }
}
