# DataStorage file format

`DataStorage` is a btrfs-inspired, copy-on-write, single-writer store. Classes:
`DataStorage`, `RootBlock`, `SlotBlock`, `BlockType`, `BTree`, `RefCountUpdates`,
`RefMode` (package `com.github.ruediste.p2psync.storage`).

## Superblock (offset 0, 4096 bytes)

| Field | Type | Notes |
| --- | --- | --- |
| magic | 16 bytes | `d6 1b 52 d5 6d c6 7e 4f fd 40 c6 d8 f5 ee 03 db` |
| version | uint64 | `FORMAT_VERSION = 1`; a mismatch refuses to open |
| rootBlock | uint64 | file offset of the committed root block |
| dataBlockSize | int32 | default 4096 |
| metaBlockSize | int32 | default 16384 |
| systemBlockSize | int32 | default 4096 |

Block sizes live in the superblock (they are needed to read the root block).
All structs are encoded with `ByteBuffer` default order, i.e.
**big-endian**, except B+tree node blocks, whose structural fields are
**little-endian**. There is **no padding/alignment inside blocks**.

## Areas and file layout

Three areas with their own block size and free-space tree:

| Area | Block size | Initial size | Holds |
| --- | --- | --- | --- |
| `SYSTEM` | 4 KiB | 32 KiB | root block, info block |
| `META` | 16 KiB | 2 MiB | all trees (free-space trees, ref-count tree, operation trees, GUID maps, FileTree nodes, unit root registry, deferred lists) |
| `DATA` | 4 KiB | 8 MiB | file data/extents, operation payload blocks, blob chain blocks |

`format(...)` lays the areas out contiguously after the superblock, sets the file
length to the end of `DATA`, seeds a small META bootstrap pool (up to 256 blocks)
and stores the rest of the initial space as free extents in the free-space trees.
When an area runs out of blocks, `extend(area)` appends at least 1 MiB (and at
least 256 blocks) to the end of the file and records it as a free extent. Because
areas are appended in the order they grow, a file is not area-partitioned over
its whole life — only the free-space trees know which blocks belong to which
area.

## Root block

There is a new root block for every commit. It is a `SlotBlock` (see `Typed blocks, slots and blocking`) with
the following slots, in serialization order:

```
dataFreeSpaceTree      uint64  (EXCLUSIVE, uncounted root pointer)
metaFreeSpaceTree      uint64
systemFreeSpaceTree    uint64
refCountTree           uint64
infoBlock              uint64  (counted ref, Area.SYSTEM)
fileLength             uint64  committed file length
systemDeferredFreeBlockList    uint64
metaDeferredFreeBlockList      uint64
dataDeferredFreeBlockList      uint64
pendingMetaFreeTreeRemovalList uint64
refHandles             uint16 handle id count, then uint16 handle ids,
                       then uint16 offset count, then uint64 offsets
longHandleIds          uint16 count + uint16 ids
longHandles            uint16 count + uint64 values
```

The fixed payload before any handles is 88 bytes. Every registered ref or
long handle adds 10 bytes (a uint16 id plus a uint64 value/offset), so the
SYSTEM block size must be at least `88 + 10 * handleCount`. Format, open and
commit validate the actual root block size against the SYSTEM block size.

`refHandles`/`longHandles` are how applications persist their own roots: the
application registers `getRootRefHandle(id, area, blockType)`, writes the block
through the handle, and the handle's offset is stored in the root block. 

## Info block

Currently only one field: `inlineDataThreshold` (int32, 16384). It is separated
from the root block because it changes rarely, and it is what `FileTree` uses to
decide between inline and extent storage for file data.

## Typed blocks, slots and blocking

- `BlockType<T>` (extends `BlockSerializer<T>`) decouples the byte codec from the
  memory object and adds `getReferencedBlocks(value, storage)`, which enumerates
  the outgoing block references of a block. These references are what the
  reference-count bookkeeping and `StorageCheck` work with.
- `BlockInstance<TSelf>` marks an in-memory value as a block (it returns its
  `BlockType`).
- `SlotBlock<TSelf>` builds the codec from a list of typed slots
  (`RefSlot`, `RefsSlot`, `IntSlot`, `LongSlot`, `LongsSlot`, `UInt16Slot`,
  `UInt16sSlot`, `BytesSlot`), so simple structs do not need hand-written
  serialization. `SlotBlockType` serializes slots back to back with no header and
  no length prefix; the block size comes from the area, so a block's payload must
  fit into its area's block size.
- Blocks referenced through `BlockType.BYTES`, `DataStorage.BYTE_ARRAY_BLOCK_TYPE`
  and `LONG_BLOCK_TYPE` are raw payloads without a header.

## B+tree nodes

`BTree<K, V>` is a copy-on-write B+tree with variable-sized values.

```
node := int32 itemCount          (4 bytes, little-endian)
        uint8 level              (0 = leaf)
        items...
internal item := key[keySize] , uint64 childOffset (little-endian)
leaf item     := key[keySize] , int32 valueOffset (little-endian) , int32 valueSize (little-endian)
                 ... value bytes stored after the item array
```

