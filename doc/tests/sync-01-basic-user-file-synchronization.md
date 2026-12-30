# SYNC-01 — Basic File Synchronization

| Field        | Value          |
| ------------ | -------------- |
| **Test ID**  | SYNC-01        |
| **Feature**  | Shared folders |
| **Priority** | High           |

## Test Case Description

Verify that a file created on Device A appears on Device B.

## Prerequisites

- The [two-device setup](README.md#two-device-setup) including the folder has been performed.

## Steps

1. Create a file on Device A, and read it there:

   ```bash
   echo 'Hello P2P' > $FA/hello.txt; cat $FA/hello.txt
   ```

2. Wait until the file appears on Device B, and compare it:

   ```bash
   timeout 30 sh -c "until [ -e $FB/hello.txt ]; do sleep 0.2; done"
   cmp $FA/hello.txt $FB/hello.txt; stat $FA/hello.txt $FB/hello.txt
   ```

3. Click **Show files** on the **Folders** page of Device B.

## Expected Result

- The file appears within a few seconds, with the same content, size and modification time.
- The **Folders** page of Device B lists the file.
- No error is shown in either status bar.
