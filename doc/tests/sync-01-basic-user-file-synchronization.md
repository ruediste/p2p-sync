# SYNC-01 — Basic File Synchronization

| Field        | Value          |
| ------------ | -------------- |
| **Test ID**  | SYNC-01        |
| **Feature**  | Shared folders |
| **Priority** | High           |

## Test Case Description

Verify that a file created on Node A appears on Node B.

## Prerequisites

- The [two-node setup](README.md#two-node-setup) including the folder has been performed.

## Steps

1. Create a file on Node A, and read it there:

   ```bash
   echo 'Hello P2P' > $FA/hello.txt; cat $FA/hello.txt
   ```

2. Wait until the file appears on Node B, and compare it:

   ```bash
   timeout 30 sh -c "until [ -e $FB/hello.txt ]; do sleep 0.2; done"
   cmp $FA/hello.txt $FB/hello.txt; stat $FA/hello.txt $FB/hello.txt
   ```

3. Click **Show files** on the **Folders** page of Node B.

## Expected Result

- The file appears within a few seconds, with the same content, size and modification time.
- The **Folders** page of Node B lists the file.
- No error is shown in either status bar.
