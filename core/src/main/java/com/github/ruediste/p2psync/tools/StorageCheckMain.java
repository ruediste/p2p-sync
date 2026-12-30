package com.github.ruediste.p2psync.tools;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import com.github.ruediste.p2psync.node.NodeState;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/**
 * Runs a read-only {@link StorageCheck} on a node database and prints the
 * result and block statistics. Do not run it while the node is running.
 */
public class StorageCheckMain {

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: StorageCheckMain <node-database>");
            System.exit(2);
            return;
        }
        System.exit(run(Path.of(args[0]), System.out, System.err));
    }

    /**
     * Checks the given file and returns the process exit code (0 = passed,
     * 1 = check failed, 2 = invalid arguments). Exposed for tests.
     */
    static int run(Path nodeDb, PrintStream out, PrintStream err) {
        nodeDb = nodeDb.toAbsolutePath().normalize();
        if (!Files.isRegularFile(nodeDb)) {
            err.println("Not a file: " + nodeDb);
            return 2;
        }
        var storage = new DataStorage();
        // registers the root handles, without them the blocks of the node cannot be
        // found
        new NodeState(storage);
        var report = StorageCheck.check(storage, nodeDb.toString());
        report.print(out);
        return report.isOk() ? 0 : 1;
    }

}
