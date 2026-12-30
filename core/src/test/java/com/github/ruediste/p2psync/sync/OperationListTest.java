package com.github.ruediste.p2psync.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.libp2p.crypto.KeyType;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.profile.ProfileSignatures;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BlobPartMap;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.google.protobuf.ByteString;

/**
 * Tests {@link OperationList}: signing operations with data parts, and storing
 * operations which are received piece by piece.
 */
public class OperationListTest {
    private static final ByteString DATA = ByteString.copyFromUtf8("operation");

    @TempDir
    Path tempDir;

    private final PrivKey key = PrivKey.generate(KeyType.ED25519);
    private final ParticipantId participantId = ParticipantId.generate();
    private DataStorage storage;
    private OperationList list;
    private BlobPartMap<Long> source;
    private byte[] large;
    private List<DataPart> parts;

    @BeforeEach
    void setUp() {
        storage = new DataStorage();
        storage.open(tempDir.resolve("list.db").toString());
        list = new OperationList(storage);
        source = new BlobPartMap<>(storage, new BlobPartMap.Config<>(Area.META, BTreeConfig.KeyType.longs()));
        large = new byte[1024 * 1024 + 5000]; // more than one chunk of the hash
        new Random(1).nextBytes(large);
        parts = List.of(DataPart.of(large), DataPart.of(new byte[0]), DataPart.of(new byte[] { 1, 2, 3 }));
        source.write(1L, 0, 0, new byte[] { 42 });
        source.write(1L, 1, 0, large);
        source.write(1L, 2, 0, new byte[0]);
        source.write(1L, 3, 0, new byte[] { 1, 2, 3 });
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private TimestampP2P timestamp(long counter) {
        return new TimestampP2P(counter, participantId);
    }

    private boolean isValid(OperationList list, TimestampP2P timestamp) {
        return TestSyncUnits.isValid(list, timestamp, data -> parts);
    }

    private List<Long> applied(OperationList list) {
        var result = new ArrayList<Long>();
        list.forEach(entry -> result.add(entry.timestamp().counter()));
        return result;
    }

    /**
     * Appends an operation with data parts. Verifies that part 0 of the source is
     * not used, that changing data, moving data between parts, and removing a
     * part each invalidate the operation, and that it is not added if the parts do
     * not match.
     */
    @Test
    void signatureCoversDataParts() {
        var timestamp = timestamp(1);
        list.append(timestamp, DATA, key, source, 1L, parts);
        assertEquals(DATA, list.get(timestamp).getData());
        assertEquals(List.of(0, 1, 2, 3), list.log.parts(timestamp));
        assertArrayEquals(large, list.log.read(timestamp, 1, 0, large.length));
        assertTrue(isValid(list, timestamp));
        assertEquals(ProfileId.fromPublicKey(key.publicKey()), SignedOperations.profile(list.get(timestamp)));
        list.log.writeObject(timestamp, list.get(timestamp).toBuilder()
                .setProfilePublicKey(ProfileSignatures.toProto(PrivKey.generate(KeyType.ED25519).publicKey())).build());
        assertFalse(isValid(list, timestamp)); // signed by another profile
        list.log.writeObject(timestamp, list.get(timestamp).toBuilder()
                .setProfilePublicKey(ProfileSignatures.toProto(key.publicKey())).build());
        assertThrows(IllegalArgumentException.class, () -> list.append(timestamp, DATA, key));

        list.log.write(timestamp, 1, large.length - 1, new byte[] { (byte) ~large[large.length - 1] });
        assertFalse(isValid(list, timestamp));
        list.log.write(timestamp, 1, 0, large);
        assertTrue(isValid(list, timestamp));

        // move the content of part 3 to part 2
        list.log.write(timestamp, 2, 0, new byte[] { 1, 2, 3 });
        list.log.remove(timestamp, 3);
        list.log.write(timestamp, 3, 0, new byte[0]);
        assertFalse(isValid(list, timestamp));

        list.log.remove(timestamp, 2);
        assertFalse(isValid(list, timestamp));

        assertThrows(IllegalArgumentException.class,
                () -> list.append(timestamp(2), DATA, key, source, 1L, parts.subList(0, 2)));
        assertNull(list.get(timestamp(2)));
    }

    /**
     * Transfers an operation in chunks to another list. Verifies that it can only
     * be continued at the current position, that it is not iterated even when it is
     * ready, and that an operation with modified data is removed again.
     */
    @Test
    void receivesOperationsInChunks() {
        list.append(timestamp(1), DATA, key);
        list.append(timestamp(2), DATA, key, source, 1L, parts);
        var target = new OperationList(storage);
        target.append(timestamp(1), DATA, key);
        target.append(timestamp(3), DATA, key);

        var received = timestamp(2);
        assertThrows(IllegalArgumentException.class, () -> target.receive(received, 1, 0, new byte[1]));
        assertThrows(IllegalArgumentException.class, () -> target.receive(timestamp(1), 0, 0, new byte[1]));
        for (boolean modify : new boolean[] { true, false }) {
            for (int part : list.log.parts(received)) {
                byte[] data = list.log.read(received, part, 0, Integer.MAX_VALUE);
                if (modify && part == 3)
                    data[0]++;
                int offset = 0;
                do {
                    int end = Math.min(data.length, offset + 300_000);
                    target.receive(received, part, offset, Arrays.copyOfRange(data, offset, end));
                    offset = end;
                } while (offset < data.length);
                assertEquals(part, target.receiveStates.get(received).getPart());
                assertEquals(data.length, target.receiveStates.get(received).getOffset());
                assertThrows(IllegalArgumentException.class,
                        () -> target.receive(received, part, data.length + 1, new byte[1]));
                assertThrows(IllegalArgumentException.class,
                        () -> target.receive(received, part + 2, 0, new byte[1]));
            }
            assertEquals(List.of(1L, 3L), applied(target));
            assertEquals(!modify, isValid(target, received));
            if (modify)
                target.discardReceive(received);
            else
                target.completeReceive(received);
            assertEquals(modify, target.receiveStates.get(received) == null);
            assertEquals(modify, target.get(received) == null);
            assertEquals(List.of(1L, 3L), applied(target));
        }
        assertTrue(target.receiveStates.get(received).getReady());
        assertThrows(IllegalArgumentException.class, () -> target.receive(received, 4, 0, new byte[1]));
        assertThrows(IllegalArgumentException.class, () -> target.completeReceive(received));
        assertNull(target.get(timestamp(9)));
    }

    /**
     * Commits an operation sharing its data parts with another map, and checks the
     * file.
     */
    @Test
    void sharedPartsSurviveReopening() {
        storage.close();
        String path = tempDir.resolve("reopen.db").toString();
        storage = new DataStorage();
        var root = storage.getRootRefHandle(1, OperationList.OPERATIONS_CONFIG.blockType);
        storage.open(path);
        list = new OperationList(storage);
        source = new BlobPartMap<>(storage, new BlobPartMap.Config<>(Area.META, BTreeConfig.KeyType.longs()));
        source.write(1L, 1, 0, large);
        list.append(timestamp(1), DATA, key, source, 1L, List.of(DataPart.of(large)));
        source.remove(1L);
        root.blockOffset = list.log.rootOffset();
        storage.commit();
        storage.close();

        storage = new DataStorage();
        root = storage.getRootRefHandle(1, OperationList.OPERATIONS_CONFIG.blockType);
        assertEquals(List.of(), StorageCheck.check(storage, path).errors);
        storage.open(path);
        list = new OperationList(storage);
        list.log.setRootOffset(root.blockOffset);
        assertEquals(List.of(1L), applied(list));
        assertTrue(TestSyncUnits.isValid(list, timestamp(1),
                data -> List.of(DataPart.of(large))));
    }
}
