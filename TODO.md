# Remaining Work

## Shared Folders

**Goal:** a user creates a folder, works with its files through a mounted directory, and finds the same files on all of their nodes. The folder can be shared with other users, who can read or change the files. Everything works offline, and changes are merged once the nodes can reach each other.

**Not included:** relays, encryption of the data on the nodes, downloading only a part of a folder, resolving conflicts manually, restoring deleted files, access from Windows and macOS, a history of file versions.

The design of the file tree is described in [Shared Folders](doc/shared-folder-storage.md). This plan extends it and has precedence where they differ.

### What Exists Already

- `OperationBasedSyncUnit` is independent of the content: merging, snapshots, joining, acknowledgments, truncation, leaving and removing nodes can be used as they are.
- `FileTree` stores files and directories in a B-tree with copy-on-write. It is tested, but not used yet. It throws an exception for name collisions and cycles, which can be caused by concurrent changes.
- `BlobPartMap` shares content between the operation log and the state without copying it. The `FileTree` cannot take part in this yet: it references each data block of 4 KiB individually, while the data blocks of a blob of 512 KiB or more belong exclusively to its external extent blocks.
- The classes retrieving, supplying and joining (`SyncService`, `SyncResponseService`, `JoinService`, `UnitAccessService`, the notifications and `NodeState`) only know `UserSyncUnit`, and identify a unit by its owner.
- `SerializedTree` transfers trees to a joining node, but not trees with values which reference blocks, such as the `FileTree`.
- The dependency `jnr-fuse` is declared, but not used.

### Decisions

1. **The last write wins.** Writes are applied in the order of their timestamps, each replacing the ranges it contains. No conflict copies are created. Most applications write the whole file when saving, so the later version replaces the earlier one completely. If two applications only write parts of the same file concurrently, the result contains the parts of both.
2. **Deleting wins.** Operations on a file or directory which does not exist anymore have no effect. Deleting a directory also deletes what others have added to it concurrently. Changes made concurrently to a deletion are therefore lost, also if they are later. In return, neither a trash nor earlier versions have to be kept.
3. **A folder unit is separate from the users, and defines their roles.** A node stores each unit once, also if several of its users are members.
   - _Reader:_ can read the files.
   - _Writer:_ can also change files.
   - _Manager:_ can also add and remove users, and change their roles.
4. **Each node is configured to download either all folders or only those selected explicitly.** This is a local setting of the node and not replicated. The participation list contains all folders of a user in both cases.
5. **Roles are checked by the receiving nodes.** Every member can author operations technically. Those the role does not allow are ignored by all nodes when applying them.

### Concepts

- **Folder unit:** a sync unit of the new type `SHARED_FOLDER`. Its `FullGuid` is generated when creating the folder. The state consists of the file tree, the members, and the nodes known already.
- **Participation list:** part of the `UserSyncUnit`. Contains the folder units the user is a member of, with a label for each. As it is replicated, all nodes of the user know the folders.
- **Downloaded folder:** a folder unit this node takes part in, because it is in the participation list of one of its users, and is selected or all folders are downloaded. Only then is the node one of the active nodes of the unit.
- **Member:** a user with a role in a folder unit.
- **Users of a node:** the members on whose behalf a node takes part in a unit, part of the replicated state. A node has a single `AuthorId` per unit. Each operation also contains the user who made the change, and is signed with the key of this user.

### Step 1: Synchronize Several Units

Only restructuring, the behavior does not change.

- [ ] Move what is not specific to users from the synchronization classes to a common base: a unit is identified by its `FullGuid` instead of the owner, and defines which users may access it. `UserSyncUnit` only allows its owner.
- [ ] `NodeState`: load units depending on their type. The key remains the id of the unit, see decision 3.
- [ ] Prove the users which may access the unit instead of the owner. Never send the id of a unit to a node which has not proven one of them.
- [ ] `SyncAppCtrl` and `SyncStatus`: one transfer after the other for all units of a peer. A large folder must not delay messages, so user units come first, and transfers of folders are interrupted if a user unit has changes.
- [ ] Tests: the existing ones; two units of different types in a test, of which one is large.

