# Persistence and Synchronization

This document is the unified design and implementation reference for p2p-sync's
storage, identity, synchronization and on-disk formats. It replaces the earlier separate design and persistence documents.

Remaining work is tracked in `TODO.md` at the repository root.

## 1. Concepts

### Users, nodes and SyncUnits

A **user** is an identity with an Ed25519 key pair. Its public key derives a
`UserId`; the public key remains the material used to verify signatures. For
replication, a user also has a `USER` SyncUnit: an independently replicated unit
of data with its own operation history, materialized state, clock and membership
rules.

A **node** is one process with its own node key pair and one `node.db` file. Its
public key derives a `NodeId`; the private key authenticates the node. A node can
synchronize several users. Each user has a participation list of SyncUnits, and
the node synchronizes the units in those lists.

SyncUnit types are `USER`, `SHARED_FOLDER`, `TODO_LIST` and `MESSAGE_CHANNEL`.
Each user also has a special home `SHARED_FOLDER` unit that owns the user's file
tree. The `USER` unit carries contacts, messages, participation and labels. Shared
folders carry a file tree and a per-user label; todo lists and message
channels carry their own content operations.

In the code, SyncUnits live in the `syncunit` package. `SyncUnit` is the base class: it owns
the operation log, the membership derived from it, the transfer of operations and their
persistence. Each unit type is a subclass in a package of its own (`syncunit.user` with the
`USER` and home units, `syncunit.sharedfolder`, `syncunit.todolist`,
`syncunit.messagechannel`) that defines what its content operations mean and offers the typed
API the UI and the FUSE adapter call. `Node` owns the users and the `SyncUnitRegistry`
(`Node.syncUnits()`) and has no per-type API of its own.

No operation log is ever held in memory, and neither is any other data that can grow
with the amount of user data (6.5). Operations, unfinished transfers, received messages, todo
items and file content are read from and written to B-trees of the data file.

Any user may create a normal SyncUnit and invite other users. Each received
operation is authenticated by its author's signature and authorized against the
unit's membership and roles before it enters the unit history or materialized
state. SharedFolder and TodoList roles are Viewer, Editor and Manager; message
channels use Member and Manager, where Managers manage membership and the final
Manager cannot be removed.

A node is single-writer. All persisted state for a node lives in one
`DataStorage` file, so one process must own it. `Node` serializes all access to
its mutable state (reads as well as mutations, including remote request handling
on virtual threads) on the node instance, so the in-memory state and
`DataStorage.commit()` are never touched by two threads at once. Network round
trips happen outside that lock; a sync applies the request and the response in
separate locked sections, so two nodes syncing each other cannot deadlock. FUSE
requests hold the same lock for a complete request. See
[`synchronization.md`](synchronization.md) for the full lock concept and rules.

### Identity and ordering

| Concept | Recommended term | Meaning and identifier |
| --- | --- | --- |
| Running replica and its local database | **node** | One running `Node` instance and its `node.db`. A node has one node key pair and can host multiple users. |
| Node identity | **NodeId** | A 32-byte identifier derived as `SHA-256(ASCII("p2p-sync:node-id:v1:") || PubKey.bytes())`. `PubKey.bytes()` is the canonical serialized libp2p `PublicKey` protobuf (key type and raw key data). A remote node's identifier may be named `peerNodeId`. |
| Node key material | **node key pair** | The Ed25519 key pair associated with a node. The public key derives its `NodeId`; the private key authenticates the node. |
| Communication partner | **peer** | A node with which this node communicates, typically a remote node. Identify it by the peer's `NodeId` (`peerNodeId`). `PeerId` is a distinct libp2p transport encoding, not an alias for `NodeId`. |
| User identity | **user** | An identity independent of any one node. The same user can be hosted on multiple nodes. A user's `USER` SyncUnit is its replicated data, not the identity itself. |
| User key material | **user key pair** | The Ed25519 key pair whose public key derives the `UserId`; the private key signs user-authored operations. |
| User identifier | **UserId** | A 32-byte identifier derived as `SHA-256(ASCII("p2p-sync:user-id:v1:") || PubKey.bytes())`. Public keys are retained separately wherever signature verification is required. |
|Entity identifier| **guid**| A globally unique identifier, build from a `NodeId` and a counter. The counter is scoped to a node/sync unit, the id is only unique within its scope. Represented by a `FullGuid` or `ShortGuid`|
| Full entity identifier | **`FullGuid`** | `NodeId[32], counter[8]`, a 40-byte identifier used in signed operations and between nodes; the counter is per-SyncUnit or per node (for example to create entity identifiers for sync units). |
| Local entity identifier | **`ShortGuid`** | `shortNodeId[4], counter[8]`, a 12-byte identifier used only in local file/GUID trees; it retains the `FullGuid` counter. |
| Local GUID node component | **short node ID** | A mapped 32-bit, node-local number used only in `ShortGuid`. It is not globally meaningful and must not be confused with `NodeId`. |

