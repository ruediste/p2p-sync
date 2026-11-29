# Persistence and Synchronization

This document is the unified design and implementation reference for p2p-sync's
storage, identity, synchronization and on-disk formats. It replaces the earlier separate design and persistence documents.

## Concepts

### Users, Nodes and SyncUnits

A **user** is an identity with an Ed25519 key pair. Its public key derives a
`UserId`; the public key remains the material used to verify signatures. For
replication, a user also has a `USER` SyncUnit: an independently replicated unit
of data with its own operation history, materialized state, clock and membership
rules.

A **node** is one process with its own node key pair and one `node.db` file. Its
public key derives a `NodeId`; the private key authenticates the node. A node can
synchronize several users. Each user has a participation list of SyncUnits, and
the node synchronizes the units in those lists.

SyncUnit types are currently `USER`, `SHARED_FOLDER`, `TODO_LIST` and `MESSAGE_CHANNEL`.
Each user also has a special home `SHARED_FOLDER` unit that owns the user's file
tree. The `USER` unit carries contacts, messages, participation and labels. Shared
folders carry a file tree and a per-user label; todo lists and message
channels carry their own content operations.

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


## Identifiers and clocks

### Full and short GUIDs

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

### Lamport clocks

Each SyncUnit maintains a 64-bit Lamport clock. A node increments the unit clock
for every operation it authors in that unit and includes the clock plus its node
Id in the operation ID. Received operations advance the unit clock to at least
the received value. The clock is stored with the unit, not as a root-block field.

## Application formats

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

Full entity IDs remain `NodeId[32]### `BlockChain`, `BlobTree` and `BlobStorage` — blobs of any size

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

File content belongs in `FileTree`; operation payloads belong in `OperationTree`. | counter[8]`; `FileTree` and `GuidTree` use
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