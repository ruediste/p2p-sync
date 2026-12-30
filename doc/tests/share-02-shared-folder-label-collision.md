# SHARE-02 — Folders with the Same Name

| Field        | Value                   |
| ------------ | ----------------------- |
| **Test ID**  | SHARE-02                |
| **Feature**  | Shared folders / labels |
| **Priority** | Medium                  |

## Test Case Description

Verify that two folders of a user with the same name can both be used.

## Prerequisites

- The [common prerequisites](README.md#common-prerequisites) are met.
- Node A with the user `alice` and Node B with the user `bob` are running and connected. Both
  users have each other in the contacts, linked by the user id.
- Alice has created the folder `Team`. The folders are mounted on both nodes, see step 6 of the
  [two-node setup](README.md#two-node-setup).

## Steps

1. Create a folder `Team` on Node B too, with a file `bob.txt` in it.

2. On Node A, create a file `alice.txt` in the folder, and invite `bob`. Accept the invitation on
   Node B.

3. List the folders and their files on Node B:

   ```bash
   ls $T/mount-b/bob/*
   ```

4. Rename one of the folders on Node B.

## Expected Result

- Both folders are listed under different names. One of them has a number appended.
- Each contains its own file.
- After renaming one of them, both are shown with their own names. The name on Node A does not
  change.
