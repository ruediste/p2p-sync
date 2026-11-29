package com.github.ruediste.p2psync.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.StorageCheck;

class BlobStorageTest {
    private static final int ROOT_HANDLE_ID = 1;

    @TempDir
    Path tempDir;

    private Path file;
    private DataStorage dataStorage;
    private BlobStorage blobs;

    @BeforeEach
    void setUp() {
        file = tempDir.resolve("blob.db");
        open(true);
    }

    @AfterEach
    void tearDown() {
        if (dataStorage != null)
            dataStorage.close();
    }

    private void open(boolean format) {
        dataStorage = new DataStorage();
        blobs = new BlobStorage(dataStorage, ROOT_HANDLE_ID);
        if (format)
            dataStorage.format(file.toString());
        else
            dataStorage.open(file.toString());
        blobs.restoreRoot();
    }

    private StorageCheck.Report closeAndCheck() {
        dataStorage.close();
        dataStorage = null;
        var checkStorage = new DataStorage();
        new BlobStorage(checkStorage, ROOT_HANDLE_ID);
        try {
            return StorageCheck.check(checkStorage, file.toString());
        } finally {
            checkStorage.close();
        }
    }

    /**
     * Verifies absent and empty values, large replacement and reopen behavior,
     * removal, and ownership of replaced chain blocks as checked by StorageCheck.
     */
    @Test
    void replacesReopensAndRemovesTheSingleBlob() {
        assertTrue(blobs.get().isEmpty());
        blobs.put(new byte[0]);
        assertArrayEquals(new byte[0], blobs.get().orElseThrow());

        byte[] large = new byte[dataStorage.blockSize(Area.DATA) * 4 + 19];
        for (int i = 0; i < large.length; i++)
            large[i] = (byte) (i * 13);
        blobs.put(large);
        assertArrayEquals(large, blobs.get().orElseThrow());
        blobs.commit();

        byte[] replacement = new byte[] { 9, 8, 7 };
        blobs.put(replacement);
        blobs.commit();
        assertArrayEquals(replacement, blobs.get().orElseThrow());
        var replacementCheck = closeAndCheck();
        assertTrue(replacementCheck.isOk(), () -> String.join("\n", replacementCheck.errors));

        open(false);
        assertArrayEquals(replacement, blobs.get().orElseThrow());
        blobs.remove();
        assertTrue(blobs.get().isEmpty());
        blobs.commit();
        var removalCheck = closeAndCheck();
        assertTrue(removalCheck.isOk(), () -> String.join("\n", removalCheck.errors));
    }
}
