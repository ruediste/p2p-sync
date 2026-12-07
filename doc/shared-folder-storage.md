## Synchronization Algorithm

We use Kleppmanns approach for managing concurrent modifications and ensuring consistency across distributed nodes. All updates to the file system are represented in operations, which are totally ordered using the distributed lamport clock combined with the node key hash as a tie breaker. Each node seeks to obtain all operations from all other nodes. When all nodes have obtained all operations, they converge to the same state.

### File System Tree

A file system tree contains a full representation of the file system's hierarchical structure, including files and directories. It contains different types of entries. The keys of all entries have the same size and structure:

```C
struct FsTreeKey {
    uint8_t guid[12]; // short GUID of the file or directory
    uint8_t type;     // type of the entry, see FsTreeEntryType
    uint32_t offset;  // depends on the type of the entry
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

The data is stored using `INLINE_DATA` entries for short data and `EXTENT_DATA` entries for longer data.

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

### Operation Tree

The operations applied to the file system are stored in the operation tree. The key is the operation id followed by an entry type, ensuring that operations are ordered correctly according to the distributed Lamport clock and node identifier.

```C
struct OperationKey {
    uint8_t operationId[40]; // the operation id
    uint8_t entryType;    // the entry type
    uint64_t offset;        // depending on the entry type
};

enum OperationEntryType {
    CREATE_FILE, // create a new file, including its initial content
    MODIFY_FILE, // modify the metadata of an existing file
    WRITE_FILE, // write data to an existing file

    CREATE_DIR, // create a new directory
    MODIFY_DIR, // modify the metadata of an existing directory

    MOVE, // move a file or directory to a new location
    RENAME, // rename a file or directory

    DELETE, // delete a file or directory
    INLINE_DATA, // store inline data for an operation
    EXTENT_DATA, // store data in external blocks for an operation
};
```

#### Create File Operation

```C
struct CreateFile {
    FILE_HEADER fileHeader;   // the file header containing metadata (size, timestamps, ...)
    uint8_t name[];         // the file name
};
```

The name length is derived from the value length of the B-tree entry storing the operation. The parent directory GUID is stored in the `fileHeader` of the file.

The data of the file is stored in `INLINE_DATA` or `EXTENT_DATA` entries.

#### Modify File Operation

```C
struct ModifyFile {
    uint8_t id[12]; // short GUID of the file to be modified
    FILE_HEADER fileHeader;   // the updated file header containing metadata (size, timestamps, ...)
};
```

#### Write File Operation

```C
struct WriteFile {
    uint8_t id[12]; // short GUID of the file to be written
    uint64_t offset; // the offset within the file where the data should be written
    uint64_t length; // the length of the data to be written
};
```

The data to be written is stored in `INLINE_DATA` or `EXTENT_DATA` entries.

#### Move Operation

```C
struct Move {
    uint8_t id[12]; // short GUID of the file or directory to be moved
    uint8_t newParentGuid[12]; // short GUID of the new parent directory
};
```

#### Rename Operation

```C
struct Rename {
    uint8_t id[12]; // short GUID of the file or directory to be renamed
    uint8_t newName[];     // the new name
};
```

The name length is derived from the value length of the B-tree entry storing the operation.

#### Delete Operation

```C
struct Delete {
    uint8_t id[12]; // short GUID of the file or directory to be deleted
};
```
