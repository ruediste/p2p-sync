# SHARE-02 — Folders with the Same Name

| Field        | Value                   |
| ------------ | ----------------------- |
| **Test ID**  | SHARE-02                |
| **Feature**  | Shared folders / labels |
| **Priority** | Medium                  |

## Test Case Description

Verify that two folders of a profile with the same name can both be used.

## Prerequisites

- The [common prerequisites](README.md#common-prerequisites) are met.
- Device A with the profile `alice` and Device B with the profile `bob` are running and connected. Both
  profiles have each other in the contacts, linked by the profile id.
- Alice has created the folder `Team`. The folders are mounted on both devices, see step 6 of the
  [two-device setup](README.md#two-device-setup).

## Steps

1. Create a folder `Team` on Device B too, with a file `bob.txt` in it.

2. On Device A, create a file `alice.txt` in the folder, and invite `bob`. Accept the invitation on
   Device B.

3. List the folders and their files on Device B:

   ```bash
   ls $T/mount-b/bob/*
   ```

4. Rename one of the folders on Device B.

## Expected Result

- Both folders are listed under different names. One of them has a number appended.
- Each contains its own file.
- After renaming one of them, both are shown with their own names. The name on Device A does not
  change.
