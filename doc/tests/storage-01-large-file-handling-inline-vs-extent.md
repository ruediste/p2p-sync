# STORAGE-01 — Large Files

| Field        | Value                           |
| ------------ | ------------------------------- |
| **Test ID**  | STORAGE-01                      |
| **Feature**  | Storage engine / shared folders |
| **Priority** | Medium                          |

## Test Case Description

Verify that a large file is stored without corruption, transferred to the other device, and
available after a restart.

## Prerequisites

- The [two-device setup](README.md#two-device-setup) including the folder has been performed.
- There are 3 GB of free disk space.

## Steps

1. Copy a large file into the folder on Device A:

   ```bash
   head -c 500M /dev/urandom > $T/large.bin
   time cp $T/large.bin $FA/; cmp $T/large.bin $FA/large.bin
   ls -l $T/*.db
   ```

2. While the file is being transferred, send a message to **Myself** on Device A, and check when it
   arrives on Device B.

3. Wait until the file has arrived on Device B, and compare it:

   ```bash
   timeout 120 sh -c "until [ -e $FB/large.bin ]; do sleep 1; done"; cmp $T/large.bin $FB/large.bin
   ```

4. Overwrite a part of the file on Device B, and compare the files after a moment:

   ```bash
   dd if=/dev/zero of=$FB/large.bin bs=1M seek=100 count=5 conv=notrunc,fsync
   sleep 5; cmp $FA/large.bin $FB/large.bin
   ```

5. Restart Device A with the same database, and compare the files again.

## Expected Result

- The files are the same after each step.
- The file appears on Device B once it is complete, never with a part of the content only.
- `device-a.db` is only slightly larger than the file, so the content is only stored once.
- The message does not have to wait until the file has been transferred.
- The folders are mounted again after the restart.
