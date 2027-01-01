# SHARE-01 — Shared Folder Members and Roles

| Field        | Value                  |
| ------------ | ---------------------- |
| **Test ID**  | SHARE-01               |
| **Feature**  | Shared folders / roles |
| **Priority** | High                   |

## Test Case Description

Verify that another profile can be invited to a folder, that the role determines whether files can
be changed, and that a removed member does not receive any further changes.

## Prerequisites

- The [common prerequisites](README.md#common-prerequisites) are met.
- Device A with the profile `alice` and Device B with the profile `bob` are running and connected. Both
  profiles have each other in the contacts, linked by the profile id.
- Alice has created the folder `Team`. The folders are mounted on both devices, see step 6 of the
  [two-device setup](README.md#two-device-setup).

## Steps

1. Create a file on Device A:

   ```bash
   echo Alice > $T/mount-a/alice/Team/notes.txt
   ```

2. On Device A, click **Members** of the folder on the **Folders** page. Invite `bob` as **viewer**.

3. On Device B, open the message on the **Messages** page and click **Accept**.

4. When the folder is available, read the file on Device B, and try to change and to delete it:

   ```bash
   F=$T/mount-b/bob/Team; cat $F/notes.txt
   echo Bob > $F/notes.txt; rm $F/notes.txt; touch $F/new.txt
   ```

5. On Device A, change the role of `bob` to **editor**. Repeat the first command on Device B:

   ```bash
   echo Bob > $F/notes.txt
   ```

6. On Device A, remove `bob` from the folder. Change the file on Device A afterwards, and read it on
   Device B.

7. Invite `bob` again as editor, and accept the invitation.

8. Stop Device A. Create a file on Device B, and stop Device B. Start Device A, remove `bob`, and start
   Device B. When Device B shows that the profile has been removed, invite `bob` again as editor.

9. On Device B, click **Replace the files…** of the folder on the **Folders** page, and confirm.

## Expected Result

- Step 2: the member is shown with "Has not accepted the invitation yet".
- Step 4: the content is `Alice`. All changes are rejected with "Permission denied".
- Step 5: the change succeeds, and arrives on Device A.
- Step 6: Device B shows that the profile has been removed from the folder. The files can still be read,
  with the previous content, but not changed.
- Step 7: the folder contains the current files of Device A again, and can be changed. There is no
  question, since all changes of Device B had been received.
- Step 8: Device B still has the file, and shows that its copy contains changes no other device has
  received.
- Step 9: the folder contains the files of Device A, without the file created on Device B.
