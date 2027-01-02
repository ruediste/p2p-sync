## Data Storage

The system uses a custom storage system designed to provide crash protection and snapshot features. The whole system is designed around a single writer/multiple readers model. The system follows a copy-on-write approach, conceptually heavily inspired by btrfs. The main primitive used is a B+ tree with dynamic value size and shadowing.

The following main concepts are used:

- `FreeSpaceTree`s: There are separate free space trees for data, metadata, and system blocks. They keep track of the free space in the respective area.
- `RefCountTree`: Keeps track of the reference counts for each block, ensuring that blocks are not prematurely freed while still in use.

### Data Areas

The storage is organized into three different areas: system, meta and data. Each area has its own block size and its own free space tree. When an area runs out of free blocks, the data file is extended and the new blocks are added to the respective free space tree.

### Data File and Root Structures

The storage can only be used by one thread at a time, also for reading: the position within the file is shared. A device therefore always holds its lock while accessing the storage (`Device.read()` and `Device.modify()`). Once the network is running, an access without the lock fails, instead of returning wrong data.

All data is stored in a single data file. It starts with the superblock:

```C
// padded to 4KB, located at the beginning of the data file
struct Superblock {
    byte magic[16]; // 0xd61b52d56dc67e4ffd40c6d8f5ee03db
    uint64_t version; // Version of the file format
    uint64_t rootBlock;   // offset of the root block within the file
};
```

The root block contains pointers to the various trees and the info block. A new root block is created whenever a transaction is commited. The commit happens at the moment the superblock is updated with the offset of the new root block.

```C
// system space
struct RootBlock {
    uint64_t dataFreeSpaceTree;
    uint64_t dataFreeList;
    uint64_t dataReservedList;

    uint64_t metaFreeSpaceTree;
    uint64_t metaFreeList;
    uint64_t metaReservedList;

    uint64_t systemFreeSpaceTree;
    uint64_t systemFreeList;
    uint64_t systemReservedList;

    uint64_t systemKvTree;
    uint64_t refCountTree;
    uint64_t infoBlock;

    // various data per sub system
};
```

Each unit has a root block of its own, referencing its trees. The trees of the replicated state are referenced by the state block, which is shared with the snapshots. Local data which differs between the devices is referenced by the root block of the unit directly. For the `PROFILE` unit, this concerns among others:

