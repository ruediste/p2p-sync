package com.github.ruediste.p2psync.storage;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Runs a read-only {@link StorageCheck} on a SimpleFuseFS backing file or a
 * node data file and prints the result and block statistics. Do not run on a
 * mounted file.
 */
public class StorageCheckMain {

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: StorageCheckMain <backing-file>");
            System.exit(2);
            return;
        }
        System.exit(run(Path.of(args[0]), System.out, System.err));
    }

    /**
     * Checks the given file and returns the process exit code (0 = passed,
     * 1 = check failed, 2 = invalid arguments). Exposed for tests.
     */
    static int run(Path backingFile, PrintStream out, PrintStream err) {
        backingFile = backingFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(backingFile)) {
            err.println("Not a file: " + backingFile);
            return 2;
        }
        var storage = new DataStorage();
        // todo: register storage check handles
        var report = StorageCheck.check(storage, backingFile.toString());
        report.print(out);
        return report.isOk() ? 0 : 1;
    }

}
