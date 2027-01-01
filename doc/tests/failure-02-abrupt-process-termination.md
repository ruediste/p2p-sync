# FAILURE-02 — Abrupt Process Termination

| Field        | Value                          |
| ------------ | ------------------------------ |
| **Test ID**  | FAILURE-02                     |
| **Feature**  | Persistence / crash resilience |
| **Priority** | High                           |

## Test Case Description

Verify that a device recovers without structural corruption when its process is
killed abruptly, and that previously committed operations are preserved.

## Prerequisites

- Common prerequisites from [README.md](README.md) are met.
- Device A is running with a profile `alice`.
- A folder `Documents` has been created and mounted, see the
  [two-device setup](README.md#two-device-setup).
- The tester can kill the Java process abruptly (for example `kill -9`).

## Steps

1. On Device A, write a file, and start writing another one:

   ```bash
   echo 'Committed before crash' > $FA/crash.txt
   head -c 2G /dev/urandom > $FA/interrupted.bin &
   ```

2. Confirm that the content of `crash.txt` is readable.

3. While the second file is being written, kill the Device A process abruptly with `kill -9` (or the platform
   equivalent), without closing the window and without a graceful shutdown.

4. Restart Device A with the same `device.db` path.

5. Verify that the device opens, the profile list is present, and the file is
   readable.

6. Stop Device A cleanly and run the storage check:

   ```bash
   mvn test-compile exec:java \
     -Dexec.mainClass=com.github.ruediste.p2psync.tools.StorageCheckMain \
     -Dexec.args="/absolute/path/device-a.db"
   ```

## Expected Result

- Device A opens without a storage-format, root-block, or reference-count error.
- Profile `alice` is still configured and the `PeerId` of the device is unchanged.
- The folders are mounted again. The remains of the previous mount do not have to be removed
  manually.
- `crash.txt` contains `Committed before crash`, because the change is recorded when the file
  is closed. `interrupted.bin` is empty.
- If the kill interrupted an operation before its commit point, that operation
  may be absent, but no partially written or corrupted tree is exposed.
- The storage check exits with status `0` and reports no structural errors.
