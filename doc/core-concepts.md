# Core Concepts

## Users, Nodes and SyncUnits

A **user** is an identity with an Ed25519 key pair. Its public key derives a `UserId`; the public key remains the material used to verify signatures. For replication, a user also has a `USER` SyncUnit: an independently replicated unit of data with its own operation history, materialized state, clock and membership rules.

A **node** is one process with its own node key pair and one `node.db` file. Its public key derives a `NodeId`; the private key authenticates the node. A node an synchronize several users.

A **sync unit** is an independently replicated, identified collection of data
shared by a set of users. Data is typically synchronized between nodes using an operation log, but other forms of data synchronization are possible as well. Each unit defines it's own content and authorization rules.

Each user has a participation list of SyncUnits, and the node synchronizes the units in those lists.

### User SyncUnits

Every user has exactly one `USER` SyncUnit. Its id is derived from the `UserId`, so every node hosting the user arrives at the same id without any coordination or additional state: the 32 bytes of the `UserId` take the place of the `NodeId` in the `FullGuid`, and the counter is 0.

```C
struct UserSyncUnitId { // a FullGuid
    uint8_t userId[32]; // UserId of the owner, in place of the NodeId
    uint64_t counter;   // always 0
};
```

The owner of a `USER` SyncUnit is recovered from its id the same way.

How a node obtains the SyncUnit depends on how the user got onto the node:

