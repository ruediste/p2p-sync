package com.github.ruediste.p2psync.tools;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import com.github.ruediste.p2psync.device.DeviceState;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.StorageCheck;

/**
 * Runs a read-only {@link StorageCheck} on a device database and prints the
 * result and block statistics. Do not run it while the device is running.
 */
public class StorageCheckMain {

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("Usage: StorageCheckMain <device-database>");
            System.exit(2);
            return;
        }
        System.exit(run(Path.of(args[0]), System.out, System.err));
    }

    /**
     * Checks the given file and returns the process exit code (0 = passed,
     * 1 = check failed, 2 = invalid arguments). Exposed for tests.
     */
    static int run(Path deviceDb, PrintStream out, PrintStream err) {
        deviceDb = deviceDb.toAbsolutePath().normalize();
        if (!Files.isRegularFile(deviceDb)) {
            err.println("Not a file: " + deviceDb);
            return 2;
        }
        var storage = new DataStorage();
        // registers the root handles, without them the blocks of the device cannot be
        // found
        new DeviceState(storage);
        var report = StorageCheck.check(storage, deviceDb.toString());
        report.print(out);
        return report.isOk() ? 0 : 1;
    }

}
