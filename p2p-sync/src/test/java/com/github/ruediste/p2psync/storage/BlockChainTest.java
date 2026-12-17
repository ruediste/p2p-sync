package com.github.ruediste.p2psync.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.storage.DataStorage.Area;

/**
 * Verifies that a block chain records its total length in the head block, so
 * reading needs no separately supplied length.
 */
public class BlockChainTest {

    @TempDir
    Path tempDir;

    private String dbPath;
    private DataStorage storage;

    @BeforeEach
    void setUp() {
        dbPath = tempDir.resolve("block-chain.db").toString();
        storage = new DataStorage();
        storage.open(dbPath);
    }

    @AfterEach
    void tearDown() {
        if (storage != null) {
            storage.close();
        }
    }

    /**
     * Stores data spanning multiple DATA blocks, verifies only the head records
     * the total length, then commits, reopens the storage, and verifies the chain
     * round-trips using only the head offset.
     */
    @Test
    void readUsesLengthStoredInHead() {
        byte[] data = new byte[10_000];
        for (int i = 0; i < data.length; i++)
            data[i] = (byte) (i * 31);

        var handle = storage.getRootRefHandle(1, Area.DATA, BlockChain.TYPE);
        handle.blockOffset = BlockChain.write(storage, data);
        assertNotEquals(0, handle.blockOffset);

        var head = storage.readBlock(handle.blockOffset, Area.DATA, BlockChain.TYPE);
        assertTrue(head.isHead());
        assertFalse(storage.readBlock(head.nextOffset, Area.DATA, BlockChain.NEXT_TYPE).isHead());

        storage.commit();
        storage.open(dbPath);

        assertArrayEquals(data, BlockChain.read(storage, handle.blockOffset));
    }

    /**
     * Verifies empty data is represented by head 0 and read back as an empty
     * array.
     */
    @Test
    void emptyChainUsesHeadZero() {
        assertEquals(0, BlockChain.write(storage, new byte[0]));
        assertArrayEquals(new byte[0], BlockChain.read(storage, 0));
    }
}
