# Remaining Work

## Shared Folders

**Goal:** a user creates a folder, works with its files through a mounted directory, and finds the same files on all of their devices. The folder can be shared with other users, who can read or change the files. Everything works offline, and changes are merged once the devices can reach each other.

**Not included:** relays, encryption of the data on the devices, downloading only a part of a folder, resolving conflicts manually, restoring deleted files, access from Windows and macOS, a history of file versions.

The design of the file tree is described in [Shared Folders](doc/shared-folder-storage.md). This plan extends it and has precedence where they differ.

### What Exists Already

- `OperationBasedSyncUnit` is independent of the content: merging, snapshots, joining, acknowledgments, truncation, leaving and removing devices can be used as they are.
- `FileTree` stores files and directories in a B-tree with copy-on-write. It is tested, but not used yet. It throws an exception for name collisions and cycles, which can be caused by concurrent changes.
- `BlobPartMap` shares content between the operation log and the state without copying it. This includes the files of a `FileTree`.
- `DeviceState` can only load units of the type `PROFILE`.
- `SerializedTree` transfers trees to a joining device, but not trees with values which reference blocks, such as the `FileTree`.

### Decisions

1. **The last write wins.** Writes are applied in the order of their timestamps, each replacing the ranges it contains. No conflict copies are created. Most applications write the whole file when saving, so the later version replaces the earlier one completely. If two applications only write parts of the same file concurrently, the result contains the parts of both.
2. **Deleting wins.** Operations on a file or directory which does not exist anymore have no effect. Deleting a directory also deletes what others have added to it concurrently. Changes made concurrently to a deletion are therefore lost, also if they are later. In return, neither a trash nor earlier versions have to be kept.
3. **A folder unit is separate from the profiles, and defines their roles.** A device stores each unit once, also if several of its profiles are members.
   - _Viewer:_ can read the files.
   - _Editor:_ can also change files.
   - _Manager:_ can also add and remove profiles, and change their roles.
4. **Each device is configured to download either all folders or only those selected explicitly.** This is a local setting of the device and not replicated. The participation list contains all folders of a profile in both cases.
5. **Roles are checked by the receiving devices.** Every member can author operations technically. Those the role does not allow are ignored by all devices when applying them.

### Concepts

- **Folder unit:** a sync unit of the new type `SHARED_FOLDER`. Its `FullGuid` is generated when creating the folder. The state consists of the file tree, the members, and the devices known already.
- **Participation list:** part of the `ProfileSyncUnit`. Contains the folder units the profile is a member of, with a label for each. As it is replicated, all devices of the profile know the folders.
- **Downloaded folder:** a folder unit this device takes part in, because it is in the participation list of one of its profiles, and is selected or all folders are downloaded. Only then is the device one of the active devices of the unit.
- **Member:** a profile with a role in a folder unit.
- **Profiles of a participant:** the members on whose behalf a device takes part in a unit, part of the replicated state. A device is a single participant per unit. Each operation also contains the profile which made the change, and is signed with the access key of this profile.

### Step 1: FUSE Prototype (done)

Result: the foreign function API of the JDK is used, with `libfuse3`. `jnr-fuse` has been removed.

- Both reach about the same speed with a file system in memory: 700 to 1100 MiB/s for writing, 1500 to 2000 MiB/s for reading. Writing in pieces of 4 KiB reaches 200 to 270 MiB/s.
- `jnr-fuse` only supports FUSE 2 with requests of up to 128 KiB, compared to 1 MiB. It also uses methods of `Unsafe` which are going to be removed from Java.
- An exception leaving a callback terminates the whole JVM. Every callback has to catch all of them, including errors, and return an I/O error.
- The layouts of the C structures depend on the processor architecture. Only x86-64 has been tested.

### Step 2: Synchronize Several Units (done)