Use **short node ID** only for the mapped 32-bit local tree value. `NodeId` and
`UserId` use their separate domain prefixes and the canonical serialized public
key bytes above. The transport `PeerId` is derived according to libp2p's
multihash rules and is used only by the transport/address-book layer.

Mapping a `FullGuid` to a `ShortGuid` replaces only the `NodeId` with the
mapped `shortNodeId`; both identifiers contain the same entity counter.

Operations are ordered by a per-SyncUnit Lamport clock and `NodeId` as tie
breaker. The complete operation ID is `lamportClock[8] | NodeId[32]`.

## 2. Persisted artifacts

| Artifact | Produced by | Content |
| --- | --- | --- |
| `node.db` (any path given to `DesktopMain`) | `Node` | Complete node state: node key pair, users, SyncUnit registry metadata, active node sets, and in per-SyncUnit B-trees the signed operation logs, unfinished operation transfers, the inbox, the delivered-message and todo item indexes, and the home and shared-folder file trees. A single `DataStorage` file. |
| `files.db` (any path given to `SimpleFuseMain`) | `SimpleFuseFS` | One `FileTree` in a `DataStorage` file. Standalone prototype, unrelated to `Node`. |
| exported user credential file | `Node.exportUserKey` | protobuf `UserCredential` (`ciphertext`, `salt`, `iv`), written with POSIX permissions `600`. Passphrase-derived AES-GCM; the passphrase may be empty. |
| attachment export (UI) | `UnitsPanel` / mail view | plain user-chosen files, not node state |

Everything else is in memory only: the libp2p address book (`MemoryAddressBook`),
mounted directories, FUSE path caches, and UI state. There is no configuration
file, no `Preferences`, and no per-user directory in the data path.

The identity and SyncUnit ID representation change intentionally invalidates
existing `node.db` files. Recreate those files; there is no migration. The
`DataStorage` format version is unchanged because the block-store format itself
has not changed.

## 3. Layer stack

```
UI / NodeFuseFS / SimpleFuseFS
        |  typed unit handles (node.syncUnits()), user operations or FileTree calls
        v
Node, SyncUnitRegistry, SyncUnit subclasses: NodeState metadata blob, per-SyncUnit
      root registry, OperationTree logs, PartialOperationStore, OperationIndex,
      UserInbox, GuidMapper trees, home/shared-folder FileTrees
        |
        v
BlobStorage / BlobTree / BlockChain: blobs of any size behind small B-tree entries
        |
        v
DataStorage: single-file copy-on-write block store
   superblock -> root block -> { free-space trees, ref-count tree, root ref handles }
                            v
              typed blocks / slots / B+tree nodes (raw binary)
```

Two independent applications sit on `DataStorage`:

- `Node` stores a small protobuf metadata document, per-SyncUnit operation
  B-trees, unfinished transfers, the inbox and item indexes, GUID mappings, and
  `FileTree` file data.
- `SimpleFuseFS` stores a B+tree of binary key/value entries (`FileTree`) and never
  uses protobuf.

## 4. DataStorage file format

`DataStorage` is a btrfs-inspired, copy-on-write, single-writer store. Classes:
`DataStorage`, `RootBlock`, `SlotBlock`, `BlockType`, `BTree`, `RefCountUpdates`,
`RefMode` (package `com.github.ruediste.p2psync.storage`).

### 4.1 Superblock (offset 0, 4096 bytes)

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
**little-endian** (see 4.6). There is **no padding/alignment inside blocks**.

### 4.2 Areas and file layout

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

### 4.3 Root block

