package com.github.ruediste.p2psync.sync;

import java.util.stream.Collectors;
import java.util.function.Consumer;
import java.util.Set;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.proto.Sync.SyncResponseProto;
import com.github.ruediste.p2psync.proto.Sync.SyncRequestProto;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.proto.Join.JoinSupplierProto;
import com.github.ruediste.p2psync.storage.TestSlotBlocks;
import com.google.protobuf.ByteString;
import com.google.protobuf.MessageLite;

/**
 * Gives tests in other packages access to internals of sync units, and
 * transfers operations between them.
 */
public final class TestSyncUnits {
    private static final int CHUNK_SIZE = 100_000;

    private TestSyncUnits() {
    }

    /**
     * All operations of a unit in order, including those which are not merged yet.
     */
    public static List<TimestampP2P> operations(OperationBasedSyncUnit<?> unit) {
        var result = new ArrayList<TimestampP2P>();
        unit.operations.log.forEach(result::add);
        return result;
    }

    /**
     * Transfers the complete operations which the target is missing, without
     * merging them.
     *
     * @param limit the maximum number of operations
     * @return the number of operations transferred
     */
    public static int transfer(OperationBasedSyncUnit<?> source, OperationBasedSyncUnit<?> target, int limit) {
        int count = 0;
        for (var timestamp : operations(source)) {
            if (count == limit)
                break;
            if (timestamp.counter() > source.receivedClock(timestamp.participantId())
                    || timestamp.counter() <= target.receivedClock(timestamp.participantId()))
                continue;
            transfer(source, target, timestamp);
            if (!completeReceive(target, timestamp))
                throw new IllegalStateException("Invalid operation " + timestamp);
            count++;
        }
        return count;
    }

    /**
     * Verifies an operation after its data has been transferred, and completes or
     * discards it.
     *
     * @return whether the operation is valid
     */
    public static boolean completeReceive(OperationBasedSyncUnit<?> unit, TimestampP2P timestamp) {
        boolean valid = isValid(unit, timestamp);
        if (valid)
            unit.completeReceive(timestamp);
        else
            unit.discardReceive(timestamp);
        return valid;
    }

    /** Whether the signature and the stored data parts are valid. */
    public static boolean isValid(OperationBasedSyncUnit<?> unit, TimestampP2P timestamp) {
        return isValid(unit.operations, timestamp, OperationBasedSyncUnit::expectedParts)
                && unit.acceptsOperationsOf(SignedOperations.profile(unit.operations.get(timestamp)));
    }

    /** @param expectedParts determines the data parts from the operation */
    static boolean isValid(OperationList list, TimestampP2P timestamp,
            Function<ByteString, List<DataPart>> expectedParts) {
        try {
            var operation = list.get(timestamp);
            if (operation == null || !SignedOperations.verify(timestamp, operation))
                return false;
            var verifier = new DataPartsVerifier(expectedParts.apply(operation.getData()));
            for (int part : list.log.parts(timestamp)) {
                if (part != 0)
                    verifier.add(part, list.log.read(timestamp, part, 0, Integer.MAX_VALUE));
            }
            return verifier.isComplete();
        } catch (IllegalArgumentException | IllegalStateException e) { // malformed object
            return false;
        }
    }

    /** Transfers the data of a single operation in chunks. */
    public static void transfer(OperationBasedSyncUnit<?> source, OperationBasedSyncUnit<?> target,
            TimestampP2P timestamp) {
        for (int part : source.operations.log.parts(timestamp)) {
            byte[] data = source.operations.log.read(timestamp, part, 0, Integer.MAX_VALUE);
            int offset = 0;
            do {
                int end = Math.min(data.length, offset + CHUNK_SIZE);
                target.receive(timestamp, part, offset, Arrays.copyOfRange(data, offset, end));
                offset = end;
            } while (offset < data.length);
        }
    }

    /**
     * Transfers the base snapshot to a joining unit, without adding it to the devices
     * of the unit. The later operations are not transferred.
     *
     * @return whether the snapshot is valid
     */
    public static boolean transferSnapshot(OperationBasedSyncUnit<?> source, OperationBasedSyncUnit<?> target) {
        return transferSnapshot(source, target, JoinSupplierProto.getDefaultInstance());
    }

