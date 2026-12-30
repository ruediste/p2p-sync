# FAILURE-02 — Abrupt Process Termination

| Field        | Value                          |
| ------------ | ------------------------------ |
| **Test ID**  | FAILURE-02                     |
| **Feature**  | Persistence / crash resilience |
| **Priority** | High                           |

## Test Case Description

Verify that a node recovers without structural corruption when its process is
killed abruptly, and that previously committed operations are preserved.

## Prerequisites

- Common prerequisites from [README.md](README.md) are met.
- Node A is running with a user `alice`.
- A folder `Documents` has been created and mounted, see the
  [two-node setup](README.md#two-node-setup).
- The tester can kill the Java process abruptly (for example `kill -9`).

## Steps

1. On Node A, write a file, and start writing another one:

   ```bash
   echo 'Committed before crash' > $FA/crash.txt
   head -c 2G /dev/urandom > $FA/interrupted.bin &
   ```

2. Confirm that the content of `crash.txt` is readable.

3. While the second file is being written, kill the Node A process abruptly with `kill -9` (or the platform
   equivalent), without closing the window and without a graceful shutdown.

4. Restart Node A with the same `node.db` path.

5. Verify that the node opens, the user list is present, and the file is
   readable.

6. Stop Node A cleanly and run the storage check:

   ```bash
   mvn compile org.codehaus.mojo:exec-maven-plugin:3.5.0:java \
     -Dexec.mainClass=com.github.ruediste.p2psync.tools.StorageCheckMain \
     -Dexec.args="/absolute/path/node-a.db"
   ```

## Expected Result

- Node A opens without a storage-format, root-block, or reference-count error.
- User `alice` is still configured and the node peer ID is unchanged.
- The folders are mounted again. The remains of the previous mount do not have to be removed
  manually.
- `crash.txt` contains `Committed before crash`, because the change is recorded when the file
  is closed. `interrupted.bin` is empty.
- If the kill interrupted an operation before its commit point, that operation
  may be absent, but no partially written or corrupted tree is exposed.
- The storage check exits with status `0` and reports no structural errors.