### Step 2: External Extents in the File Tree

Files can reference the external extent blocks of blobs (see [Blob Data Storage](doc/data-storage.md#blob-data-storage)), each with up to 2 MiB of data. Thus an operation is applied without copying its content, and a message attachment is saved to a folder without storing it twice. Does not depend on step 1.

- [ ] New entry type `EXTERNAL_EXTENT` of the `FileTree`: references an external extent block, and the range of bytes within it which is used. The range is needed as the content of an operation or attachment starts at an arbitrary offset of the file, and as a later write can replace only a part of it.
- [ ] Copy a range of a blob into a file, for any `BlobPartMap` in the same storage: the operation log, messages and drafts. Large ranges are referenced, short ones are copied, so a few bytes do not keep 2 MiB in use. Define the limit.
- [ ] Overwriting and truncating shorten, split or remove the entries, without copying the 2 MiB of the external extent block. A block is freed once nothing references it anymore. Until then, its replaced parts still need space: copy the remaining data if only a small part of a block is still used by a file.
- [ ] Holes: ranges without an entry are read as zeros. Currently, extending a file writes blocks filled with zeros.
- [ ] Update the file representation in `shared-folder-storage.md`, and the section about copying blobs in `data-storage.md`.
- [ ] Tests: random writes, copies from blobs and truncations, compared to a byte array, including offsets which are not aligned to blocks; copying a large blob does not allocate data blocks; the file remains intact after removing the blob, and the other way round; snapshots; storage check afterwards.

### Step 3: Hashes of Data Parts in the Operation Object

The operation object contains the length and the SHA-256 hash of each data part, and only the object is signed. Thus the hashes are calculated while the data is collected or received, and the data does not have to be read back. Currently, the signed hash covers the object followed by the data, so the object has to be complete before hashing can start. Applies to all operations with data parts. Does not depend on the previous steps.

- [ ] Add the hash to the description of the data: `FileAttachmentProto` for attachments, `MessageProto` for the text of a message, and the draft operations for the text of a draft.
- [ ] The signature of an operation covers the timestamp and the hash of the object. The one of a message covers the hash of the message object, without the fields which are not signed.
- [ ] Each type of sync unit determines the expected lengths and hashes of the data parts from the operation object. An operation with a missing or additional part, or one without a hash, is invalid. Otherwise, data could be added which is not covered by the signature.
- [ ] Authoring: write the data to the partial message and hash it at the same time, then create the object and sign it. Sending a draft and `MESSAGE_RECEIVE` take over the hashes known already, so the attachments are not read at all.
- [ ] Receiving, for the synchronization and the delivery of messages: verify the signature as soon as the object has arrived, before accepting any data. Hash the data as it arrives, and compare at the end of each part. After an interruption, the part received partially is read back once to continue its hash.
- [ ] Remove what is not needed anymore: reading back the data in `SyncService` and `PartialMessageService`, `PartsHasher`, and the keep alive messages sent while verifying, if nothing else needs them.
- [ ] Update the sections about signatures in `core-concepts.md` and `messages.md`.
- [ ] Tests: changed data, a wrong length, a missing and an additional part are rejected, for operations and messages; an interrupted transfer of a large part; sending a draft with a large attachment does not read its data.

### Step 4: File Tree as Replicated State

- [ ] The key signing an operation is not fixed per unit anymore: the operation object contains the public key of the user, which determines the `UserId`. `UserSyncUnit` only accepts its owner.
- [ ] `SharedFolderSyncUnit` in a new package `folder`, with a `FolderStore` for the file tree, following the [Design Blueprint](doc/design-blueprint.md).
- [ ] Protobuf messages for the operations. Compared to the document:
  - `WRITE_FILE` contains several ranges and the new size. Truncating is a write without ranges. Saving a file is a single operation, so a partial change is never visible on other nodes. The ranges are stored one after the other in a single data part. Each range has its own hash instead of one for the whole part, see step 3, so they can be collected independently. The number of ranges is limited, as the object must not exceed 4 MiB. Further ranges go to a new operation. Only in this case, a partial change can be visible on other nodes. Applying the operation references them, see step 2, so its size hardly matters.
  - `MOVE` contains the new parent and the new name, and replaces `RENAME`. Applications often do both at once.
  - `MODIFY_FILE` and `MODIFY_DIR` only contain changed attributes. Add the executable flag. Symbolic links are rejected at first.
- [ ] Modification times are part of the operations, also those of the directories changed by them. Currently, the `FileTree` uses the clock of the node when changing something, so the states of the nodes would differ, and change each time operations are replayed. Pass the time to its methods instead.
- [ ] Conflicts, the same on all nodes as operations are applied in order:
  - _Same name in a directory:_ both entries are kept. The later one is shown with the suffix `(2)`. It is not stored, so it disappears when one of them is renamed.
  - _Cycles:_ a `MOVE` of a directory into itself or a descendant has no effect.
  - _Deletions:_ an operation on a missing entry, or one creating or moving something into a missing directory, has no effect. In the last case, the entry remains at its previous location.
  - _Concurrent writes:_ applied in order, see decision 1.
- [ ] Transfer the file tree to joining nodes: extend `SerializedTree` such that the content of files is transferred instead of the block offsets. Preserve holes.
- [ ] `StateCheck`s: each entry has a parent, there are no cycles, the names are valid, the sizes match.
- [ ] Tests: random operations on several nodes as in `MergeTest`, comparing the trees; one test per conflict; an operation with a large file does not store its content twice; join with a large file and an interruption; storage check afterwards.

### Step 5: Participation List and Selection

- [ ] Operations of the `UserSyncUnit`: add a folder with its label, change the label, remove a folder.
- [ ] Setting of the node: download all folders, or only the selected ones. Stored locally with the ids of the selected folders. When changing from all to selected, those downloaded so far are selected, so nothing is deleted. A folder created on a node is always selected there.
- [ ] A node joins the folder units to be downloaded whenever the participation lists or the setting change.
- [ ] When a folder is deselected, the node [leaves](doc/core-concepts.md#leaving) the unit, and removes the data once another node has received the last changes. The user remains a member. If no other node has the folder, warn that the files are lost.
- [ ] Removing a user from a node: leave the folders no other user of the node takes part in. For the others, only remove the user from the users of the node.
- [ ] Folders page: list, create, rename, select and deselect folders, with the synchronization status and the nodes as on the users page. Folders which are not downloaded are listed too. Browse a folder, import and export files. Thus folders can be used without mounting them, also on systems without FUSE. Save message attachments to a folder without copying their data, see step 2.
- [ ] Tests: a folder created on one node appears on another one including its files, or is only listed there if it is not selected; deselecting and selecting again while files are changed on another node; two users of the same node share a folder and one of them is removed; UI test.

### Step 6: Access via FUSE

- [ ] Prototype first: check whether `jnr-fuse` works with the current JDK and FUSE 3, as it is not maintained actively. Also,prototype the foreign function API of the JDK. Measure reading and writing a large file, also depending on the size of the requests. Compare performance
- [ ] One mount point per node, containing a directory for each user, with the folders of the users inside it. A single folder can be mounted under multiple users. The path determines which user is used to sign the operations. Mounted when the application starts, if configured. After a crash, unmount the remains of the previous run.
- [ ] Reading: list directories in pages, read ranges of files. Inode numbers remain the same while mounted.
- [ ] Writing: collect the changes of an open file outside of the state, similar to partial messages, and record a single operation on `fsync` or when closing. Large files must neither be kept in memory nor be written in one transaction.
- [ ] Combine consecutive writes. The typical case is copying a large file into the folder, which causes many small writes in a short time:
  - Let the kernel send large requests, and check whether its writeback cache helps.
  - Combine adjacent writes in memory up to the size of an external extent block (2 MiB), then write them to the storage at once. Limit the memory used by all open files together. Writes which are not adjacent, or a short time without writes, also trigger writing. Reads return the data in memory too.
  - The operation takes over the collected data by reference. Thus copying a file of many GB results in a single `WRITE_FILE`, and closing the file does not copy the data again. Neither is it read back for the signature, as the hash is calculated while collecting, see step 3.
  - A write which continues a range extends its hash, any other one starts a new range. If data collected already is overwritten or truncated, the hash of this range is calculated again when recording the operation, by reading it without holding the node lock.
  - When the maximum number of ranges is reached, record the operation and start a new one, also if the file is still open.
- [ ] Transfer of large operations to other nodes: check that an interrupted transfer continues where it stopped, and that messages are not delayed, see step 1.
- [ ] Remote changes: decide with the prototype whether an open file keeps the content it had when it was opened. Changes to a file which was deleted meanwhile are discarded, see decision 2. Notify the kernel, so it does not show outdated content.
- [ ] Saving via a temporary file: many applications write a new file and rename it to the existing name. Treat replacing a file by a rename as a write to the existing one, so its id is preserved. Otherwise, saving concurrently on two nodes would result in two files with the same name.
- [ ] Several users of a node can take part in a folder with different roles. Changes are made on behalf of the current user of the application. The mount is read-only if this user is a reader. A blocked node returns I/O errors instead of hanging.
- [ ] Tests: file operations of `java.nio` on a real mount, skipped if FUSE is not available; random operations compared to a normal directory; editing while operations are merged; copying a large file results in a single operation and few transactions, with limited memory and without reading the data back; overwriting data collected already; more scattered writes than fit into one operation. Manual test with an office application, a text editor and `git`.

### Step 7: Members and Invitations

- [ ] Operations: add a member with a role, change the role, remove a member. The creator of the folder is the first manager. There is always at least one manager: an operation removing the last one has no effect.
- [ ] `NODE_ADD` contains the first user of the node. Add an operation for further users of the same node, and one for removing them.
- [ ] The signature is verified before an operation is merged. Applying it checks that the user is one of the users of the authoring node, and has the necessary role. Acknowledging, leaving and adding a joining node is allowed for all roles.
- [ ] A node is only added if its user is a member, and proves this when joining.
- [ ] Nodes can be removed by their own users and by managers. Otherwise, a member who is never online would block truncation for all.
- [ ] Removing a member also removes the user from all nodes. Nodes without any remaining user are removed, using the existing `NODE_REMOVE`, and do not join again. They keep their copy as a normal folder which is not synchronized anymore, as it cannot be taken away from them.
- [ ] Invitation as message attachment, replacing the `SampleInvite`: contains the unit, the name of the folder and the role. Accepting it adds the folder to the participation list, and selects it on this node. The node then joins using a node of any member known from the contacts, at first the sender of the invitation.
- [ ] Members page of a folder: invite from the contacts, change roles, remove, show the nodes of each member.
- [ ] Tests: a reader authors a change; a member is removed while changing files offline; two managers remove each other; accepting on two nodes of the same user; joining from a member other than the sender of the invitation; a member is removed while another member uses the same node.

### Step 8: Documentation and Overall Test

- [ ] Update `shared-folder-storage.md`, `core-concepts.md` and `messages.md`, and remove what is not valid anymore.
- [ ] Measure with a folder of 100000 files and one of 50 GiB: joining, listing, merging after a long time offline, and the space needed.
- [ ] Manual test with two users on two computers: invite, edit concurrently, go offline, delete, remove the member.

### Risks

- **`jnr-fuse`** could turn out not to be usable. The prototype of step 6 does not depend on the other steps and can be done first.
- **Large folders:** each merge of an earlier operation replays up to all later ones. A write only references its content, but directories with many entries could be slow. Measure in step 4 already.
- **Snapshots of large folders** are transferred again from the beginning if the base snapshot of the supplier has changed after an interruption. For 50 GiB, this could happen repeatedly. Might require reusing the files received before.

## Afterwards

1. **Latency of requests:** each exchange between two nodes takes 40 to 100 ms, also on the same computer. Find out why.
2. **Retrieving from several peers concurrently**, if cycling through them turns out to be too slow. Has to preserve that operations arrive without gaps, and consider that they can arrive before those they build upon.
