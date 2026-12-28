# Shared Folders

A shared folder is a directory tree which is synchronized between the nodes of a set of users. Each shared folder is a separate sync unit (see [Core Concepts](core-concepts.md)), with its own operation history and current state. Users work with the files through a FUSE mount, also while the node is offline. Changes are exchanged with the other nodes once they can be reached.

This document describes how users access the files, how concurrent changes are synchronized, and how the file system tree and the operations are stored. The underlying B-trees and blocks are described in [Data Storage](data-storage.md).

## Access via FUSE

Users access shared folders through a FUSE mount provided by the node. Note: this is not implemented yet.

- **Single copy.** The files are stored in the `node.db` only. They are not additionally kept in a regular directory on disk, and are only accessible while the folder is mounted.
- **No change detection.** All local changes pass through the mount and are recorded directly as operations. There is no need to watch or scan a directory.
- **Remote changes.** Operations received from other nodes become visible in the mount once they have been applied to the file system tree.
- **Random access.** Applications read and write arbitrary ranges of a file. A request must only touch the affected blocks, never load the whole file into memory.
- **Write buffering.** The kernel splits writes into many small requests. To avoid an operation for each of them, the writes to an open file are buffered and combined. They are recorded as operations and saved at the latest on `fsync` or when the file is closed. Until then, reads through the mount already return the buffered data, but other nodes do not see it.
- **Locking.** Handling a request acquires the node lock when accessing the node state (see [Node State Locking](core-concepts.md#node-state-locking)). It must not wait for the network while holding the lock.

## Synchronization Algorithm

We use Kleppmanns approach for managing concurrent modifications and ensuring consistency across distributed nodes. All updates to the file system are represented in operations, which are totally ordered using the distributed lamport clock combined with the node key hash as a tie breaker. Each node seeks to obtain all operations from all other nodes. When all nodes have obtained all operations, they converge to the same state.

### File System Tree

A file system tree contains a full representation of the file system's hierarchical structure, including files and directories. It contains different types of entries. The keys of all entries have the same size and structure:

```C
struct FsTreeKey {
    uint8_t guid[12]; // short GUID of the file or directory
    uint8_t type;     // type of the entry, see FsTreeEntryType
    uint64_t offset;  // depends on the type of the entry
};

enum FsTreeEntryType {
    FILE_HEADER,  // header of a file or directory
    DIR_HEADER,   // header of a directory
    DIR_ITEM,    // name lookup entry of a directory
    DIR_INDEX,   // sequential entry of a directory
    INLINE_DATA, // inlined data of a file
    EXTENT_DATA,    // reference to blocks containing the file data
};
```

Every file and directory is uniquely identified by its GUID, which serves as the `guid` component of the key. All entries belonging to the same file or directory are clustered together in the tree, sorted by `type` and `offset`.

#### File Representation

Every file has exactly one header (`FILE_HEADER`, offset 0) storing the basic metadata.

```C
struct FileHeader {
    uint8_t parentId[12];      // short GUID of the parent directory of the file
    uint64_t size;       // size of the file in bytes
    uint64_t creationTime;      // creation time
    uint64_t modificationTime;      // last modification time
};
```

The data is stored using `INLINE_DATA` entries for short data and `EXTENT_DATA` entries for longer data. The `offset` of the key is the byte offset within the file.

- `INLINE_DATA`: contains up to 4 KiB of the file content. There can be multiple entries per file.
- `EXTENT_DATA`: contains an array of offsets of the data blocks containing the file content.

The size of the entries is given by the size of the B-tree item, and the end of the file by the `size` in the header.

#### Directory Representation

Every directory has exactly one header (`DIR_HEADER`, offset 0) storing the basic metadata.

```C
struct DirHeader {
    uint8_t parentId[12];      // short GUID of the parent directory; For the root, the GUID of the root itself (loop)
    uint64_t creationTime;      // creation time
    uint64_t modificationTime;      // last modification time
};
```

Every entry in a directory is represented by two entries, one for the name lookup (`DIR_ITEM`) and one for the sequential index (`DIR_INDEX`).

For the `DIR_ITEM` keys, the `offset` contains a CRC32c hash of the entry name, enabling fast name lookups. Do handle hash collisions, the value contains a list of names and file/dir references.

```C
// total size limited to 4KB, otherwise spill tree is used and count is set to 0
struct DirItem {
    uint64_t spillTreeRoot; // offset to the spill tree containing additional name entries if the inline array is full. Set to 0 if not used.
    uint8_t nameCount;
    NameEntry nameEntries[];   // array of name entries
};

struct NameEntry {
    uint8_t locationGuid[12]; // short GUID of the referenced file or directory
    uint8_t locationType;     // type of the referenced inode, `FILE_HEADER` or `DIR_HEADER`
    uint8_t nameLength;       // length of the entry name
    uint8_t name[];           // the entry name
};
```

The name spill tree uses a SHA-256 hash of the entry name as the key, combined with an incrementing key (32-bit, incrementing the max key seen so far for this particular hash). The long hash value prevents CRC32 hash collision attacks combined with birthday attacks.

```C
struct NameSpillTreeKey {
    uint8_t hash[32]; // full SHA-256 hash of the entry name (256-bit)
    uint32_t incrementingKey; // incrementing key for this particular hash
};

struct NameSpillTreeValue {
    uint8_t locationGuid[12]; // short GUID of the referenced file or directory
    uint8_t locationType;     // type of the referenced inode, `FILE_HEADER` or `DIR_HEADER`
    uint8_t name[];           // the entry name
};
```

The length of the name is implicitly determined by the size of the tree item.

For the `DIR_INDEX` keys, the `offset` contains a sequential counter based on the creation order of the entries, enabling efficient sequential reads. The offsets are monotonically increasing and derived from the last `DIR_INDEX` entry already present. They allow efficient iteration over the directory entries in the order they were created, improving data locality when accessing the referenced files or directories.

```C
struct DirIndex {
    uint8_t locationGuid[12]; // short GUID of the referenced file or directory
    uint8_t locationType;     // type of the referenced inode, `FILE_HEADER` or `DIR_HEADER`
    uint8_t name[];           // the entry name
};
```

The length of the name is implicitly determined by the size of the tree item.

### Operations

Note: the operations of shared folders are not implemented yet.

The operations are stored in the operation list, see [Operation Storage and Synchronization](core-concepts.md#operation-storage-and-synchronization). Each operation consists of the operation object, a protobuf message, optionally followed by a data part (see [Operation Parts](core-concepts.md#operation-parts)). The following operations are defined:

| Operation     | Effect                                           | Part 1              |
| ------------- | ------------------------------------------------ | ------------------- |
| `CREATE_FILE` | create a new file, including its initial content | the initial content |
| `MODIFY_FILE` | modify the metadata of an existing file          |                     |
| `WRITE_FILE`  | write data to an existing file                   | the data to write   |
| `CREATE_DIR`  | create a new directory                           |                     |
| `MODIFY_DIR`  | modify the metadata of an existing directory     |                     |
| `MOVE`        | move a file or directory to a new location       |                     |
| `RENAME`      | rename a file or directory                       |                     |
| `DELETE`      | delete a file or directory                       |                     |

The structures below show the content of the operation objects. As operations are exchanged between nodes, they contain full GUIDs. These are mapped to short GUIDs when an operation is applied.

#### Create File Operation

```C
struct CreateFile {
    FILE_HEADER fileHeader;   // the file header containing metadata (size, timestamps, ...)
    string name;            // the file name
};
```

The parent directory GUID is stored in the `fileHeader` of the file. The content of the file is stored in part 1.

#### Modify File Operation

```C
struct ModifyFile {
    FullGuid id; // GUID of the file to be modified
    FILE_HEADER fileHeader;   // the updated file header containing metadata (size, timestamps, ...)
};
```

#### Write File Operation

```C
struct WriteFile {
    FullGuid id; // GUID of the file to be written
    uint64_t offset; // the offset within the file where the data should be written
    uint64_t length; // the length of the data to be written
};
```

The data to be written is stored in part 1.

#### Move Operation

```C
struct Move {
    FullGuid id; // GUID of the file or directory to be moved
    FullGuid newParentGuid; // GUID of the new parent directory
};
```

#### Rename Operation

```C
struct Rename {
    FullGuid id; // GUID of the file or directory to be renamed
    string newName; // the new name
};
```

#### Delete Operation

```C
struct Delete {
    FullGuid id; // GUID of the file or directory to be deleted
};
```