    /**
     * The same as
     * {@link #transferSnapshot(OperationBasedSyncUnit, OperationBasedSyncUnit)},
     * as if a peer had supplied the snapshot.
     */
    public static boolean transferSnapshot(OperationBasedSyncUnit<?> source, OperationBasedSyncUnit<?> target,
            JoinSupplierProto supplier) {
        try (var reader = source.openBaseSnapshot()) {
            target.startSnapshot(reader.id, reader.unitVersion, supplier);
            for (var chunk = reader.next(null); chunk != null; chunk = reader
                    .next(SnapshotReader.positionAfter(chunk)))
                target.receiveSnapshot(List.of(chunk));
            for (var check : target.snapshotChecks(reader.clocks)) {
                if (!check.next(Integer.MAX_VALUE))
                    return false;
            }
            target.completeSnapshot(TimestampP2P.fromProto(reader.id.getTimestamp()), reader.clocks);
            return true;
        }
    }

    /** Retrieves and merges the operations of all units, see {@link SyncService#retrieveAll}. */
    public static boolean retrieveAll(Device device, Connection connection) {
        return device.network().sync.retrieveAll(connection, () -> false);
    }

    /**
     * Merges all complete operations in a single step.
     *
     * @return whether there were operations to merge
     */
    public static boolean merge(OperationBasedSyncUnit<?> unit) {
        boolean result = unit.canMerge();
        if (unit.startMerge().next(Integer.MAX_VALUE))
            throw new IllegalStateException("The merge has not been completed");
        return result;
    }

    /** Adds another device, without any operations of it. */
    public static void addParticipant(OperationBasedSyncUnit<?> unit, ParticipantId author) {
        unit.addParticipant(author, "test", unit.defaultProfile(), unit.supportedVersion());
    }

    /** Makes a unit behave like the one of another version of the application. */
    static void simulateVersion(OperationBasedSyncUnit<?> unit, int version,
            OperationBasedSyncUnit.OperationConverter converter) {
        unit.simulateVersion(version, converter);
    }

    /** Simulates an update of the application to one supporting another version. */
    public static void update(OperationBasedSyncUnit<?> unit, int version) {
        simulateVersion(unit, version, (data, fromVersion, unitVersion) -> data);
        unit.announceVersion();
    }

    /** Simulates that a version which is not supported has been activated by another device. */
    public static void pause(OperationBasedSyncUnit<?> unit) {
        unit.simulatePause(unit.supportedVersion() + 1);
    }

    /** Describes the active devices and their acknowledgments. */
    public static String describeDevices(OperationBasedSyncUnit<?> unit) {
        var result = new StringBuilder();
        unit.participantStore.entries.forEach((author, device) -> result.append("device ").append(author).append(" ")
                .append(device.toString().replace('\n', ' ')).append("\n"));
        unit.participantStore.acknowledgments.forEach((key, clock) -> result.append(key.participant())
                .append(" acknowledged ")
                .append(key.author()).append(" ").append(clock).append("\n"));
        return result.toString();
    }

    /** The timestamps of the snapshots in order. */
    public static List<TimestampP2P> snapshots(OperationBasedSyncUnit<?> unit) {
        var result = new ArrayList<TimestampP2P>();
        unit.snapshotTree.forEach((key, value) -> result.add(key));
        return result;
    }

    /**
     * Evaluates the reader while the unit contains the state of a snapshot. It must
     * not change the unit.
     */
    public static <S extends OperationBasedSyncUnit.StateBlock<S>, T> T readSnapshot(
            OperationBasedSyncUnit<S> unit, TimestampP2P snapshot, Supplier<T> reader) {
        S current = unit.currentState();
        unit.setCurrentState(unit.readSnapshot(snapshot));
        try {
            return reader.get();
        } finally {
            unit.setCurrentState(current);
        }
    }

    /** The values of the current state which are not contained in a tree. */
    public static List<String> plainStateValues(OperationBasedSyncUnit<?> unit) {
        return TestSlotBlocks.plainValues(unit.currentState());
    }

    /** The number of trees of a snapshot, and the number of checks for them. */
    public static List<Integer> treeAndCheckCount(OperationBasedSyncUnit<?> unit) {
        return List.of(unit.snapshotTrees().size(), unit.snapshotChecks(Map.of()).size());
    }

    /**
     * Applies an operation to the current state, without adding it to the
     * operations of the unit. Used to test how operations are applied independent
     * of merging.
     */
    public static void apply(OperationBasedSyncUnit<?> unit, TimestampP2P timestamp, MessageLite operation) {
        unit.markChanged();
        unit.applyOperation(timestamp, unit.defaultProfile(), operation.toByteString());
    }

    /** Answers a request of a device which has proven to host the given profiles. */
    public static void respond(Device device, SyncRequestProto request, Set<ProfileId> proven,
            Consumer<SyncResponseProto> responses) {
        new SyncResponseService(device).respond(request,
                profiles -> profiles.stream().filter(proven::contains).collect(Collectors.toSet()), responses);
    }
}