| Tree                   | Referenced by | Key                              | Value                                                        |
| ---------------------- | ------------- | -------------------------------- | ------------------------------------------------------------ |
| `DeviceUnitsStore`     | state block   | participant in the `PROFILE` unit | the `DeviceId`, and the participant of the device in each unit |
| `ProfileSettingsStore` | state block   | single entry                     | the [settings](core-concepts.md#profile-sync-units) of the profile |
| `ReceptionTables`      | root block    | id of the unit                   | the [tables](core-concepts.md#currency-of-the-devices) with the times up to which the devices have received changes |

The info block is separated from the root block as it does not change frequently. It contains core metadata about the file system.

```C
// system space
struct InfoBlock {
    uint32_t dataBlockSize; // typically 4KB
    uint32_t metaBlockSize; // typically 16KB
    uint32_t systemBlockSize; // typically 4KB

    // various data per sub system
};
```

### Migration

**Not released yet:** this applies from the first release. Until then, formats can be changed without compatibility, see the section "Versions" in [AGENTS.md](../AGENTS.md).

The format of the file is stable. Its parts have separate versions:

- The **file format version** in the superblock covers everything except for the state of the units: the structures described here, the configuration of the device, and the photo contents.
- The **state format** of each unit is stored in its entry in the tree of the sync units. It covers the trees and values of the unit, see [Versions](core-concepts.md#versions).

There is nothing to migrate yet: the state formats are 1, and the first stable file format version is 3. Files with earlier versions were only written during the development, and are refused. When the application is started, it checks them before changing anything. If one of them is later than the supported one, the file is refused with a `NewerVersionException`, and the user is asked to update the application. The same applies if the device has announced a later unit version to the others than the application supports, which happens after a downgrade.

`StateMigrations` converts the units with an earlier state format, step by step from format to format:

- The migration works within the file, as a copy would need too much space for the photos. Existing blocks are not overwritten, so the previous state remains usable until the transaction is committed.
- Each step of a unit is a transaction of its own. If the migration is interrupted, it continues there the next time.
- Both apps show the progress (`Device.migrating`).

A migration step has to follow these rules:

- It never changes the meaning of the state. A change of the meaning needs a new unit version.
- It only converts the base snapshot. The other snapshots and the current state are discarded, and the operations after the base snapshot are marked to be merged again. Without this, each step would have to convert every snapshot.
- Operations are never converted in the file, as they are signed. This happens when they are applied.
- A unit which is being joined starts again from the beginning, as its snapshot is incomplete.
- The entry in the tree of the sync units has to reference the blocks of each earlier format with their own types, so they can be released.

A change of the file format version is migrated before the units, when opening the file. The new structures are written next to the old ones, and the superblock with the new version and the new root block is written last. `EarlierFilesTest` opens files of all earlier versions.

### Free Space Trees

The free space trees simply keep track of the free areas within the data file. Free space is allocated in chunks. The space managed by a single free space tree is split into equal sized blocks to avoid fragmentation issues. Separate free space trees are maintained different purposes, allowing appropriate block sizes to be used and to group related data.

```C
struct FreeSpaceKey {
    uint64_t offset; // offset of the free block within the data file
};
struct FreeSpaceEntry {
    uint64_t size;   // size of the free block, in bytes. Multiple of the block size managed by this free space tree.
};
```

When allocating space, the space is allocated from the beginning of the tree. When blocks are freed, neighboring free blocks are merged to form larger contiguous free areas, reducing the number of entries in the free space tree.

### Free Space Tree Block Allocation

All free space trees are stored in the meta area. When modifying the meta area free space tree, new blocks from within the meta area are required, which in turn would require modifying the meta area free space tree. To break this cycle, blocks for the meta area free space tree are allocated using "reserved meta blocks". While a transaction is running, this is simply a set of block offsets in RAM. These blocks are always marked as free in the free space tree and never allocated for other purposes.

On commit, the reserved block list is stored as linked list. This happens very late in the transaction process and uses some additional reserved blocks. Before writing the list, it is ensured that there are enough free blocks available to complete the operation (writing the linked list). Otherwise, the meta area is grown before starting to write the list.

When the number of reserved blocks reaches a threshold, block allocation switches to a new set of reserved blocks. The old reserved blocks are then removed from the free space tree. (while doing so, the old reserved blocks still count as non-free for allocation purposes)

### Freeing Blocks

When a block is no longer referenced (refcount hits 0), it can be freed. However, care has to be taken not to reuse this block in the current transaction, as the block is still used by the last committed transaction. Therefore, free blocks are tracked in a separate list (persisted on disk). The list is committed as well. When a transaction starts, first all free blocks from the last transaction are added back into the corresponding free tree.

### Reference Count Tree and RefModes

To allow a block to be reachable from the root via several paths (for example, several snapshots) and still be able to free unused blocks, reference counting is used. The reference counts are not stored in the blocks directly (such as in a block header), otherwise adding or removing referenced to a block would required modifying the referenced block itself, making copy-on-write impossible. Instead, the reference counts are maintained separately in the reference count tree.

Each entry in the tree corresponds to a block and stores the number of references to that block.

```C
struct RefCountKey {
    uint64_t offset; // offset of the block within the data file
};
struct RefCountEntry {
    uint64_t refCount; // reference count of the block
};
```

Updating the reference count tree is relatively expensive. Luckily, there are some optimizations which are described in the remainder of this section.

The whole data storage is based on COW and never overwriting a block committed in a previous transaction. Of course, once a new transaction is committed and a block is no longer referenced, it is free and can be reclaimed. As existing blocks cannot be modified in place, updates are always performed "bottom-up": first, new versions of the child blocks are created, and then new versions of the parent blocks are created, referencing to the new version of the child block (and to other unmodified child blocks).

Two optimizations are used to reduce the overhead of reference count updates: exclusive references and the `RefMode`.

Exclusive references mean that there is exactly one reference to a block, and thus reference counting is not necessary for that block.

When writing a new version of a block, the `RefMode` indicates how the old version will be owned and referenced.

In `TRANSFER` mode we know that there is exactly one existing reference to the old block, which will be moved to the new block upon commit. For all children which are referenced by both the old and the new version, the reference count does not change. We do not even need to read the reference count of such children. If a child is referenced by the old version, but not by the new version, its reference count must be decremented. For children which are newly referenced by the new version, their reference count must be incremented.

When traversing the graph downwards in `TRANSFER` mode, whenever a block with a reference count greater than one is encountered, we have to switch to `RETAIN` mode, as the old version of the block will still be referenced after the commit. Also, the reference count of any referenced children by the new version has to be incremented. Note that the `RETAIN` mode is transitive: whenever a parent is referenced by multiple other blocks, all its children will remain referenced after the commit as well, as the old version of the parent will still be reachable.

Reference count updates are applied by the storage layer: writing a block increments the refs of the blocks it references and decrements the refs of references it replaces. Blocks whose refcount reaches zero are freed through the deferred free list, since the last committed transaction can still reach them until the next superblock is published. Newly written blocks have a refcount of zero. If they are never referenced, they are freed at commit, or earlier using `releaseUnreferencedBlock`.

### Blob Data Storage

A `BlobMap` maps keys to blobs of any size, from a few bytes to many GB. It is stored in a single B-tree and offers two ways to access a blob:

- **Ranges**: `read(key, offset, length)` and `write(key, offset, byte[])` only touch the affected blocks. A large blob never has to fit into memory. A write starts within the blob or at its end, so a blob has no holes.
- **Objects**: `read(key, type)` and `write(key, object)` serialize a whole object, typically a protobuf message.

The entries of the B-tree have the following key. The `blobKey` has a fixed size per map.

```C
struct BlobMapKey {
    uint8_t blobKey[]; // identifies the blob, depending on the map
    uint8_t type;      // see BlobEntryType
    uint64_t offset;   // byte offset within the blob, big endian
};

enum BlobEntryType {
    INLINE,
    EXTENT,
    EXTERNAL_EXTENT,
};
```

All entries of a blob have the same type, which depends on the size of the blob:

| Type              | Blob size       | B-tree entries                                                                                       |
| ----------------- | --------------- | ---------------------------------------------------------------------------------------------------- |
| `INLINE`          | below 2 KiB     | A single entry at offset 0 containing the data. The size of the entry is the length of the blob      |
| `EXTENT`          | below 512 KiB   | Each entry references up to 16 data blocks, thus 64 KiB of data                                      |
| `EXTERNAL_EXTENT` | 512 KiB or more | Each entry references up to 16 external extent blocks with 512 data blocks each, thus 32 MiB of data |

The sizes assume data blocks of 4 KiB. The entry at offset 0 of the types `EXTENT` and `EXTERNAL_EXTENT` starts with the length of the blob:

```C
struct ExtentEntry {
    uint64_t blobLength;     // only present in the entry at offset 0
    uint64_t blockOffsets[]; // up to 16 data blocks or external extent blocks
};

// data space
struct ExternalExtentBlock {
    uint64_t dataBlockOffsets[512]; // fills the whole block, 0 if not used
};
```

All blocks but the last one of a blob are completely filled. When a blob grows beyond the limit of its type, its data is rewritten using the next type. A writer knowing the final size in advance can specify it, so the final type is used from the beginning.

File contents in the file system tree have their own layout, see [Shared Folders](shared-folder-storage.md#file-representation).

#### Copying Blobs

A blob can be copied or moved to another key or `BlobMap` without copying its data blocks. Only the B-tree entries are duplicated, and the reference counts of the blocks they reference are incremented. For an `EXTERNAL_EXTENT` blob, this is a single update per 2 MiB: copying 10 GiB updates 5120 reference counts, and the entries contain 40 KiB of block offsets.

This works because the external extent blocks are reference counted, while the data blocks are referenced exclusively by their external extent block. As a consequence, an external extent block with more than one reference cannot simply be copied when it is modified: both versions would reference the same data blocks. Instead, its data blocks (up to 2 MiB) are copied as well. The same applies if a node of the B-tree on the path to the block is shared, for example with a snapshot. But this usually is not a problem, as blobs are written once and then not modified or replaced completely.

The files of shared folders can reference the blocks of a blob as well, see [File Representation](shared-folder-storage.md#file-representation). They never modify an external extent block, so overwriting a part of a file does not copy its data blocks.

#### Blob Parts

A `BlobPartMap` wraps a `BlobMap` and divides the blob of a key into numbered parts. The key of the underlying `BlobMap` is the key followed by the part number (16 bit, big endian). Thus the parts of a key are stored next to each other, in order, and each part is a separate blob.

Often, part 0 is a protobuf object describing the entry, and the following parts contain its data. A `TypedBlobPartMap` is a `BlobPartMap` with a fixed type for part 0, and has methods to read and write this object. The part numbers and the storage format are the same.

### Transactions and Storage

The system groups multiple writes into transactions. During a transaction, modifications of B-tree blocks are kept in-memory. Also, refcount updates are deferred until the transaction is committed. Once the transaction is committed, all changes are flushed to the storage, and the refcount updates are applied atomically. The operating system can still delay writing to the device. Where data must survive a power failure, for example before the original of a photo is removed, `DataStorage.force()` waits for it.
