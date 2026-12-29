package com.github.ruediste.p2psync.sync;

import java.util.Iterator;
import java.util.NoSuchElementException;

import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Unit.OperationReceiveStateProto;
import com.github.ruediste.p2psync.proto.Unit.SignedOperationProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.TypedBlobPartMap;
import com.google.protobuf.ByteString;

/**
 * The operations of a sync unit, ordered by timestamp. Part 0 of an operation
 * is the {@link SignedOperationProto}, the following ones are its data parts.
 * Operations retrieved from other nodes have a receive state until they are
 * merged into the current state. See {@code doc/core-concepts.md}.
 *
 * <p>
 * Iterating returns the operations which are part of the current state, thus
 * skips those with a receive state.
 */
public final class OperationList implements Iterable<OperationList.Entry> {
    public static final BlobPartMap.Config<TimestampP2P> OPERATIONS_CONFIG = new BlobPartMap.Config<>(Area.META,
            TimestampP2P.KEY_TYPE);
    public static final BTreeConfig<TimestampP2P, OperationReceiveStateProto> RECEIVE_STATES_CONFIG = BTreeConfig
            .create(Area.META, TimestampP2P.KEY_TYPE, OperationReceiveStateProto.parser());

    /**
     * The maximum size of part 0 of an operation, as it has to be loaded into
     * memory. Has to be the same on all nodes: an operation exceeding it is
     * rejected by the others, so it must not be authored either.
     */
    public static final int MAX_OBJECT_BYTES = 4 * 1024 * 1024;
    /**
     * More than the size of everything but the data in a
     * {@link SignedOperationProto}.
     */
    private static final int SIGNATURE_RESERVE_BYTES = 1024;

    public record Entry(TimestampP2P timestamp, SignedOperationProto operation) {
    }

    /**
     * The operations with all of their parts, including those which are being
     * received.
     */
    public final TypedBlobPartMap<TimestampP2P, SignedOperationProto> log;
    /** The operations which are not part of the current state yet. */
    public final BTree<TimestampP2P, OperationReceiveStateProto> receiveStates;

    public OperationList(DataStorage storage) {
        log = new TypedBlobPartMap<>(storage, OPERATIONS_CONFIG, SignedOperationProto.parser());
        receiveStates = new BTree<>(storage, RECEIVE_STATES_CONFIG, 0);
    }

    /** The operation object, or {@code null} if there is no such operation. */
    public SignedOperationProto get(TimestampP2P timestamp) {
        return log.readObject(timestamp);
    }

    // ------------------------------------------------------------------
    // Local operations
    // ------------------------------------------------------------------

    /**
     * Checks that an operation with the given data does not exceed
     * {@link #MAX_OBJECT_BYTES}. Has to be called before changing anything.
     */
    static void checkDataSize(ByteString data) {
        if (data.size() > MAX_OBJECT_BYTES - SIGNATURE_RESERVE_BYTES)
            throw new IllegalArgumentException("The operation is too large: " + data.size() + " bytes");
    }

    /** Signs and adds an operation without data parts. */
    public void append(TimestampP2P timestamp, ByteString data, PrivKey authorKey) {
        checkNew(timestamp);
        sign(timestamp, data, contentHash(timestamp, data), authorKey);
    }

    /**
     * Signs and adds an operation, using the data parts (all but part 0) of
     * {@code sourceKey}. They are copied by reference.
     *
     * @param source      a map in the same storage
     * @param contentHash the hash of the data and the data parts calculated by
     *                    {@link PartsHasher}, or {@code null} to calculate it.
     *                    Calculating it in advance avoids reading large parts while
     *                    holding the node lock.
     */
    public <S> void append(TimestampP2P timestamp, ByteString data, PrivKey authorKey, BlobPartMap<S> source,
            S sourceKey, byte[] contentHash) {
        checkNew(timestamp);
        for (int part : source.parts(sourceKey)) {
            if (part != 0)
                log.copyFrom(source, sourceKey, part, timestamp, part);
        }
        sign(timestamp, data, contentHash != null ? contentHash : contentHash(timestamp, data), authorKey);
    }