There is a new root block for every commit. It is a `SlotBlock` (see 4.5) with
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
through the handle, and the handle's offset is stored in the root block. The ids
in use today:

| Database file | Handle id | Owner | Area | Type |
| --- | --- | --- | --- | --- |
| node database | 1 | `BlobStorage` index B+tree | META | `BTree.NodeBlock` (32-byte key) |
| node database | 2 | `UnitRootStore` per-SyncUnit root registry | META | `BTree.NodeBlock` (41-byte key: 40-byte `SyncUnitId` plus kind) |
| `files.db` | 1 | `SimpleFuseFS` file tree | META | `FileTree.BLOCK_TYPE` |

Handle IDs are reserved per `DataStorage` file, not globally: `Node` and
`SimpleFuseFS` each use their own database file, so both may use handle id 1
for different trees. Within one file an id has exactly one owner.

`guidMappingTree` is now implemented per SyncUnit through `GuidMapper`
(`GUID_FORWARD`/`GUID_REVERSE` roots in `UnitRootStore`). Each SyncUnit also has
its own Lamport clock, entity counter and active node set, persisted in its
`NodeUserState` or `PersistedSyncUnit` metadata. A node-level `RootLongHandle`
(id 3) allocates SyncUnit IDs.

### 4.4 Info block

Currently only one field: `inlineDataThreshold` (int32, 16384). It is separated
from the root block because it changes rarely, and it is what `FileTree` uses to
decide between inline and extent storage for file data.

### 4.5 Typed blocks, slots and blocking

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

### 4.6 B+tree nodes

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

### 4.7 Reference counting and ownership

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
  `SHARE` (keep the source, publish a copy). `childRefMode()` in `DataStorage`
  implements the policy.
- Blocks freed in the current transaction are **not** returned to a free-space
  tree immediately. They go on per-area *deferred free* linked lists, because the
  previous superblock can still reach them until the commit point.

### 4.8 Deferred bookkeeping blocks (all in META)

| Structure | Purpose |
| --- | --- |
| deferred free block lists (`system`/`meta`/`data`) | linked list of blocks that became free in the last transaction; head offsets in the root block; applied at the start of the next transaction |
| pending META free-tree removal list | blocks allocated in the last transaction that still have to be removed from the META free-space tree; kept pending so allocation never hands them out before the removal is done |

The point of these lists is that the tail of a commit (persisting them, writing
the final root block) touches only the META free-space tree, which keeps the
commit from recursively needing new free-space updates in all areas.

### 4.9 Commit sequence (`DataStorage.commit()`)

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

### 4.10 Open, validation and crash behavior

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

### 4.11 Inspection and consistency checking

`StorageCheck.check(storage, path)` opens the file read-only and verifies that

- every block with a stored refcount is reachable from the root block,
- stored refcounts match the number of observed references,
- every block in the file is accounted for exactly once: allocated, on a
  deferred free list, or inside its area's free-space tree (full coverage check),
- free extents are aligned, non-empty and within the committed file length.

`StorageCheckMain` runs it from the command line for a node file or a
`files.db`; `StorageCheckTest` covers normal and broken files.

## 5. Identifiers and clocks

### 5.1 Full and short GUIDs

A full GUID is a 40-byte entity identifier:

```C
struct FullGuid {
  byte nodeId[32];      // NodeId: SHA-256 of the node public key
  uint64_t counter;     // per-SyncUnit entity counter
};

struct ShortGuid {
  uint32_t shortNodeId; // node-local 32-bit identifier
    uint64_t counter;
};
```

Each SyncUnit has a private, node-local GUID mapping:

- forward B+tree: `NodeId` -> 32-bit `shortNodeId`
- reverse B+tree: 32-bit `shortNodeId` -> `NodeId`
- next node id stored in the unit record; 32-bit exhaustion is a hard error

Full GUIDs are used in signed operations and between peers. Short GUIDs are used
only inside local `FileTree`/`GuidTree` blocks and are never sent to other nodes.
A full GUID is mapped lazily when an entity is first written to a local tree.

### 5.2 Lamport clocks

Each SyncUnit maintains a 64-bit Lamport clock. A node increments the unit clock
for every operation it authors in that unit and includes the clock plus its node
hash in the operation ID. Received operations advance the unit clock to at least
the received value. The clock is stored with the unit, not as a root-block field.

