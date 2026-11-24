package com.github.ruediste.p2psync.syncunit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.StorageCheck;
import com.github.ruediste.p2psync.storage.StorageCheck.BlockKind;

class PartialOperationStoreTest {
    private static final int HANDLE_ID = 1;

    @TempDir
    Path tempDir;

    private Path file;
    private DataStorage storage;
    private DataStorage.RootRefHandle<BTree.NodeBlock> handle;
    private PartialOperationStore store;

    @BeforeEach
    void setUp() {
        file = tempDir.resolve("partials.db");
        open(true);
    }

    @AfterEach
    void tearDown() {
        storage.close();
    }

    private void open(boolean format) {
        storage = new DataStorage();
        handle = storage.getRootRefHandle(HANDLE_ID, Area.META, PartialOperationStore.BLOCK_TYPE);
        if (format)
            storage.format(file.toString());
        else
            storage.open(file.toString());
        store = new PartialOperationStore(storage, handle.blockOffset);
    }

    private void commit() {
        handle.blockOffset = store.rootOffset();
        storage.commit();
    }

    /** Closes the file and runs the storage check with the store's root handle. */
    private StorageCheck.Report closeAndCheck() {
        storage.close();
        var checkStorage = new DataStorage();
        checkStorage.getRootRefHandle(HANDLE_ID, Area.META, PartialOperationStore.BLOCK_TYPE);
        return StorageCheck.check(checkStorage, file.toString());
    }

    private static void assertClean(StorageCheck.Report report) {
        assertTrue(report.isOk(), () -> String.join("\n", report.errors));
        assertEquals(0, report.stats.get(Area.DATA).blocks(BlockKind.UNREFERENCED));
    }

    private static NodeId node(int seed) {
        byte[] bytes = new byte[NodeId.LENGTH];
        Arrays.fill(bytes, (byte) seed);
        return NodeId.fromBytes(bytes);
    }

    private static OperationId op(long clock, int nodeSeed) {
        return new OperationId(clock, node(nodeSeed));
    }

    private static byte[] randomBytes(int length, long seed) {
        byte[] bytes = new byte[length];
        new Random(seed).nextBytes(bytes);
        return bytes;
    }

    /**
     * Verifies that segments of arbitrary size, including empty ones and ones that
     * span several DATA blocks, are stored in order. After every append the
     * received length has grown by the segment size and the stored bytes equal
     * the prefix of the payload that was fed in. At the end, random ranged reads,
     * which start and stop inside different blocks, match the payload slices.
     */
    @Test
    void segmentsSpanningManyBlocksAreReadBack() {
        int chunk = storage.blockSize(Area.DATA);
        byte[] payload = randomBytes(chunk * 5 + 123, 1);
        var slot = op(7, 1);
        var signature = new byte[] { 1, 2, 3 };
        store.begin(slot, slot, payload.length, signature);

        int[] sizes = { 1, 100, chunk - 101, chunk, chunk + 1, 2 * chunk, 0, 17 };
        int position = 0;
        for (int size : sizes) {
            var partial = store.append(slot, payload, position, size);
            position += size;
            assertEquals(position, partial.receivedLength());
            assertEquals(position, store.get(slot).receivedLength());
            assertArrayEquals(Arrays.copyOf(payload, position), store.assemble(slot, new byte[0]));
        }
        store.append(slot, payload, position, payload.length - position);

        var partial = store.get(slot);
        assertEquals(slot, partial.id());
        assertEquals(payload.length, partial.totalLength());
        assertEquals(payload.length, partial.receivedLength());
        assertArrayEquals(signature, partial.signature());
        assertArrayEquals(payload, store.assemble(slot, new byte[0]));
        assertArrayEquals(payload, store.read(slot, 0, payload.length));
        assertArrayEquals(new byte[0], store.read(slot, payload.length, 0));

        var random = new Random(3);
        for (int i = 0; i < 200; i++) {
            int from = random.nextInt(payload.length + 1);
            int count = random.nextInt(payload.length - from + 1);
            assertArrayEquals(Arrays.copyOfRange(payload, from, from + count), store.read(slot, from, count),
                    "range " + from + "+" + count);
        }
    }

    /**
     * Verifies the completion path of a transfer: {@code assemble} returns the
     * stored bytes followed by the final segment without storing that segment, so
     * a completion that fails validation leaves the partial untouched.
     */
    @Test
    void assembleAddsTheTailWithoutStoringIt() {
        byte[] payload = randomBytes(10_000, 2);
        var slot = op(9, 2);
        store.begin(slot, slot, payload.length, new byte[0]);
        store.append(slot, payload, 0, 6_000);

        assertArrayEquals(payload, store.assemble(slot, Arrays.copyOfRange(payload, 6_000, payload.length)));
        assertEquals(6_000, store.get(slot).receivedLength());
        assertArrayEquals(Arrays.copyOf(payload, 6_000), store.assemble(slot, new byte[0]));
    }

