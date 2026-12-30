package com.github.ruediste.p2psync.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.message.TestMessages;

/** Verifies the command line tool checking a device database. */
public class StorageCheckMainTest {
    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    private int run(Path path) {
        var stream = new PrintStream(output);
        return StorageCheckMain.run(path, stream, stream);
    }

    /**
     * Checks the database of a device containing profiles and a message with a file.
     * Verifies that the check passes, and that all root handles are known, as their
     * blocks would be reported as unreferenced otherwise.
     */
    @Test
    void deviceDatabasePasses() throws Exception {
        Path db = tempDir.resolve("device.db");
        Path file = Files.write(tempDir.resolve("file"), new byte[1_000_000]);
        try (Device device = new Device()) {
            device.start(db.toString());
            var alice = device.createProfile("Alice");
            var bob = device.createProfile("Bob");
            TestMessages.send(device, alice, bob, "hello", List.of(file));
        }
        assertEquals(0, run(db), output::toString);
        assertFalse(output.toString().contains("not registered"), output::toString);
    }

    /**
     * Verifies the exit code for a missing file, and that the file is not created.
     */
    @Test
    void missingFileIsReported() {
        Path missing = tempDir.resolve("missing.db");
        assertEquals(2, run(missing));
        assertFalse(Files.exists(missing));
    }
}