## 6. Application formats

### 6.1 `BlockChain`, `BlobTree` and `BlobStorage` — blobs of any size

`BlockChain` stores a byte string as a singly linked list of DATA blocks. Each
block stores the offset of its successor, the length of its chunk and the chunk. The
chain is written back to front, so its head is known before the owning entry is
written. The owner (a B-tree value) reports the head as a referenced block, so
`DataStorage` reference counting frees the whole chain together with the entry.
`BlockChain.read` is strict: it needs the announced length and fails on a chain
that ends early, runs on or contains an empty block.

`BlobTree` is a B-tree keyed by a 32-byte caller identifier. A value holds the
total length and the head of the chain. Replacing or removing a blob releases the
old chain through normal reference counting. No content hashing, deduplication,
manifest tree or application-level garbage collection is involved. The root
offset is owned by the caller, and a blob may be of any size.

`BlobStorage` (handle 1) is a `BlobTree` with a root handle of its own. `Node`
stores the `NodeState` metadata document in it under the all-zero key
`NODE_STATE_ID`. The inbox of a user is a `BlobTree` as well (6.2), and the
payloads of `OperationTree` entries use `BlockChain` directly.

File content belongs in `FileTree`; operation payloads belong in `OperationTree`.

### 6.2 Node state, per-SyncUnit operation trees and file trees

`Node.persistState()` writes three groups of data into one `DataStorage`
transaction:

1. `NodeState` metadata through `BlobStorage`: `NodeId` and node key material, local
   users and their private keys, per-user snapshots, clocks and counters, participation
   lists, labels, active node sets, and the metadata of every SyncUnit (clock, entity
   counter, active node set).
2. The roots of the per-SyncUnit B-trees (operation logs, unfinished transfers, item
   indexes, inbox, file trees, GUID mappings) through `UnitRootStore`.
3. The current user file tree through `FileTree`, for each local user.

`NodeState` only contains small metadata. It contains no operation lists, no received
messages, no todo items and no unfinished transfers: those exist only as the B-trees
listed below. `Node.persistState()` is the only place that commits.

Operation histories are split into separate B-trees per SyncUnit:

- User/home units: accepted, local and staging operation trees. The USER unit
  holds contacts, messages, participation and labels; the home unit holds
  file-system operations.
- Other SyncUnits: one operation tree holding the authorization and the content
  operations.

Each B-tree key is `lamportClock (8 bytes, big-endian) | NodeId (32 bytes)`.
Values store the signature inline plus a single reference to a linked chain of
DATA blocks containing the payload, so the B-tree value stays small no matter how
large the operation is. A stored operation is reconstructed by walking the chain
when loaded.

`UnitRootStore` is a node-level B-tree, rooted by handle 2, keyed by
`SyncUnitId (32 bytes) | rootKind (1 byte)`. It stores the root offsets for:

| Kind | Root kind | Tree | Content |
| --- | --- | --- | --- |
| 0, 1, 2 | `ACCEPTED_OPERATIONS`, `LOCAL_OPERATIONS`, `STAGING_OPERATIONS` | `OperationTree` | operation history of a user or home unit |
| 3 | `SYNC_UNIT_OPERATIONS` | `OperationTree` | authorization and content operations of any other unit |
| 4 | `FILE_TREE` | `FileTree` | home folder or shared folder content |
| 5, 6 | `GUID_FORWARD`, `GUID_REVERSE` | `GuidTree` | forward/reverse GUID mapping |
| 7 | `SNAPSHOT_FILE_TREE` | `FileTree` | file tree of the local snapshot |
| 8, 9 | `PARTIAL_OPERATIONS`, `PARTIAL_SYNC_UNIT_OPERATIONS` | `PartialOperationStore` | operations that are still being received (user and home unit, any other unit) |
| 10 | `CONTENT_INDEX` | `OperationIndex` | todo list: item key to the operation that defines the item |
| 11 | `INBOX` | `BlobTree` | direct messages a user received |
| 12 | `DELIVERED_MESSAGES` | `OperationIndex` | messages a user sent that were delivered |

Every entry declares its referenced root block in `getReferencedBlocks`, so root
ownership and `StorageCheck` continue to work; an entry with offset 0 references
nothing. `SyncUnit.dispose()` sets the roots of a unit the node stops hosting
(a revoked membership, a removed sibling copy) to 0, so the blocks of its log,
transfers and derived state are freed with the next commit.