    /**
     * Verifies that slots are independent, that {@code partials()} lists them in
     * slot order, and that {@code begin} restarts a slot: the earlier bytes and
     * the earlier id are gone while the other slot is left alone. {@code remove}
     * reports whether a partial existed.
     */
    @Test
    void beginRestartsASlotAndSlotsAreIndependent() {
        var first = op(5, 1);
        var second = op(3, 1);
        byte[] a = randomBytes(500, 3);
        byte[] b = randomBytes(300, 4);
        store.begin(first, first, a.length, new byte[] { 1 });
        store.append(first, a, 0, 200);
        store.begin(second, second, b.length, new byte[] { 2 });
        store.append(second, b, 0, b.length);

        assertEquals(2, store.size());
        assertFalse(store.isEmpty());
        assertEquals(List.of(second, first),
                store.partials().stream().map(PartialOperationStore.Partial::id).toList());

        var restarted = op(6, 1);
        store.begin(first, restarted, 40, new byte[] { 9 });
        var partial = store.get(first);
        assertEquals(restarted, partial.id());
        assertEquals(40, partial.totalLength());
        assertEquals(0, partial.receivedLength());
        assertArrayEquals(new byte[] { 9 }, partial.signature());
        assertArrayEquals(new byte[0], store.assemble(first, new byte[0]));
        assertArrayEquals(b, store.assemble(second, new byte[0]));
        assertEquals(2, store.size());

        assertTrue(store.remove(first));
        assertFalse(store.remove(first));
        assertNull(store.get(first));
        assertEquals(1, store.size());
        assertTrue(store.remove(second));
        assertTrue(store.isEmpty());
    }

    /**
     * Verifies that misuse is rejected and leaves the stored data unchanged:
     * appending beyond the announced length, appending a range outside the
     * source array, reading outside the received bytes and addressing a slot
     * without partial.
     */
    @Test
    void invalidAccessIsRejected() {
        var slot = op(1, 1);
        var unknown = op(2, 1);
        store.begin(slot, slot, 10, new byte[0]);
        store.append(slot, new byte[6], 0, 6);

        assertThrows(IllegalArgumentException.class, () -> store.append(slot, new byte[5], 0, 5));
        assertThrows(IllegalArgumentException.class, () -> store.append(slot, new byte[3], 2, 2));
        assertThrows(IllegalArgumentException.class, () -> store.read(slot, 4, 3));
        assertThrows(IllegalArgumentException.class, () -> store.read(slot, -1, 1));
        assertThrows(IllegalArgumentException.class, () -> store.append(unknown, new byte[1], 0, 1));
        assertThrows(IllegalArgumentException.class, () -> store.assemble(unknown, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> store.begin(unknown, unknown, -1, new byte[0]));
        assertEquals(6, store.get(slot).receivedLength());
        assertEquals(1, store.size());
    }

    /**
     * Verifies the user-stream slot derivation: a hex node key yields the same
     * slot as the node id, while a key that is no hex node id (it is supplied by a
     * remote peer) yields no slot.
     */
    @Test
    void sourceSlotsAreDerivedFromNodeKeys() {
        var node = node(7);
        assertEquals(PartialOperationStore.sourceSlot(node), PartialOperationStore.sourceSlot(node.hex()));
        assertNull(PartialOperationStore.sourceSlot("not hex"));
        assertNull(PartialOperationStore.sourceSlot("0102"));
    }

    /**
     * Verifies persistence and block accounting: partials survive closing and
     * reopening the file with their bytes, an append after the reopen continues the
     * chain, and the reference count check finds every segment owned by exactly
     * one reference. Replacing a partial with {@code begin} and removing partials
     * releases all their DATA blocks, so that no referenced or unreferenced DATA
     * block is left in the end.
     */
    @Test
    void partialsPersistAndReleaseTheirBlocks() {
        byte[] a = randomBytes(9_000, 5);
        byte[] b = randomBytes(5_000, 6);
        var slotA = op(1, 1);
        var slotB = PartialOperationStore.sourceSlot(node(2));
        store.begin(slotA, slotA, a.length, new byte[] { 1 });
        store.append(slotA, a, 0, 4_000);
        store.begin(slotB, op(8, 2), b.length, new byte[] { 2 });
        store.append(slotB, b, 0, b.length);
        commit();
        storage.close();

        open(false);
        assertEquals(2, store.size());
        assertEquals(op(8, 2), store.get(slotB).id());
        assertArrayEquals(Arrays.copyOf(a, 4_000), store.assemble(slotA, new byte[0]));
        assertArrayEquals(b, store.assemble(slotB, new byte[0]));
        store.append(slotA, a, 4_000, 5_000);
        commit();

        var report = closeAndCheck();
        assertClean(report);
        assertTrue(report.stats.get(Area.DATA).blocks(BlockKind.REFERENCED) > 0);

        open(false);
        assertArrayEquals(a, store.assemble(slotA, new byte[0]));
        store.begin(slotA, slotA, 10, new byte[0]);
        store.remove(slotB);
        commit();
        assertClean(closeAndCheck());

        open(false);
        assertEquals(1, store.size());
        assertEquals(0, store.get(slotA).receivedLength());
        store.remove(slotA);
        commit();
        report = closeAndCheck();
        assertClean(report);
        assertEquals(0, report.stats.get(Area.DATA).blocks(BlockKind.REFERENCED));
    }
}