- **Creating a user**: the user, and thus its SyncUnit, is new and exists on no other node. The node creates the SyncUnit locally: the Lamport clock is set to 1 and the initial, empty snapshot is stored at timestamp `(0, NodeId 0…0)`.
- **Importing a user**: the SyncUnit already exists on the nodes hosting the user. Creating a fresh, empty SyncUnit would start a diverging history, so the importing node instead looks for an existing node hosting the SyncUnit and joins it (see [Joining](#joining)): it downloads the causally stable snapshot and then all operations after it. Until the join is complete, the SyncUnit is not available on the importing node, and neither is the user's data, such as the contact list.

When a user is removed from a node, its SyncUnit is removed from that node as well.

Joining is not implemented yet: an imported user's SyncUnit stays unavailable.

The SyncUnit currently contains the user's contact list (see [Contacts](contacts.md)). Its operations are signed with the user key; see [Signed Operations](#signed-operations).

## Node State Locking

Each node has a single global lock, protecting the whole node state. Whenever reading or mutating the node state, the lock needs to be acquired. No blocking operations such as network access is performed while holding the node lock. The data storage is mutated and written while holding the lock.

## Identity concepts

The following table gives an overview of the key concepts and terms related to identity.

- **node** (running replica and its local database): One running `Node` instance and its `node.db`. A node has one node key pair and can host multiple users.
- **NodeId** (node identity): A 32-byte identifier derived as `SHA-256(ASCII("p2p-sync:node-id:v1:") || PubKey.bytes())`. `PubKey.bytes()` is the canonical serialized libp2p `PublicKey` protobuf (key type and raw key data). A remote node's identifier may be named `peerNodeId`.
- **node key pair** (node key material): The Ed25519 key pair associated with a node. The public key derives its `NodeId`; the private key authenticates the node.
- **peer** (communication partner): A node with which this node communicates, typically a remote node. Identify it by the peer's `NodeId` (`peerNodeId`). `PeerId` is a distinct libp2p transport encoding, not an alias for `NodeId`.
- **user** (user identity): An identity independent of any one node. The same user can be hosted on multiple nodes. A user's `USER` SyncUnit is its replicated data, not the identity itself.
- **user key pair** (user key material): The Ed25519 key pair whose public key derives the `UserId`; the private key signs user-authored operations.
- **UserId** (user identifier): A 32-byte identifier derived as `SHA-256(ASCII("p2p-sync:user-id:v1:") || PubKey.bytes())`. Public keys are retained separately wherever signature verification is required.
- **node configuration** (node key storage): The node key pair is generated when the `node.db` is created and stored as a `NodeConfigurationProto` under root ref handle 3. It never changes afterwards.
- **guid** (entity identifier): A globally unique identifier, built from a `NodeId` and a counter. The counter is scoped to a node/sync unit, so the id is only unique within its scope. Represented by a `FullGuid` or `ShortGuid`.
- **`FullGuid`** (full entity identifier): `NodeId[32], counter[8]`, a 40-byte representation of the guid, containing the full `NodeId` an dhte counter
- **short node ID** (local GUID node component): A mapped 32-bit, node-local number used only in `ShortGuid`. It is not globally meaningful and must not be confused with `NodeId`.
- **`ShortGuid`** (local entity identifier): `shortNodeId[4], counter[8]`, a 12-byte identifier used only in local file/GUID trees

The goal of the short node ID and the short GUID is to reduce the storage overhead of using the full guid, by mapping the 32 byte nodeId to a much shorter 4 byte local ID. This mapping is local to each node and sync unit, and local IDs are never exchanged between nodes, except potentially during initial snapshot transfers. The short IDs are allocated on-demand. Note that the node entries are never removed (they might live indefinitely in the data), thus the mapping table grows indefinitely, although slowly.

## Distributed Clocks and Ordering

Each SyncUnit typically maintains a 64-bit Lamport clock. A node increments the unit clock for every operation it authors in that unit. Received operations advance the unit clock to at least the received value.

To obtain a global ordering of states or operations, the lamport clock (big endian) is prepended to the `NodeId`, forming a `Timestamp`. They can then be compared lexicographically to create a global order.

```C
struct Timestamp {
    uint64_t lamportClock; // big endian
    uint8_t nodeHash[32]; // SHA-256 hash of the node's public key
};
```

The `Timestamp`s are unique and used to order operations within a sync unit, or to determine the latest write for last-write-wins semantics.

## Operations and Snapshots

### Signed Operations

Operations authored by a user are stored as `SignedOperationProto`s keyed by their `Timestamp`. The `data` field contains the serialized operation (for a `USER` SyncUnit a `UserSyncUnitOperationProto`); the signature is created with the user's private key over the bytes of the timestamp followed by `data`. Binding the timestamp into the signature prevents moving an operation to another position in the history.

When authoring an operation locally, the node increments the SyncUnit clock, builds the timestamp from the new clock value and its own `NodeId`, signs the operation, appends it to the `OperationTree` and applies it to the current state.

## Active Nodes

For various purposes, the system keeps track of the set of active nodes. They are tracked per sync unit. This set includes all nodes that are currently participating in the network and are expected to contribute to the synchronization process. Note that this does not mean the nodes are currently operating or reachable. A node can go offline for days or weeks and still be considered active.

Each sync unit stores the set of active nodes. For each node, some additional data is maintained (see below). The active node sets are exchanged and merged between nodes to maintain a consistent view of the network.

```ts
type ActiveNodeSet = {
    version: FullGuid
    // when not present, the phase is `I`
    leavingProcess?: {
        phase: 'A' | 'B'; // current phase of the leaving process
        processId: FullGuid // unique identifier for the leaving process
        leavingNodeId: NodeId // SHA256 of the leaving node's public key
        lastOperationClock: number; // clock value of the latest known operation from the leaving node
        confirmedBy: Set<NodeId>; // nodes that have confirmed the leaving status of this node
    },
    nodes: Record<string, // NodeId
    {
        lastSeen: Instant; // instant when the node has last been seen
    }
}
```

The last seen timestamps are stored in the `ActiveNodeInfo`. It contains local information for the active nodes. The last seen timestamps are copied into the `ActiveNodeSet` when the `lastSeen` there is one day older than the local last seen timestamp;

```ts
type ActiveNodeInfo = {
  [key: string]: {
    // SHA256 of node public key
    lastSeen: Instant; // timestamp when the node has last been seen
    maximumOperation: Timestamp; // maximum operation time stamp for this node
  };
};
```

### Versioning

The node sets to not change frequently. To avoid repeated transfer between nodes, whenever a set changed, the sync unit clock is incremented and included in the metadata of the set, together with the node identifier. If a node receives a superset of it's local set, it replaces it's own set with the received set, including clock and node identifier metadata. Before transferring the whole sets, the clock and node identifiers of the sets are compared. If they are equal, no transfer is necessary.

### Joining

When a node wants to join the network, it first contacts an existing node and requests a the start of a join transaction. The existing node add the new node to it's `ActiveNodeInfo`, using the timestamp of the current causally stable snapshot as `lastSeenTimestamp`. This blocks log truncation for that snapshot.

Then the snapshot is transferred to the joining node. Afterwards the joining node is fully operational and will continue with downloading all available operations.

### Leaving

TODO: rework this section: allow a set of nodes to leave concurrently

To track the leaving process of a node, a three phase approach is used. Initially, all nodes are in phase I (idle). When a node is marked leaving manually or automatic (for example due to prolonged inactivity), some other node marks the node as leaving in its active node set. This starts phase A. In this phase, all nodes confirm the reception of the leaving status for that node and make sure, they have received all operations from that node. Once a node has accumulated all confirmations, that node starts phase B. In phase B, all nodes remove the leaving node from their active node set and confirm the reception of phase B. Again, once a node has collected all confirmations, it starts phase I, in which any node can initiate a new phase A.

This protocol ensures that nodes are leaving in lockstep. When a node starts phase A, a random process ID is generated. When two phase A processes are initiated concurrently, the process with the higher process ID is aborted.

When merging an active node set, each node checks the last operation locally available for the leaving node. If it matches the value in the leaving entry, the node confirms the reception of the leaving status for that node. If the local clock for the node is below the clock in the leaving entry, confirmation is postponed until the corresponding operations have been retrieved. If the local value is above the clock in the leaving entry, the clock in the entry is updated and the existing confirmations are cleared.

If the last operation clock source node is leaving, the confirmations are cleared as well and the local clock is used. This avoids stalling the leaving process, if an operation is only available on a node that became inaccessible.

Once all nodes have acknowledged the leaving status, the B phase is started, in which all nodes remove the leaving node from their active node set. Once a node has accumulated all phase B confirmations, the I phase is started, in which a new process can be initiated.

## Operation Storage and Synchronization

This section describes how sync units which use operation based synchronization store and manage operations and state snapshots. Each sync unit defines a data structure stored in the data storage representing a snapshot. Then, each sync unit keeps track of

- `OperationTree`: Keeps track of the operations performed on the sync unit
- `SnapshotTree`: References a snapshot after a certain number of operations in order to enable quick operation revert/redo.
- `OperationStagingTree`: Contains operations retrieved from other peers, which have not yet been applied to the `Operation` and `SnapshotTree`
- `CurrentState`: Snapshot containing the current state of the sync unit, after applying all operations in the `OperationTree`

In order to incorporate operations received from other nodes, the state of the sync unit has to be reversed to a state before the new operations are applied. This is achieved by periodically keeping snapshots of state.

The key of each entry is an operation timestamp. The value is the root block offset of the snapshot root block, representing the state of the file system AFTER applying the operation.

When a fresh sync unit is created, the lamport clock is set to 1, and an initial snapshot at operation 0 of the empty sync unit is created. This ensures that there is always a baseline snapshot to revert to when incorporating new operations.

```C
struct SnapshotKey {
    uint8_t operationId[40]; // the operation timestamp corresponding to this snapshot
};

struct SnapshotValue {
    uint64_t rootBlockOffset; // the root block offset of the file system root block
};
```

When a new operation is created locally, it is appended to the operation tree and applied to the current state. This is possible, since by definition the new operation comes after all other known operations. However, operations retrieved from other nodes are first stored in the operation staging tree and only periodically applied to the operation tree and the snapshot tree, as doing so requires reverting to a state before the new operations an applying all later operations.

### Operation Retrieval

The goal of each node is to retrieve all operations of all other nodes. Operations are always retrieved in-order per peer node (ordered by the distributed clock), without gaps. Thus to keep track of the progress, a node simply has to keep track of the maximum operation retrieved per node. (Stored in the active node info)

To request operations from a peer, a node sends a list of node ids / clock pairs. The peer responds with the next operations (per node) which are stored on the peer.

Each node maintains an `OperationStagingTree`, structured exactly like the `OperationTree`. It contains all operations which have been retrieved completely, but not yet merged into the file system. The staging tree is merged with the file system periodically.

When a node requests operations from a peer, the peer responds with a list of operations. All operations but the last have to be complete. The data of the last operation may be truncated. All operations are added directly to the `OperationStagingTree` and their corresponding maximum retrieved clock values are updated in the `ActiveNodeInfo`.

Incomplete operations are stored in the `OperationStagingTree` as well. Additional requests are sent to the same or other peers, requesting the remaining data of the incomplete operation. Note that no additional operations from a node are retrieved until its incomplete operation has been fully retrieved.

### Log Truncation

For log truncation, we need to determine the causally stable timestamp. This can easily be achieved by creating operation timestamps from the `maximumOperationClock` of the active node info (combined with the corresponding node id) and taking the minimum across all active nodes. Then a snapshot is created for that timestamp, and all operations older than the causally stable timestamp can be safely truncated.