`GuidMapper` implements the per-SyncUnit, node-local short-GUID mapping:

- forward key: `NodeId` → unsigned 32-bit `shortNodeId`
- reverse key: `shortNodeId` → `NodeId`
- next node id is persisted in `NodeUserState.nextNodeId` (and in
  `PersistedSyncUnit.nextNodeId` for shared-folder units) in the same commit that
  flushes the mapping trees; the mapper also takes the maximum mapped id into
  account before allocating a new one

Full entity IDs remain `NodeId[32] | counter[8]`; `FileTree` and `GuidTree` use
`ShortGuid(shortNodeId[4] | counter[8])`. Short GUIDs never leave the node. A full ID
is mapped lazily when it is first written to a `FileTree`.

The user-visible `UserFileTree` is now backed directly by `FileTree`: path
lookups, directory listings, writes, truncations, moves and deletes operate on
the B-tree, and file contents are read on demand. Reopening a node uses the
persisted `FILE_TREE` root without first materializing the tree in memory.
`snapshotState` stores the root id, status message and contacts, plus a reference
to the snapshot `FileTree` root block (`UserSnapshot.fileTreeRootOffset`). The file
contents live only in the `FileTree`. It is used locally for stable-log checkpoints
and for restoring a node before replaying operations. It is no longer part of
initial remote synchronization; peers transfer the entry list plus contacts
instead, and a joining node materializes that entry list once into its own
`FileTree` and then stores an offset-based snapshot.

Directory iteration is streamed through `FileTree.forEachDirectory`,
`UserFileTree.forEachDirectory`, `NodeUserHandle.forEachDirectory` and the FUSE
`readdir` path; only the legacy `listDirectory` convenience methods still collect
a list.

Each user has a home SyncUnit ID stored in `NodeUserState`. The user's `FileTree`
root, GUID mappings and file-system operations now live under this home unit. The
USER unit holds contacts, messages, participation and labels. Internally the two
histories are separate B-trees; `NodeUserData.operationTree` is a combined view so
the existing API still sees one history.

Shared-folder labels are USER-unit operations, and
`Node.listRootEntries`/`NodeUserHandle.listRoot` combine the home entry with
accepted shared folders, resolving label collisions by the lowest `SyncUnitId`.
Shared-folder content (`SharedFolderUnit`) is backed by one `FileTree` per shared-folder SyncUnit,
rooted through that unit's `FILE_TREE` root entry and its own `GuidMapper`.
Directories are real `FileTree` entries, so empty directories persist and
synchronize. Entity GUIDs are derived from the unit ID and the path, making the
same path map to the same full GUID on every peer. Listings stream
`(path, directory, size)` directly from the tree and file content is read on
demand. Accepted content operations update the tree in place; no path/content map
is materialized.

Initial remote sync transfers the file-tree snapshot as a list of
`(entityId, parentId, name, directory, content)` entries plus the contact list.
The local `snapshotState` blob is not sent; the receiver materializes the entries
into its own `FileTree`.

### 6.3 SyncUnit histories and derived state

A `SyncUnit` reads and writes the operation tree of its unit directly; there is no
in-memory copy of the log. `openPersistent()` attaches the operation tree and the
`PartialOperationStore` of the unit from the unit-root store and replays the log,
and every change of the log replays it again (`replayOperations`). A replay applies
the authorization operations and the content operations in log order, verifies the
signature and the authorization of every operation, and rebuilds the derived state.
Remote operations are checked before they change a unit: `mergeFrom` validates the
combined log on a scratch unit first, and `receiveOperation` removes an operation
again if the replay rejects it.

A unit keeps only small metadata in memory: the clock, the entity counter, the
active node set and the authorization state (members, roles, pending invitations)
derived from the authorization operations. The state derived from the *content*
operations lives in the data file:

| Unit | Derived state |
| --- | --- |
| `SharedFolderUnit` | files and directories in a `FileTree` with its `GuidMapper` (kinds 4–6), updated in place by accepted content operations |
| `TodoListUnit` | an `OperationIndex` (kind 10) from the SHA-256 of the item key to the operation that defines the item. A replay builds a new index and swaps it in only after the whole log was accepted. The item content is read from the operation when requested. |
| `MessageChannelUnit` | none; messages are read from the operation log on request |
| `UserUnit`, `HomeUnit` | none; their operations live in the operation trees of the user |

