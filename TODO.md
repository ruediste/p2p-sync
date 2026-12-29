# Remaining Work

## Shared Folders

**Goal:** a user creates a folder, works with its files through a mounted directory, and finds the same files on all of their nodes. The folder can be shared with other users, who can read or change the files. Everything works offline, and changes are merged once the nodes can reach each other.

**Not included:** relays, encryption of the data on the nodes, downloading only a part of a folder, access from Windows and macOS, a history of file versions.

The design of the file tree is described in [Shared Folders](doc/shared-folder-storage.md). This plan extends it and has precedence where they differ.

### What Exists Already

- `OperationBasedSyncUnit` is independent of the content: merging, snapshots, joining, acknowledgments, truncation, leaving and removing nodes can be used as they are.
- `FileTree` stores files and directories in a B-tree with copy-on-write. It is tested, but not used yet. It throws an exception for name collisions and cycles, which can be caused by concurrent changes.
- `BlobPartMap` shares content between the operation log and the state without copying it.
- The classes retrieving, supplying and joining (`SyncService`, `SyncResponseService`, `JoinService`, `UnitAccessService`, the notifications and `NodeState`) only know `UserSyncUnit`, and identify a unit by its owner.
- `SerializedTree` transfers trees to a joining node, but not trees with values which reference blocks, such as the `FileTree`.
- The dependency `jnr-fuse` is declared, but not used.

### Decisions to Confirm

These determine the format of the operations or how the application behaves. Each contains a recommendation, on which the steps below are based.