The synchronization classes work with any `OperationBasedSyncUnit`, identified by its `FullGuid`. `accessProfiles` defines the profiles which may access a unit. Profile units are transferred first. The transfer of other units is interrupted if a profile unit has changes, and after a minute, so the other peers are used too.

- [x] Test with a second type of unit: a large folder does not delay the changes of a profile, and an interrupted transfer is completed later.

### Step 3: External Extents in the File Tree (done)

The content of files consists of segments which can reference the blocks of blobs, see [File Representation](doc/shared-folder-storage.md#file-representation).

### Step 4: Hashes of Data Parts in the Operation Object (done)

The operation object contains the length and the SHA-256 hash of each data part, and only the object is signed. Thus the hashes are calculated while the data is collected or received, and the data does not have to be read back. Applies to all operations with data parts. Does not depend on the previous steps.

- [x] Add the hash to the description of the data: `FileAttachmentProto` for attachments, `MessageProto` for the text of a message, and the draft operations for the text of a draft.
- [x] The signature of an operation covers the timestamp and the hash of the object. The one of a message covers the hash of the message object, without the fields which are not signed.
- [x] Each type of sync unit determines the expected lengths and hashes of the data parts from the operation object. An operation with a missing or additional part, or one without a hash, is invalid. Otherwise, data could be added which is not covered by the signature.
- [x] Authoring: write the data to the partial message and hash it at the same time, then create the object and sign it. Sending a draft and `MESSAGE_RECEIVE` take over the hashes known already, so the attachments are not read at all.
- [x] Receiving, for the synchronization and the delivery of messages: verify the signature as soon as the object has arrived, before accepting any data. Hash the data as it arrives, and compare at the end of each part. After an interruption, the part received partially is read back once to continue its hash.
- [x] Remove what is not needed anymore: reading back the data in `SyncService` and `PartialMessageService`, `PartsHasher`, and the keep alive messages sent while verifying. The latter remain for reading back data after an interruption.
- [x] Update the sections about signatures in `core-concepts.md` and `messages.md`.
- [x] Tests: changed data, a wrong length, a missing and an additional part are rejected, for operations and messages; an interrupted transfer of a large part; sending a draft with a large attachment does not read its data.

### Step 5: File Tree as Replicated State (done)

- [x] The key signing an operation is not fixed per unit anymore: the operation object contains the public key of the profile, which determines the `ProfileId`. `ProfileSyncUnit` only accepts its owner.
- [x] `SharedFolderSyncUnit` in a new package `folder`, with a `SharedFolderStore` for the file tree, following the [Design Blueprint](doc/design-blueprint.md).
- [x] Protobuf messages for the operations. Compared to the document:
  - `WRITE_FILE` contains a list of ranges and the new size. The data of the ranges is stored one after the other in a single data part, with a single hash, see step 4. The ranges are applied in the order of the list, so a later one replaces the overlapping data of an earlier one. Applying them references the data, see step 3, so the size of the operation hardly matters.
  - Truncating is part of `WRITE_FILE` too: an optional size the file is truncated to before applying the ranges. Thus emptying a file and writing it again is a single operation.
  - Saving a file usually is a single operation, so other devices do not see a partial change. There are exceptions: an `fsync` while writing, truncating after writing, and reaching the maximum number of ranges, which is limited as the object must not exceed 4 MiB.
  - `MOVE` contains the new parent and the new name, and replaces `RENAME`. Applications often do both at once.
  - `MODIFY_FILE` and `MODIFY_DIR` only contain changed attributes. Add the executable flag. Symbolic links are rejected at first.
- [x] Modification times are part of the operations, also those of the directories changed by them. Otherwise, the states of the devices would differ, and change each time operations are replayed. The methods of `FileTree` take them as parameters already.
- [x] Conflicts, the same on all devices as operations are applied in order:
  - _Same name in a directory:_ both entries are kept. The later one is shown with the suffix `(2)`. It is not stored, so it disappears when one of them is renamed.
  - _Cycles:_ a `MOVE` of a directory into itself or a descendant has no effect.
  - _Deletions:_ an operation on a missing entry, or one creating or moving something into a missing directory, has no effect. In the last case, the entry remains at its previous location.
  - _Concurrent writes:_ applied in order, see decision 1.
- [x] Transfer the file tree to joining devices: extend `SerializedTree` such that the content of files is transferred instead of the block offsets. Preserve holes.
- [x] `StateCheck`s: each entry has a parent, there are no cycles, the names are valid, the sizes match.
- [x] Tests: random operations on several devices as in `MergeTest`, comparing the trees; one test per conflict; an operation with a large file does not store its content twice; join with a large file and an interruption; storage check afterwards.

### Step 6: Participation List and Selection (done)

- [x] Operations of the `ProfileSyncUnit`: add a folder with its label, change the label, remove a folder.
- [x] Setting of the device: download all folders, or only the selected ones. Stored locally with the ids of the selected folders. When changing from all to selected, those downloaded so far are selected, so nothing is deleted. A folder created on a device is always selected there.
- [x] A device joins the folder units to be downloaded whenever the participation lists or the setting change.
- [x] When a folder is deselected, the device [leaves](doc/core-concepts.md#leaving) the unit, and removes the data once another device has received the last changes. The profile remains a member. If no other device has the folder, warn that the files are lost.
- [x] Removing a profile from a device: leave the folders no other profile of the device takes part in. For the others, only remove the profile from the profiles of the device.
- [x] Folders page: list, create, rename, select and deselect folders, with the synchronization status and the devices as on the profiles page. Folders which are not downloaded are listed too. Browse a folder, add files and save copies. Thus folders can be used without mounting them, also on systems without FUSE. Save message attachments to a folder without copying their data, see step 3.
- [x] Tests: a folder created on one device appears on another one including its files, or is only listed there if it is not selected; deselecting and selecting again while files are changed on another device; two profiles of the same device share a folder and one of them is removed; UI test.

### Step 7: Access via FUSE (done)

- [x] One mount point per device, containing a directory for each profile, with the folders of the profiles inside it. A single folder can be mounted under multiple profiles. The path determines which profile is used to sign the operations. Mounted when the application starts, if configured. After a crash, unmount the remains of the previous run.
- [x] Reading: list directories in pages, read ranges of files. Inode numbers remain the same while mounted.
- [x] Writing: collect the changes of an open file outside of the state, similar to partial messages, and record a single operation on `fsync` or when closing. Large files must neither be kept in memory nor be written in one transaction.
- [x] Combine consecutive writes. The typical case is copying a large file into the folder, which causes many small writes in a short time:
  - Let the kernel send large requests.
  - Combine adjacent writes in memory up to the size of an external extent block (2 MiB), then write them to the storage at once. Limit the memory used by all open files together. Writes which are not adjacent, or a short time without writes, also trigger writing. Reads return the data in memory too.
  - The operation takes over the collected data by reference. Thus copying a file of many GB results in a single `WRITE_FILE`, and closing the file does not copy the data again. Neither is it read back for the signature, as the hash is calculated while collecting, see step 4.
  - The collected data is only appended to, never changed. A write which continues the last range extends it, any other one adds a range, also if it overwrites data collected already. Reading returns the data of the latest range. Overwritten data is stored and transferred too, but the hash never has to be calculated again.
  - Making the file smaller after data has been collected: record the operation and start a new one, beginning with the truncation.
  - When the maximum number of ranges is reached, record the operation and start a new one, also if the file is still open.
- [x] Transfer of large operations to other devices: check that an interrupted transfer continues where it stopped, and that messages are not delayed, see step 2.
- [x] Remote changes: decide whether an open file keeps the content it had when it was opened. Changes to a file which was deleted meanwhile are discarded, see decision 2. Notify the kernel, so it does not show outdated content.
- [x] Saving via a temporary file: many applications write a new file and rename it to the existing name. Treat replacing a file by a rename as a write to the existing one, so its id is preserved. Otherwise, saving concurrently on two devices would result in two files with the same name.
- [x] Several profiles of a device can take part in a folder with different roles. Changes are made on behalf of the profile whose directory is used, see above. The folder is read-only in the directory of a viewer. A blocked device returns I/O errors instead of hanging.
- [x] Tests: file operations of `java.nio` on a real mount, skipped if FUSE is not available; random operations compared to a normal directory; editing while operations are merged; copying a large file results in a single operation and few transactions, with limited memory and without reading the data back; overwriting and truncating data collected already; more scattered writes than fit into one operation. Manual test with an office application, a text editor and `git`.

### Step 8: Members and Invitations (done)

- [x] Operations: add a member with a role, change the role, remove a member. The creator of the folder is the first manager. There is always at least one manager: an operation removing the last one has no effect.
- [x] `PARTICIPANT_ADD` contains the first profile of the device. Add an operation for further profiles of the same device, and one for removing them.
- [x] The signature is verified before an operation is merged. Applying it checks that the profile is one of the profiles of the authoring device, and has the necessary role. Acknowledging, leaving and adding a joining device is allowed for all roles.
- [x] A device is only added if its profile is a member, and proves this when joining.
- [x] Devices can be removed by their own profiles and by managers. Otherwise, a member who is never online would block truncation for all.
- [x] Removing a member also removes the profile from all devices. Devices without any remaining profile are removed, using the existing `PARTICIPANT_REMOVE`, and do not join again. They keep a read-only copy which is not synchronized anymore, as it cannot be taken away from them. Once the removal is completed, only the current state is kept, without the operations. If the profile is invited again, they join again without publishing old changes. If there are changes nobody has received, the user is asked before the copy is replaced.
- [x] Invitation as message attachment, replacing the `SampleInvite`: contains the unit, the name of the folder and the role. Accepting it adds the folder to the participation list, and selects it on this device. The device then joins using a device of any member listed in the invitation. The contacts are not asked, as they should not learn about the folder.
- [x] Members page of a folder: invite from the contacts, change roles, remove, show the devices of each member.
- [x] Tests: a viewer authors a change; a member is removed while changing files offline; two managers remove each other; accepting on two devices of the same profile; joining from a member other than the sender of the invitation; a member is removed while another member uses the same device.

### Step 9: Documentation and Overall Test

- [x] Update `shared-folder-storage.md`, `core-concepts.md` and `messages.md`, and remove what is not valid anymore.
- [x] Measure with a folder of 100000 files and one with large files: joining, listing, merging after a long time offline, and the space needed. Measured with 6 instead of 50 GiB. See [Performance](doc/shared-folder-storage.md#performance).
- [ ] Manual test with two profiles on two computers: invite, edit concurrently, go offline, delete, remove the member. So far, the [manual tests](doc/tests/README.md) of files have been executed with two devices of one profile on a single computer.

### Risks

- **Large folders:** each merge of an earlier operation replays up to all later ones. A write only references its content, but directories with many entries could be slow. Measure in step 5 already.
- **Snapshots of large folders** are transferred again from the beginning if the base snapshot of the supplier has changed after an interruption. For 50 GiB, this could happen repeatedly. Might require reusing the files received before.

## Afterwards

1. **Small operations are slow:** creating a file takes about 3 ms of computing time, see [Performance](doc/shared-folder-storage.md#performance). About a third is spent on updating the reference counts when committing, and a fifth on the signature.
2. **Latency of requests:** each exchange between two devices takes 40 to 100 ms, also on the same computer. Find out why.
3. **Retrieving from several peers concurrently**, if cycling through them turns out to be too slow. Has to preserve that operations arrive without gaps, and consider that they can arrive before those they build upon.
