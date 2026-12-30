# SHARE-01 — Shared Folder Members and Roles

| Field        | Value                  |
| ------------ | ---------------------- |
| **Test ID**  | SHARE-01               |
| **Feature**  | Shared folders / roles |
| **Priority** | High                   |

## Test Case Description

Verify that another user can be invited to a folder, that the role determines whether files can
be changed, and that a removed member does not receive any further changes.

## Prerequisites

- The [common prerequisites](README.md#common-prerequisites) are met.
- Node A with the user `alice` and Node B with the user `bob` are running and connected. Both
  users have each other in the contacts, linked by the user id.
- Alice has created the folder `Team`. The folders are mounted on both nodes, see step 6 of the
  [two-node setup](README.md#two-node-setup).

## Steps

1. Create a file on Node A:

   ```bash
   echo Alice > $T/mount-a/alice/Team/notes.txt
   ```

2. On Node A, click **Members** of the folder on the **Folders** page. Invite `bob` as **reader**.

3. On Node B, open the message on the **Messages** page and click **Accept**.

4. When the folder is available, read the file on Node B, and try to change and to delete it:

   ```bash
   F=$T/mount-b/bob/Team; cat $F/notes.txt
   echo Bob > $F/notes.txt; rm $F/notes.txt; touch $F/new.txt
   ```

5. On Node A, change the role of `bob` to **writer**. Repeat the first command on Node B:

   ```bash
   echo Bob > $F/notes.txt
   ```

6. On Node A, remove `bob` from the folder. Change the file on Node A afterwards, and read it on
   Node B.

7. Invite `bob` again as writer, and accept the invitation.

8. Stop Node A. Create a file on Node B, and stop Node B. Start Node A, remove `bob`, and start
   Node B. When Node B shows that the user has been removed, invite `bob` again as writer.

9. On Node B, click **Replace copy…** of the folder on the **Folders** page, and confirm.

## Expected Result

- Step 2: the member is shown with "Has not accepted the invitation yet".
- Step 4: the content is `Alice`. All changes are rejected with "Permission denied".
- Step 5: the change succeeds, and arrives on Node A.
- Step 6: Node B shows that the user has been removed from the folder. The files can still be read,
  with the previous content, but not changed.
- Step 7: the folder contains the current files of Node A again, and can be changed. There is no
  question, since all changes of Node B had been received.
- Step 8: Node B still has the file, and shows that its copy contains changes no other node has
  received.
- Step 9: the folder contains the files of Node A, without the file created on Node B.
