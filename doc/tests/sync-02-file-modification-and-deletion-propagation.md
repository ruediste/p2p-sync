# SYNC-02 — File Modification and Deletion Propagation

| Field        | Value          |
| ------------ | -------------- |
| **Test ID**  | SYNC-02        |
| **Feature**  | Shared folders |
| **Priority** | High           |

## Test Case Description

Verify that changing, renaming and deleting a file propagates between the nodes.

## Prerequisites

- The [two-node setup](README.md#two-node-setup) including the folder has been performed.
- SYNC-01 is complete: `hello.txt` exists on both nodes.

## Steps

1. Replace the content on Node A, and wait until Node B has it:

   ```bash
   echo 'Hello P2P Updated' > $FA/hello.txt
   timeout 30 sh -c "until cmp -s $FA/hello.txt $FB/hello.txt; do sleep 0.2; done"; cat $FB/hello.txt
   ```

2. Move the file to a new directory on Node B, and wait until this is visible on Node A:

   ```bash
   mkdir $FB/dir; mv $FB/hello.txt $FB/dir/renamed.txt
   timeout 30 sh -c "until [ -e $FA/dir/renamed.txt ]; do sleep 0.2; done"; ls -lR $FA
   ```

3. Delete the directory on Node B, and wait until it has disappeared on Node A:

   ```bash
   rm -r $FB/dir
   timeout 30 sh -c "while [ -e $FA/dir ]; do sleep 0.2; done"; ls -l $FA $FB
   ```

## Expected Result

- Each change arrives at the other node within a few seconds.
- After the last step, the file does not exist on any node, neither with its old nor with its
  new name.