A unit is bound to the `DataStorage` of its host. `SyncUnit.copyTo` writes a copy of
a unit into the storage of the node that receives it, and `mergeFrom` merges the
operations of a received copy into the registered unit in place, which keeps the
GUID mapping and the other derived state of the registered unit.

Incremental unit synchronization filters content operations by per-source content
clocks and by the request byte budget while always transferring authorization
operations. Content transfers are segmented with per-operation offsets and the
receiver persists partial payloads in a `PartialOperationStore`, so a large
operation resumes across requests.

### 6.4 `FileTree` — binary inode tree

`FileTree` is a B+tree with a 21-byte key `guid(12) | type(1) | offset(8)`
(`ShortGuid` = int32 shortNodeId + int64 counter), plus a separate 36-byte-key spill
tree (`sha256(name) | uint32 counter`) for oversized directory items.

| Entry type | Code | Value |
| --- | --- | --- |
| `FILE_HEADER` | 0 | `parentId[12] , size , creationTime , modificationTime` (uint64 each) |
| `DIR_HEADER` | 1 | `parentId[12] , creationTime , modificationTime` |
| `DIR_ITEM` | 2 | `spillRoot , uint8 nameCount , nameEntries[]` (max 4096 bytes, else spill tree) |
| `DIR_INDEX` | 3 | sequential directory listing entry (uses `offset` as counter) |
| `INLINE_DATA` | 4 | file bytes, `offset` = byte offset in the file |
| `EXTENT_DATA` | 5 | `int64 blockOffsets[]`, `offset` = byte offset covered |

`DIR_ITEM` keys use a CRC32C of the name in the `offset` component and store a
list of `{ locationGuid[12], locationType, nameLength, name[] }` entries to
handle collisions. Data is stored inline while the file is at most
`inlineDataThreshold` (16 KiB) and converted to extent blocks in the DATA area
above that size. FileTree keys and values are big-endian; the enclosing B+tree
node header and item offsets are little-endian as described in 4.6.

`SimpleFuseFS` marks the tree dirty on every mutating FUSE operation; it commits
on `flush`/`fsync`, every 5 seconds from a scheduler thread, and when the mount is
shut down after the kernel flushes it. Its `close()` does not commit a dirty tree,
so an abrupt exit can lose up to five seconds of changes. A failed periodic
commit permanently fails the mount (later operations return `EIO`).

### 6.5 What is held in memory

Nothing that grows with the amount of user data is held in memory. A value is read
from its B-tree when it is needed, and only an API call that returns a collection
by design (`TodoListUnit.listItems`, `MessageChannelUnit.messages`, the inbox and
message-log listings of `NodeUserHandle`) collects its result.

| Data | Where it lives |
| --- | --- |
| signed operations of all units | `OperationTree` (kinds 0–3) |
| operations that are still being received | `PartialOperationStore` (kinds 8, 9). Every segment becomes DATA blocks linked to the previous segments, so receiving a segment only writes its own bytes. |
| todo items | `OperationIndex` (kind 10) plus the defining operation |
| received direct messages and attachments | `UserInbox`, a `BlobTree` (kind 11) |
| delivery marks of sent messages | `OperationIndex` (kind 12) |
| files and directories | `FileTree` (kind 4, 7) |

Deliberately kept in memory is metadata of bounded size per node, user or unit: the
clocks and entity counters, the active node sets, the authorization state of a unit
(members and roles), the registry of units, the participation list, the highest
operation clock per source node and the shared-folder labels of a user, the root
directory GUID, and the header of the user's `snapshotState` (the snapshot file tree
itself is referenced by its root offset).

Known limits: an operation is handled as one byte array when it is served in
segments (`createTransfer`) or assembled from its partial segments, so a single
operation must fit into memory; the file-tree snapshot of a join response is one
message; and every replay of a unit's log (startup, merge, local content operation)
reads the whole log and verifies every signature.

## 7. Synchronization

### 7.1 Active nodes

Each SyncUnit tracks a replicated set of active node keys. Membership is based on
node keys; at least one user participating in the unit sponsors a node. A node may
host several users in the same unit and is represented once.