- The node header, item counts, value offsets/sizes and child offsets are
  little-endian (they are written through a little-endian `ByteBuffer`). Key
  bytes and entry values are opaque serialized data; numeric key serializers
  such as `KeySerializer.longs()` use big-endian.

- Keys have a fixed serialized size per tree and are ordered by unsigned
  lexicographic comparison of their serialized bytes; internal nodes store the
  smallest key of the subtree they point to.
- `BTree.BYTE_ARRAY_ENTRY_TYPE` stores the value verbatim; `BTree.entryType(t)`
  adapts a value-only type (deserialized entries then have a `null` key, which is
  how `FileTree` and `OperationTree` work).
- Tree blocks declare their child references through `BTree.blockType(...)`, so
  refcounts and `StorageCheck` see internal pointers and entry references.

## Reference counting and ownership

- `refCountTree`: B+tree `key = block offset (int64)`, `value = count (int64)`,
  stored in META.
- Within a transaction, counts are kept as **absolute** pending values in
  `RefCountUpdates`, not as deltas. A new block starts at 0, the first update
  reads the persisted count, and updates that return to the persisted value are
  dropped. A block allocated in the current transaction that reaches 0 is freed
  immediately (recursively releasing its references, reading the block from disk
  to enumerate them if necessary). A previously committed block that reaches 0
  is released while the commit applies the pending updates: its references are
  released, but the block itself is only put on the deferred free list, because
  the previous superblock can still reach it until the commit point.
- `RefMode` selects who owns the edges along a modified path: `EXCLUSIVE`
  (structural ownership without refcount entries, used by the allocator trees),
  `TRANSFER` (move one incoming counted edge; shared children are copied) and
  `SHARE` (keep the source, publish a copy).
- Blocks freed in the current transaction are **not** returned to a free-space
  tree immediately. They go on per-area *deferred free* linked lists, because the
  previous superblock can still reach them until the commit point.

## Deferred bookkeeping blocks (all in META)

| Structure | Purpose |
| --- | --- |
| deferred free block lists (`system`/`meta`/`data`) | linked list of blocks that became free in the last transaction; head offsets in the root block; applied at the start of the next transaction |
| pending META free-tree removal list | blocks allocated in the last transaction that still have to be removed from the META free-space tree; kept pending so allocation never hands them out before the removal is done |

## Commit sequence (`DataStorage.commit()`)

1. `beforeCommit` event (registered handles may write their root block).
2. `flushRootBlockHandles()` — copy handle ids/values into the root block.
3. Allocate and write a **new** root block in SYSTEM, increment its refcount,
   decrement the previous root block's refcount.
4. Apply pending refcount updates and drain pending META free-tree removals.
5. Persist the pending-META-removal list and the deferred free-block heads,
   writing the root block repeatedly until all allocations have settled
   (`DeferredPersistor` loop, so commit cannot run out of blocks).
6. Write the final root block, then flush **all modified blocks** to disk, then
   write the 4096-byte superblock with the new root offset. The superblock write
   is the commit point.
7. Reset the transaction: clear `modifiedBlocks`, start empty free-block pools,
   switch to new deferred free lists, and fold the previous transaction's
   deferred frees plus the list blocks into the free-space trees.

Block writes are normally buffered in `modifiedBlocks` (data + reference list)
and only hit the file in step 6; `readBlock` serves transaction-local data from
that buffer. The `writeBlockDirect` / `writeNewBlockDirect` variants bypass this
buffer and write the block to disk immediately, before the commit point.

## Open, validation and crash behavior

`open(path)` formats the file if it is missing or empty, otherwise it reads the
superblock and root block and immediately truncates the file to
`rootBlock.fileLength`, which discards bytes written by a transaction that never
committed. It then reads the info block, free-space trees, and ref-count tree and
replays the pending-removal list and the deferred free lists. `openReadOnly`
loads only the committed state for inspection.

Validation performed while opening: magic, format version, block sizes, root
block size, root block offset, committed file length, list cycles, duplicate
pending blocks and long-handle ids. Corrupt input fails the open instead of
being silently reused.

Durability caveat: the file is accessed through `RandomAccessFile` and there is
**no `FileDescriptor.sync()`/`fsync` anywhere**, and blocks are written before the
superblock without ordering barriers. The design gives crash *consistency* for
process crashes and page-cache-visible writes (the old superblock still points at
an intact tree, partly freed blocks are kept on deferred lists), but a power loss
can lose the last commits and can leave a file that needs the inspection tool.

## Inspection and consistency checking

`StorageCheck.check(storage, path)` opens the file read-only and verifies that

- every block with a stored refcount is reachable from the root block,
- stored refcounts match the number of observed references,
- every block in the file is accounted for exactly once: allocated, on a
  deferred free list, or inside its area's free-space tree (full coverage check),
- free extents are aligned, non-empty and within the committed file length.

`StorageCheckMain` runs it from the command line for a node file or a
`files.db`; `StorageCheckTest` covers normal and broken files.