    private void checkNew(TimestampP2P timestamp) {
        if (!log.parts(timestamp).isEmpty())
            throw new IllegalArgumentException("The operation " + timestamp + " exists already");
    }

    private void sign(TimestampP2P timestamp, ByteString data, byte[] contentHash, PrivKey authorKey) {
        log.writeObject(timestamp, SignedOperationProto.newBuilder()
                .setData(data)
                .setSignature(SignedOperations.sign(timestamp, contentHash, authorKey))
                .build());
    }

    /**
     * Whether all parts of the operation are covered by a valid signature of the
     * author.
     */
    public boolean verify(TimestampP2P timestamp, PubKey authorKey) {
        try {
            SignedOperationProto operation = get(timestamp);
            return operation != null && SignedOperations.verify(timestamp,
                    contentHash(timestamp, operation.getData()), operation.getSignature(), authorKey);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return false; // malformed operation object or missing part
        }
    }

    private byte[] contentHash(TimestampP2P timestamp, ByteString data) {
        return new PartsHasher().addPart(data.toByteArray()).addDataParts(log, timestamp).finish();
    }

    // ------------------------------------------------------------------
    // Operations retrieved from other nodes
    // ------------------------------------------------------------------

    /**
     * Adds data of an operation retrieved from another node. The data has to
     * continue at the position of the receive state: either in the same part, or at
     * the beginning of the next one, which completes the current part.
     *
     * @throws IllegalArgumentException if the data does not continue there, or the
     *                                  operation is complete already
     */
    public void receive(TimestampP2P timestamp, int part, long offset, byte[] data) {
        if (part == 0 && offset + data.length > MAX_OBJECT_BYTES)
            throw new IllegalArgumentException("The operation " + timestamp + " is too large");
        OperationReceiveStateProto state = receiveStates.get(timestamp);
        boolean valid;
        if (state == null) {
            checkNew(timestamp);
            valid = part == 0 && offset == 0;
        } else
            valid = !state.getReady() && (part == state.getPart() && offset == state.getOffset()
                    || part == state.getPart() + 1 && offset == 0);
        if (!valid)
            throw new IllegalArgumentException("Unexpected data at part " + part + ", offset " + offset
                    + " of operation " + timestamp);
        log.write(timestamp, part, offset, data);
        receiveStates.put(timestamp,
                OperationReceiveStateProto.newBuilder().setPart(part).setOffset(offset + data.length).build());
    }

    /**
     * Marks an operation as ready to be merged, after all of its data has been
     * received. Does not verify the signature: this has to be done before, without
     * holding the node lock, as it requires reading all of the data.
     */
    public void completeReceive(TimestampP2P timestamp) {
        checkReceiving(timestamp);
        receiveStates.put(timestamp, OperationReceiveStateProto.newBuilder().setReady(true).build());
    }

    /** Removes an operation which is being received. */
    public void discardReceive(TimestampP2P timestamp) {
        checkReceiving(timestamp);
        log.remove(timestamp);
        receiveStates.remove(timestamp);
    }

    private void checkReceiving(TimestampP2P timestamp) {
        OperationReceiveStateProto state = receiveStates.get(timestamp);
        if (state == null || state.getReady())
            throw new IllegalArgumentException("The operation " + timestamp + " is not being received");
    }

    // ------------------------------------------------------------------
    // Iteration
    // ------------------------------------------------------------------

    /**
     * The operations of the current state in order. The list must not be modified
     * while iterating.
     */
    @Override
    public Iterator<Entry> iterator() {
        var timestamps = log.iterator();
        return new Iterator<>() {
            private TimestampP2P next = advance();

            private TimestampP2P advance() {
                while (timestamps.hasNext()) {
                    TimestampP2P timestamp = timestamps.next();
                    if (!receiveStates.contains(timestamp))
                        return timestamp;
                }
                return null;
            }

            @Override
            public boolean hasNext() {
                return next != null;
            }

            @Override
            public Entry next() {
                if (next == null)
                    throw new NoSuchElementException();
                var result = new Entry(next, get(next));
                next = advance();
                return result;
            }
        };
    }
}