1. **Concurrent writes to the same file: keep both versions.** Merging the written ranges would produce a file nobody has written, which is damaged for most formats. Therefore, a write contains the version of the file it is based on. If this is not the current one, the result is stored as a second file, `report (conflict of <node name>).odt`. _Alternative:_ the last writer wins, which is simpler but loses changes silently.
2. **Deleting a file which is changed concurrently: the change wins.** The file is restored in its directory. If the directory has been deleted as well, the file is moved to the root of the folder. _Alternative:_ the deletion wins.
3. **Each user has a separate copy of a unit.** If two users of the same node share a folder, the node stores it twice. Each `AuthorId` then belongs to exactly one user, and removing a user from the node remains simple. _Alternative:_ share the copy, which saves space in a rare case.
4. **All nodes of a user download all folders** of the participation list. _Alternative:_ choose the folders per node, which is useful for nodes with little space, and could be added later without changing the operations.
5. **Three roles**, as in [Relays](doc/relays.md#shared_folder-syncunit): viewers can read, editors can also change files, managers can also invite and remove members and change roles.
6. **Viewers are checked by the receiving nodes.** Every member can author operations technically. Those a role does not allow are ignored by all nodes when applying them.

### Concepts

- **Folder unit:** a sync unit of the new type `SHARED_FOLDER`. Its `FullGuid` is generated when creating the folder. The state consists of the file tree, the members, and the nodes known already.
- **Participation list:** part of the `UserSyncUnit`. Contains the folder units of the user, with a label for each. As it is replicated, the other nodes of the user join the folders by themselves.
- **Member:** a user with a role in a folder unit. Each node of the unit belongs to a member.
- **Trash:** a hidden directory of the file tree. Deleting moves an entry there. It is removed completely once all nodes have acknowledged the deletion, in the same way as the [removed files of drafts](doc/messages.md#drafts).
- **File version:** the timestamp of the last operation which changed the content of a file.

### Step 1: Synchronize Several Units

Only restructuring, the behavior does not change.

- [ ] Move what is not specific to users from the synchronization classes to a common base: a unit is identified by its `FullGuid` instead of the owner, and defines which users may access it. `UserSyncUnit` only allows its owner.
- [ ] `NodeState`: load units depending on their type. The key consists of the unit and the local user, see decision 3.
- [ ] Prove the users which may access the unit instead of the owner. Never send the id of a unit to a node which has not proven one of them.
- [ ] `SyncAppCtrl` and `SyncStatus`: one transfer after the other for all units of a peer. A large folder must not delay messages, so user units come first, and transfers of folders are interrupted if a user unit has changes.
- [ ] Tests: the existing ones; two units of different types in a test, of which one is large.

### Step 2: File Tree as Replicated State

- [ ] `SharedFolderSyncUnit` in a new package `folder`, with a `FolderStore` for the file tree, following the [Design Blueprint](doc/design-blueprint.md).
- [ ] Protobuf messages for the operations. Compared to the document:
  - `WRITE_FILE` contains several ranges, the new size and the version it is based on. Truncating is a write without ranges. Saving a file is a single operation, so a partial change is never visible on other nodes.
  - `MOVE` contains the new parent and the new name, and replaces `RENAME`. Applications often do both at once.
  - `MODIFY_FILE` and `MODIFY_DIR` only contain changed attributes. Add the executable flag. Symbolic links are rejected at first.
- [ ] Conflicts, the same on all nodes as operations are applied in order:
  - _Same name in a directory:_ both entries are kept. The later one is shown with the suffix `(2)`. It is not stored, so it disappears when one of them is renamed.
  - _Cycles:_ a `MOVE` of a directory into itself or a descendant has no effect.
  - _Parent deleted:_ creating or moving something into a deleted directory restores the directory.
  - _Writes and deletions:_ decisions 1 and 2. For a conflict copy, the previous content has to be available. Keep it until all nodes have acknowledged the write which replaced it. Only the replaced blocks need additional space, but check with a prototype how much the references cost for files of several GiB.
- [ ] Transfer the file tree to joining nodes: extend `SerializedTree` such that the content of files is transferred instead of the block offsets. Preserve holes.
- [ ] `StateCheck`s: each entry has a parent, there are no cycles, the names are valid, the sizes match.
- [ ] Remove content which has been acknowledged by all: trash and previous versions.
- [ ] Tests: random operations on several nodes as in `MergeTest`, comparing the trees; one test per conflict; join with a large file and an interruption; storage check afterwards.

### Step 3: Participation List

- [ ] Operations of the `UserSyncUnit`: add a folder with its label, change the label, leave a folder.
- [ ] A node creates or joins the folder units of the list when the list changes. If a folder is removed from it, the node leaves the unit and removes the data as when [leaving](doc/core-concepts.md#leaving).
- [ ] Removing a user from a node also leaves their folders. Wait until another node has received the last changes of each.
- [ ] Folders page: list, create, rename and leave folders, with the synchronization status and the nodes as on the users page. Browse a folder, import and export files. Thus folders can be used without mounting them, also on systems without FUSE.
- [ ] Tests: a folder created on one node appears on another one including its files; leaving on one node while files are changed on another one; UI test.

### Step 4: Access via FUSE

- [ ] Prototype first: check whether `jnr-fuse` works with the current JDK and FUSE 3, as it is not maintained actively. Otherwise, use the foreign function API of the JDK. Measure reading and writing a large file.
- [ ] One mount point per node, containing a directory for each folder. Mounted when the application starts, if configured. After a crash, unmount the remains of the previous run.
- [ ] Reading: list directories in pages, read ranges of files. Inode numbers remain the same while mounted.
- [ ] Writing: collect the changes of an open file outside of the state, similar to partial messages, and record a single operation on `fsync` or when closing. Large files must neither be kept in memory nor be written in one transaction.
- [ ] Remote changes: an open file keeps its version. Notify the kernel, so it does not show outdated content.
- [ ] Saving via a temporary file: many applications write a new file and rename it to the existing name. Treat replacing a file by a rename as a write to the existing one, so its id is preserved and concurrent changes are recognized.
- [ ] A read-only mount for viewers. A blocked node returns I/O errors instead of hanging.
- [ ] Tests: file operations of `java.nio` on a real mount, skipped if FUSE is not available; random operations compared to a normal directory; editing while operations are merged. Manual test with an office application, a text editor and `git`.

### Step 5: Members and Invitations

- [ ] Operations: add a member with a role, change the role, remove a member. The creator of the folder is the first manager. There is always at least one manager: an operation removing the last one has no effect.
- [ ] `NODE_ADD` contains the user of the node. Operations are signed with the key of this user, and the operation object contains the user, so it can be verified before it is merged. Applying it checks that the user is the one of the node and has the necessary role.
- [ ] A node is only added if its user is a member, and proves this when joining.
- [ ] Nodes can be removed by their own user and by managers. Otherwise, a member who is never online would block truncation for all.
- [ ] Removing a member removes all of their nodes, using the existing `NODE_REMOVE`. The nodes of the removed member do not join again. They keep their copy as a normal folder which is not synchronized anymore, as it cannot be taken away from them.
- [ ] Invitation as message attachment, replacing the `SampleInvite`: contains the unit, the name of the folder and the role. Accepting it adds the folder to the participation list. The node then joins using a node of any member known from the contacts, at first the sender of the invitation.
- [ ] Members page of a folder: invite from the contacts, change roles, remove, show the nodes of each member.
- [ ] Tests: a viewer authors a change; a member is removed while changing files offline; two managers remove each other; accepting on two nodes of the same user; joining from a member other than the sender of the invitation.

### Step 6: Documentation and Overall Test

- [ ] Update `shared-folder-storage.md`, `core-concepts.md` and `messages.md`, and remove what is not valid anymore.
- [ ] Measure with a folder of 100000 files and one of 50 GiB: joining, listing, merging after a long time offline, and the space needed.
- [ ] Manual test with two users on two computers: invite, edit concurrently, go offline, delete, remove the member.

### Risks

- **`jnr-fuse`** could turn out not to be usable. The prototype of step 4 does not depend on the other steps and can be done first.
- **Large folders:** each merge of an earlier operation replays up to all later ones. A write only references its content, but directories with many entries could be slow. Measure in step 2 already.
- **Snapshots of large folders** are transferred again from the beginning if the base snapshot of the supplier has changed after an interruption. For 50 GiB, this could happen repeatedly. Might require reusing the files received before.

## Afterwards

1. **Latency of requests:** each exchange between two nodes takes 40 to 100 ms, also on the same computer. Find out why.
2. **Retrieving from several peers concurrently**, if cycling through them turns out to be too slow. Has to preserve that operations arrive without gaps, and consider that they can arrive before those they build upon.
3. Split `sync.proto`.
