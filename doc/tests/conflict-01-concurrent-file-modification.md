# CONFLICT-01 — Concurrent File Modification

| Field        | Value                                        |
| ------------ | -------------------------------------------- |
| **Test ID**  | CONFLICT-01                                  |
| **Feature**  | Conflict resolution / deterministic ordering |
| **Priority** | High                                         |

## Test Case Description

Verify that two devices which change the same files while disconnected have the same files after
reconnecting, see [Concurrent Changes](../shared-folder-storage.md#concurrent-changes).

## Prerequisites

- The [two-device setup](README.md#two-device-setup) including the folder has been performed.
- The connection can be [interrupted](README.md#interrupting-the-connection).

## Steps

1. Create the files on Device A and wait until Device B has them:

   ```bash
   echo Initial > $FA/conflict.txt; mkdir $FA/deleted; echo x > $FA/deleted/file.txt
   ```

2. Interrupt the connection.

3. Make changes on both devices:

   ```bash
   echo 'Version A' > $FA/conflict.txt; echo A > $FA/new.txt; rm -r $FA/deleted
   echo 'Version B' > $FB/conflict.txt; echo B > $FB/new.txt; echo changed > $FB/deleted/file.txt
   ```

4. Check that each device shows its own changes.

5. Restore the connection. Wait until the devices have the same files:

   ```bash
   timeout 90 sh -c "until diff -r $FA $FB > /dev/null; do sleep 1; done"; grep -r . $FA
   ```

## Expected Result

- `conflict.txt` contains either `Version A` or `Version B`, the same on both devices, and not a
  mixture.
- There are the files `new.txt` and `new (2).txt`, containing `A` and `B`.
- The directory `deleted` does not exist, although a file in it was changed.