The active-node set carries a version (node key + clock) and a three-phase
leaving process (`A`, `B`, `I`). Sets are exchanged when their versions differ;
a received strict superset replaces the local version, otherwise a local change
increments the version.

Leaving uses the three-phase confirmation protocol documented by the
`ActiveNodeSet` implementation: nodes confirm the leaving status, then removal,
then return to idle. Concurrent phase-A processes are resolved by process id.

Non-user-unit peer selection uses the unit active set once it contains more than
the local node. While a unit only knows itself, it probes all known peers to
bootstrap its active set.

### 7.2 Operation synchronization

Each node seeks all operations of all nodes for the units it participates in.
Within a SyncUnit operations are retrieved in order per source node without gaps;
a node tracks the maximum retrieved clock per source.

The user/home SyncUnit history is split internally into accepted, local and staging
operation trees. A single public view combines them. Retrieved complete operations
go to staging and are periodically reconciled into the accepted tree; the last
operation of a response may be partial and is stored in the user's `PartialOperationStore`
(kind 8, slotted by source node) until the remaining bytes arrive. User-operation
transfers are byte-budgeted and segmented with per-operation offsets.

The authorization and content operations of every other SyncUnit are stored in the
operation B-tree of the unit.
Responses always carry authorization operations and transfer content operations
incrementally using per-source content clocks and the request byte budget.
Content transfers are segmented with per-operation offsets: an oversized
operation is split across responses and the receiver persists the partial payload
in the `PartialOperationStore` of the unit (kind 9, slotted by operation ID) and
resumes from the stored received length. A completed operation is verified and added
to the log, and only then is its partial dropped.

### 7.3 Initial synchronization and snapshots

Initial user synchronization transfers the accepted operation history plus a
file-tree snapshot as `(entityId, parentId, name, directory, content)` entries and
the contact list. The receiver reconstructs the local `FileTree` from those
entries and replays/merges operations. The local `snapshotState` remains the
baseline for stable-log checkpoints but is not transferred; after materialization
it is stored as a reference to the local `FileTree` root.

### 7.4 Log truncation

The causally stable timestamp is the minimum `(maximumOperationClock, nodeId)` over
the active nodes. A snapshot is created for that timestamp and accepted operations
older than it may be removed. Direct-message and participation operations remain
in the USER log until a materialized message snapshot replaces them.

## 8. When a write becomes durable

| Trigger | What is written |
| --- | --- |
| any local user operation (`recordLocalOperation`: FUSE create/write/truncate/rename/delete, status change, message send) | operation B-tree, `FileTree`, `NodeState` metadata, `DataStorage.commit()` |
| receiving/staging/merging remote operations, SyncUnit joins, invitations, role changes | `persistState()` |
| sync with peers (`Sync now`) | `persistState()` after each ingested batch |
| stable-log truncation (`truncateStableLog`) | new `snapshotState` + `persistState()` |
| `SimpleFuseFS` `flush`/`fsync` / 5 s timer / clean unmount | `DataStorage.commit()` of the dirty `FileTree` root handle |
| explicit close (`Node.close`) | one final `persistState()` before the storage file is closed |

The node writes new tree roots and rewrites the `NodeState` metadata blob on
every persist. Each shared-folder tree is updated in place by accepted content
operations and its root is stored in the unit-root table; all unit roots are
flushed with the rest of the state. User file trees are updated copy-on-write. The state is already written when an
operation is recorded; derived state (file trees, todo item indexes) is rebuilt in the data file without an extra
commit, and a sync batch commits once at its end.

## 9. Security properties of the stored data

- **No encryption at rest.** `node.db` contains the peer private key, every user's
  private key, all logs, messages and file contents in clear text. The README and
  `doc/users-and-nodes.md` explicitly rely on filesystem permissions.
- Exported credentials are the only encrypted artifact: `UserCredential` with
  passphrase-derived AES-GCM (`CredentialProtection`), salt and IV stored beside
  the ciphertext.
- Integrity of *replicated* data is enforced cryptographically: operation
  signatures (Ed25519) in the operation B-trees.
- Integrity of the *storage layer* is structural only: magic/version checks,
  offset and length validation, refcount bookkeeping, plus the optional
  `StorageCheck` scan. There are no per-block checksums.