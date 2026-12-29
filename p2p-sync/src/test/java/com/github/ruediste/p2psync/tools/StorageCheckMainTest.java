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

import com.github.ruediste.p2psync.message.TestMessages;
import com.github.ruediste.p2psync.node.Node;

/** Verifies the command line tool checking a node database. */
public class StorageCheckMainTest {
    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    private int run(Path path) {
        var stream = new PrintStream(output);
        return StorageCheckMain.run(path, stream, stream);
    }

    /**
     * Checks the database of a node containing users and a message with a file.
     * Verifies that the check passes, and that all root handles are known, as their
     * blocks would be reported as unreferenced otherwise.
     */
    @Test
    void nodeDatabasePasses() throws Exception {
        Path db = tempDir.resolve("node.db");
        Path file = Files.write(tempDir.resolve("file"), new byte[1_000_000]);
        try (Node node = new Node()) {
            node.start(db.toString());
            var alice = node.createUser("Alice");
            var bob = node.createUser("Bob");
            TestMessages.send(node, alice, bob, "hello", List.of(file));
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
