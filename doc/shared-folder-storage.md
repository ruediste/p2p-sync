# Shared Folders

A shared folder is a directory tree which is synchronized between the devices of its members. Each shared folder is a separate sync unit of the type `SHARED_FOLDER` (see [Core Concepts](core-concepts.md)), with its own operation history and current state. Users work with the files through a FUSE mount or the folders page, also while the device is offline. Changes are exchanged with the other devices once they can be reached.

This document describes how users access the files, who may do what, how concurrent changes are merged, and how the files and the operations are stored. The underlying B-trees and blocks are described in [Data Storage](data-storage.md).

## Folders of a Profile

Each profile has a list of folders. It is part of the [`PROFILE` sync unit](core-concepts.md#profile-sync-units), so all devices of the profile know it. For each folder, it contains the id of the sync unit and a label, which is only seen by this profile (`SharedUnitListStore`).

Not every device has to download all folders. A local setting of the device, which is not replicated, defines whether it downloads all folders of its profiles or only the selected ones. When changing from all to selected, those downloaded so far are selected, so nothing is removed. A folder created or accepted on a device is always selected there.

The device compares the lists and the setting with the folders it has, and joins or [leaves](core-concepts.md#leaving) units accordingly (`SharedFolderService.update`):

- If a folder is not selected anymore, the device leaves the unit. Its data is removed once another device has received the last changes. If no other device has the folder, the user is warned that the files are lost.
- Removing a folder from the list also ends the membership of the profile. If there is no other member, the folder is deleted.
- If a profile is removed from a device, the device leaves the folders no other profile of the device takes part in.

A device stores each folder once, also if several of its profiles are members.

## Members and Roles

The members and their roles are part of the state of the folder (`SharedUnitMemberStore`):

| Role    | Read files | Change files | Change members |
| ------- | ---------- | ------------ | -------------- |
| Viewer  | yes        |              |                |
| Editor  | yes        | yes          |                |
| Manager | yes        | yes          | yes            |

The profile which creates the folder is its first manager. The profile id is contained in the id of the sync unit, so every device knows it without trusting anybody. Everybody can end their own membership. There is always at least one manager: an operation removing the last one, or giving them another role, has no effect.

Every member is technically able to author any operation. Therefore, each device checks the role of the profile when applying an operation, and ignores the operation if the role does not allow it. As all devices apply the operations in the same order, they arrive at the same result. The role at this position of the order counts: if a member loses the role of an editor, changes made concurrently can turn out to have no effect.

### Inviting

A manager invites one of the contacts with a role. This records the member in the folder, and sends a message with a `SharedUnitInvitation` attachment. It contains the id, the label and the role, and up to 20 members including the sender. It also contains the type of the unit, as [albums](photos.md#albums) are shared in the same way. For albums, it is also [recorded](photos.md#albums) that the invitation has been answered. After accepting the invitation, the folder is added to the list of the profile, and the devices of the profile join it.

A device which joins does not know the members yet. It retrieves the folder from any device which proves to host one of the members listed in the invitation. Thus joining also works if the sender is offline. Other contacts are not asked, as they should not learn about the folder.

### Removing a Member

Removing a member removes the profile from all devices. Devices without any other member are removed from the unit too, as described in [Removing Lost Devices](core-concepts.md#removing-lost-devices), see [Excluded Devices](core-concepts.md#excluded-devices).

The files on the devices of the removed member cannot be taken away. They remain there and can be read, but not changed. The copy does not receive any further changes. Once all other devices have confirmed the removal, only the current state of the files is kept, without the operations.

If the profile is invited again, the device joins again and replaces the copy with the current files. Changes nobody has received, usually because the device was offline when the profile was removed, are lost. Therefore, the user is asked first, either when accepting the invitation or on the folders page, and can save copies of the files before. A copy without such changes is replaced without asking.

The same applies if only the device has been removed, but not the profile, and if a device was offline during both the removal and the new invitation. The question is then shown on the folders page, see [Returning Devices](core-concepts.md#returning-devices).

If two managers remove each other concurrently, the earlier operation wins. A removal has no effect if no active device of another member would remain, as the files would be lost.

## Access via FUSE

Users access the files through a FUSE mount provided by the device, if enabled on the folders page. There is one mount per device. It contains a directory for each profile, with the folders of this profile inside: `<mount>/<profile>/<folder>/...`. The profile directory determines on whose behalf changes are made, and with which role. If several profiles of the device are members of a folder, it is visible in each of their directories.

The mount always contains **all profiles**, independent of the one selected in the application, which the folders page says next to the path. There is no setting to choose them:

- The profile directory determines on whose behalf changes are made. Following the selected profile would close files which are still open in other applications, and change the meaning of paths.
- Hiding a profile would not protect it, as everybody using the application on this computer can select each profile without a password.

The mount has these properties:

- **Single copy.** The files are stored in the `device.db` only. They are not additionally kept in a regular directory on disk, and can only be accessed by other applications while mounted.
- **No change detection.** All local changes pass through the mount and are recorded directly as operations. There is no need to watch or scan a directory.
- **Random access.** Applications read and write arbitrary ranges of a file. A request only touches the affected blocks, and never loads the whole file into memory.
- **Locking.** Handling a request acquires the device lock when accessing the device state (see [Device State Locking](core-concepts.md#device-state-locking)). It does not wait for the network.
- **Errors.** If the device is halted because of an error, requests return an I/O error. In the directory of a viewer, changes are refused with "permission denied".

The mount uses `libfuse3` directly, by the foreign function API of Java (`FuseMount` in the package `fuse`). No other library is needed. Java has to be started with `--enable-native-access=ALL-UNNAMED` to avoid a warning. This has only been tested on Linux with the x86-64 architecture. If FUSE is not available, files can still be added and saved on the folders page. The remains of a mount after a crash are unmounted at the next start.

`SharedFolderFileSystem` implements the file system, and `SharedFolderMountAppCtrl` starts and stops it. `PhotoFileSystem` adds the directory `Photos` to each profile, see [Photos](photos.md#photos-on-the-computer). A folder with this name is shown as `Photos (2)`.

### Writing

Applications split writes into many small requests. An operation for each of them would be too expensive. Therefore, the changes of an open file are collected outside of the replicated state (`FileChange`), shared by all applications which have the file open:

- Adjacent data is combined in memory up to 2 MiB, the size of an external extent block, and then written to the `device.db`. This also happens if nothing was written for a second. The hash of the data is calculated at the same time.
- The collected data is only appended to. A write which continues the last range extends it, any other one adds a range, also when overwriting data collected before. Later ranges replace earlier ones. Overwritten data is therefore stored and transferred as well.
- A single `WRITE` operation is recorded on `fsync`, and when an application closes a file it has opened for writing. The operation takes over the collected data without copying or reading it, whatever its size.
- There are cases with more than one operation: if a file is truncated after data has been collected, or if there are more than 10000 ranges.

Until then, applications on the same device already see the changes, but other devices do not. If the device terminates before, the changes which have not been recorded are lost, as with other file systems.

Many applications save a file by writing a temporary file and renaming it to the existing name. In this case, the existing file keeps its id and takes over the content. Otherwise, saving a file on two devices concurrently would result in two files.

### Changes of Other Devices

Changes received from other devices are visible at once, also in files which are open. The kernel is notified, so it does not show outdated content. Changes collected for an open file remain and are recorded as the later ones.

If a file is deleted or replaced while an application has it open, this application gets an error when continuing to use it. This differs from other file systems, where the previous content remains accessible until the file is closed.

## Concurrent Changes

All changes are operations, which are totally ordered by their Lamport timestamp and applied in this order on each device, see [Distributed Clocks and Ordering](core-concepts.md#distributed-clocks-and-ordering). When all devices have received all operations, they arrive at the same state. An operation which cannot be performed at its position in the order has no effect.

- **The last write wins.** Each write replaces the ranges it contains. Most applications write the whole file when saving, so the later version replaces the earlier one completely. No copy of the earlier version is kept. If only parts of a file are written concurrently, the result contains the parts of both.
- **Deleting wins.** Operations on a file or directory which does not exist anymore have no effect. Deleting a directory also deletes what others have added to it concurrently. Changes made concurrently to a deletion are lost, also if they are later.
- **Same name.** Two entries with the same name can be created concurrently in a directory. Both are kept. The first one is shown with its name, the following ones with a number, such as `file (2).txt`. This name is not stored, so it disappears once one of them is renamed.
- **Cycles.** Moving a directory into itself or into one of its descendants has no effect.
- **Missing target.** Moving something into a directory which has been deleted has no effect, so it stays where it is.

The modification time of a file or directory is part of the operation changing it. Otherwise, it would differ between the devices, and change each time operations are applied again. The times are those of the clock of the author.

## Storage

### File System Tree

All files and directories of a folder are stored in a single B-tree, implemented by `FileTree`. The keys of all entries have the same size and structure:

```C
struct FsTreeKey {
    uint8_t guid[12]; // short GUID of the file or directory
    uint8_t type;     // type of the entry, see FsTreeEntryType
    uint64_t offset;  // depends on the type of the entry
};

enum FsTreeEntryType {
    HEADER,    // metadata of a file or directory
    DIR_ITEM,  // finds an entry of a directory by its name
    DIR_INDEX, // lists the entries of a directory
    DATA,      // a segment of the content of a file
};
```

Every file and directory is uniquely identified by its GUID. All entries belonging to the same file or directory are next to each other in the tree, sorted by `type` and `offset`.

There is one header with the offset 0 for each file and directory. The one of the root directory is only stored once it has been modified.

```C
struct Header {
    uint8_t  flags;            // whether it is a directory, and executable
    uint8_t  parentId[12];     // short GUID of the parent directory
    uint64_t index;            // position in the parent directory, see DIR_INDEX
    uint64_t size;             // in bytes, 0 for a directory
    uint64_t creationTime;     // in nanoseconds since 1970-01-01, as all times
    uint64_t modificationTime;
};
```

#### File Representation

Every file has exactly one header, see above. Its content is stored in separate entries.

The content is divided into segments, each stored in a `DATA` entry. The `offset` of the key is the byte offset within the file. Segments do not overlap. A range without a segment is a hole, which is read as zeros, so extending a file does not need any space.

```C
struct Segment {
    uint8_t kind;      // see SegmentKind
    uint8_t inline[];  // only for INLINE: the data

    // for the other kinds
    uint32_t start;    // where the data starts within the referenced blocks, in bytes
    uint32_t length;
    uint64_t blocks[]; // up to 16 data blocks, or a single external extent block
};

enum SegmentKind {
    INLINE,   // up to 4 KiB, stored in the tree
    BLOCKS,   // up to 64 KiB, in data blocks
    EXTERNAL, // up to 2 MiB, in an external extent block
};
```

The end of the file is given by the `size` in the header.

As a segment references a range of its blocks, the content of blobs can be shared at any offset, such as the data part of an operation or a message attachment. No data is copied, see [Copying Blobs](data-storage.md#copying-blobs). There are two exceptions, so that a few bytes do not keep a whole block in use: less than half a data block, and less than 64 KiB of an external extent block which contains other data too.

Overwriting or removing a part of a segment shortens or splits it. The blocks are not changed, and are freed once no segment and no blob references them anymore. If less than 64 KiB of an external extent block remain in a segment, they are copied.

The classes are `FileTree`, and `FileContent` for the segments.

#### Directory Representation

Each entry of a directory is represented twice in the tree, by a `DIR_INDEX` and a `DIR_ITEM`.

The offset of a `DIR_INDEX` is the index of the entry. An added entry gets the index after the last one, so listing a directory returns the entries in the order in which they were added. A directory can be listed in pages, starting after any index. The value contains the GUID and the name:

```C
struct DirIndex {
    uint8_t guid[12]; // short GUID of the file or directory
    uint8_t name[];   // up to 255 bytes, UTF-8
};
```

The `DIR_ITEM` finds an entry by its name. The offset consists of the first 32 bits of the SHA-256 hash of the name, followed by the index as a 32-bit number. The value is empty. To find a name, all entries with its hash are read, and the names in the corresponding `DIR_INDEX` compared. Thus different names with the same hash, and several entries with the same name, need no special treatment.

### Operations

The operations are stored in the operation list, see [Operation Storage and Synchronization](core-concepts.md#operation-storage-and-synchronization). Each one consists of a `SharedFolderOperationProto`, optionally followed by a data part (see [Operation Parts](core-concepts.md#operation-parts)). They are defined in [shared_folder.proto](../core/src/main/proto/shared_folder.proto):

| Operation      | Effect                                                              | Data part                 |
| -------------- | ------------------------------------------------------------------- | ------------------------- |
| `create`       | creates a file or a directory                                       | the content               |
| `write`        | optionally truncates a file, then writes a list of ranges in order  | the data of all ranges    |
| `modify`       | changes the modification time or the executable flag                |                           |
| `move`         | moves a file or directory, renames it, or both                      |                           |
| `delete`       | deletes a file, or a directory with everything in it                |                           |
| `memberSet`    | adds a member, or changes the role                                  |                           |
| `memberRemove` | removes a member                                                    |                           |

In addition, there are the [operations changing the participants](core-concepts.md#participants-of-a-unit).

- As operations are exchanged between devices, they contain full GUIDs. These are mapped to short GUIDs when an operation is applied.
- A `move` contains the file which had the new name, if there was one. If it still exists when applying the operation, it takes over the content of the moved file, see [Writing](#writing).
- Applying a `create` or `write` references the data of the operation instead of copying it. Its cost depends on the number of ranges, but hardly on the size of the data.
- Symbolic links, hard links, owners and permissions other than the executable flag are not supported.

### Joining

The whole tree is transferred to a device which joins, including the content of the files. The transfer uses the format of `SerializedTree.Files`, which does not depend on the location of the blocks, and preserves holes. After receiving it, `StateCheck`s verify that each entry has a parent, that there are no cycles, and that names and sizes are consistent.

### Performance

Measured in December 2026 with two devices on the same computer, connected by the loopback interface, and 1 GB of heap.

| Case                                                         | Result                                            |
| ------------------------------------------------------------ | ------------------------------------------------- |
| Adding files of 1 GiB                                        | about 290 MB/s                                    |
| Joining a folder with 6 GiB                                  | 53 s, about 120 MB/s                              |
| Space for 6 GiB                                              | 6.2 GB on both devices                            |
| Creating 100000 files of 2 KB, 50 per transaction            | 390 s                                             |
| Creating 200 files, one per transaction                      | 6 to 8 ms per file                                |
| Listing 1000 entries in the folder with 100000 files         | 70 ms                                             |
| Joining the folder with 100000 files                         | 100 s                                             |
| Space for 100000 files of 2 KB                               | 0.9 GB on the author, 0.4 GB on the joined device |
| Exchanging 10000 changes made offline on each of two devices | 45 s in a small folder                            |
| Merging them, in the folder with 100000 files                | 34 s, others wait at most 2 s for the device lock |

Large files are limited by the disk and the hash. The number of operations matters more than the amount of data. Merging earlier operations applies all later ones again, so the time depends on the number of changes made since, but hardly on the size of the folder.
