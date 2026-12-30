# Core Concepts

## Users, Nodes and SyncUnits

A **user** is an identity with an Ed25519 key pair. Its public key derives a `UserId`; the public key remains the material used to verify signatures. For replication, a user also has a `USER` SyncUnit: an independently replicated unit of data with its own operation history, materialized state, clock and membership rules.

A **node** is one process with its own node key pair and one `node.db` file. Its public key derives a `NodeId`; the private key authenticates the node. A node can synchronize several users.

A **sync unit** is an independently replicated, identified collection of data
shared by a set of users. Data is typically synchronized between nodes using an operation log, but other forms of data synchronization are possible as well. Each unit defines it's own content and authorization rules.

A node has the `USER` SyncUnit of each of its users, and the units these users take part in. There are two types:

- `USER`: the data of a single user, see below.
- `SHARED_FOLDER`: files shared by several users with different roles, see [Shared Folders](shared-folder-storage.md).

### User SyncUnits

Every user has exactly one `USER` SyncUnit. Its id is derived from the `UserId`, so every node hosting the user arrives at the same id without any coordination or additional state: the 32 bytes of the `UserId` take the place of the `ParticipantId` in the `FullGuid`, and the counter is 0.

```C
struct UserSyncUnitId { // a FullGuid
    uint8_t userId[32]; // UserId of the owner, in place of the ParticipantId
    uint64_t counter;   // always 0
};
```

The owner of a `USER` SyncUnit is recovered from its id the same way.

How a node obtains the SyncUnit depends on how the user got onto the node:

- **Creating a user**: the user, and thus its SyncUnit, is new and exists on no other node. The node creates the SyncUnit locally: the Lamport clock is set to 1 and the initial, empty snapshot is stored at timestamp `(0, ParticipantId 0…0)`.
- **Importing a user**: the SyncUnit already exists on the nodes hosting the user. Creating a fresh, empty SyncUnit would start a diverging history, so the importing node instead looks for an existing node hosting the SyncUnit and joins it (see [Joining](#joining)) by retrieving all of its operations. Until the join is complete, the SyncUnit is not available on the importing node, and neither is the user's data, such as the contact list.

When a user is removed from a node, its SyncUnit is removed from that node as well.

The SyncUnit contains the user's contact list (see [Contacts](contacts.md)), the outbox, sent messages and inbox for direct messages (see [Messages](messages.md)), and the list of [shared folders](shared-folder-storage.md#folders-of-a-user). Its operations are signed with the user key; see [Signed Operations](#signed-operations).

## Node State Locking

Each node has a single global lock, protecting the whole node state. Whenever reading or mutating the node state, the lock needs to be acquired. No blocking operations such as network access is performed while holding the node lock. The data storage is mutated and written while holding the lock.

## Identity concepts

The following table gives an overview of the key concepts and terms related to identity.

- **node** (running replica and its local database): One running `Node` instance and its `node.db`. A node has one node key pair and can host multiple users.
- **NodeId** (node identity): A 32-byte identifier derived as `SHA-256(ASCII("p2p-sync:node-id:v1:") || PubKey.bytes())`. `PubKey.bytes()` is the canonical serialized libp2p `PublicKey` protobuf (key type and raw key data). A remote node's identifier may be named `peerNodeId`.
- **node key pair** (node key material): The Ed25519 key pair associated with a node. The public key derives its `NodeId`; the private key authenticates the node.
- **participant** (a node taking part in a sync unit): One participation of a node in one sync unit. It starts when the node creates or joins the unit, and ends when it leaves or is removed. A node is a separate participant in each of its units. If it joins a unit again, it becomes a new participant, while it remains the same node.
- **ParticipantId** (participant identity): A random 32-byte identifier, generated for each new participant and stored in the unit. It is used instead of the `NodeId` in timestamps and guids. The clock and the guid counter of a unit are lost when it is removed from a node. Using the `NodeId`, the node could create the same timestamps and guids again with a different content after joining again, and the nodes would never converge.
- **author** (role of a participant): The participant which has created an operation. Its `ParticipantId` is part of the timestamp of the operation. Not to be confused with the user who made the change and has signed the operation, see [Signed Operations](#signed-operations).
- **peer** (communication partner): A node with which this node communicates, typically a remote node. Identify it by the peer's `NodeId` (`peerNodeId`). `PeerId` is a distinct libp2p transport encoding, not an alias for `NodeId`.
- **user** (user identity): An identity independent of any one node. The same user can be hosted on multiple nodes. A user's `USER` SyncUnit is its replicated data, not the identity itself.
- **user key pair** (user key material): The Ed25519 key pair whose public key derives the `UserId`; the private key signs user-authored operations.
- **UserId** (user identifier): A 32-byte identifier derived as `SHA-256(ASCII("p2p-sync:user-id:v1:") || PubKey.bytes())`. Public keys are retained separately wherever signature verification is required.
- **node configuration** (node key storage): The node key pair is generated when the `node.db` is created and stored as a `NodeConfigurationProto` under root ref handle 3. It never changes afterwards.
- **guid** (entity identifier): A globally unique identifier, built from a `ParticipantId` and a counter. The counter is scoped to a participant, so the id is only unique within its scope. Represented by a `FullGuid` or `ShortGuid`.
- **`FullGuid`** (full entity identifier): `ParticipantId[32], counter[8]`, a 40-byte representation of the guid, containing the full `ParticipantId` and the counter
- **short participant ID** (local GUID component): A mapped 32-bit, node-local number used only in `ShortGuid`. It is not globally meaningful and must not be confused with `ParticipantId`.
- **`ShortGuid`** (local entity identifier): `shortParticipantId[4], counter[8]`, a 12-byte identifier used only in local file/GUID trees

The goal of the short participant ID and the short GUID is to reduce the storage overhead of using the full guid, by mapping the 32 byte participant ID to a much shorter 4 byte local ID. This mapping is local to each node and sync unit, and local IDs are never exchanged between nodes, except potentially during initial snapshot transfers. The short IDs are allocated on-demand. Note that the entries are never removed (they might live indefinitely in the data), thus the mapping table grows indefinitely, although slowly.

## User Proofs

Many protocols need to know which users a peer hosts, for example to deliver messages or to synchronize a sync unit. The protocol `/p2p-sync/user-proof/1.0.0` is a shared function of the node for this purpose. A peer proves that it hosts a user by showing that it knows the user's private key.

The verifying node (verifier) sends a random nonce together with the ids of up to 100 users. The other node (prover) returns a proof for each of these users it hosts, signed with the key of the user:

```C
struct UserProofData {
    char    domain[23];         // ASCII "p2p-sync:user-proof:v1:"
    uint8_t channelBinding[32]; // Noise handshake hash of this connection
    uint8_t verifierNodeId[32];
    uint8_t proverNodeId[32];
    uint8_t nonce[32];
    uint8_t userId[32];
};
```

Each side takes the channel binding and the node ids from its own end of the connection, never from received data. The channel binding is the final hash of the Noise handshake. It covers all keys of the handshake, including a fresh ephemeral key of each side, so it is the same on both ends and different for every connection.

If a node forwards the challenge to a node which really hosts the user, that node signs the handshake hash and node ids of _its_ connection to the forwarding node. The verifier expects those of its own connection and rejects the proof. For the same reason, a proof cannot be used on a later connection.

Proofs are remembered for the connection they were made on, and are shared by all protocols using that connection. A user which was not proven is asked for again after five minutes, or on a new connection.

A proof only shows that the peer knows the key of the user. It does not show that the user's sync units are available on the peer: an imported user is proven even if its USER SyncUnit has not been joined yet.

Known limitations:

- Each challenged node learns which users the verifier is interested in.
- Everybody who knows a `UserId` can determine whether a reachable node hosts that user. The other users of the node are not revealed.

## Distributed Clocks and Ordering

Each SyncUnit typically maintains a 64-bit Lamport clock. A node increments the unit clock for every operation it authors in that unit. Received operations advance the unit clock to at least the received value.

To obtain a global ordering of states or operations, the lamport clock (big endian) is prepended to the `ParticipantId` of the author, forming a `Timestamp`. They can then be compared lexicographically to create a global order.

```C
struct Timestamp {
    uint64_t lamportClock; // big endian
    uint8_t participantId[32]; // of the author
};
```

The `Timestamp`s are unique and used to order operations within a sync unit, or to determine the latest write for last-write-wins semantics.

## Operations and Snapshots

### Operation Parts

An operation consists of a list of parts. Part 0 is the operation object, a protobuf message. It is limited to 4 MiB, as it has to be loaded into memory. The limit applies when authoring an operation and when receiving one, so it has to be the same on all nodes. It can be followed by data parts of any size, such as the attachments of a message or the content of a file. Their meaning depends on the operation.

The operation object contains a `DataPartProto` for each data part, with the length and the SHA-256 hash of the data. For example, the one of a file is in the attachment list. Each type of sync unit determines the expected data parts from the operation object (`OperationBasedSyncUnit.dataParts`). An operation with a missing or additional part, or without a hash, is not valid.

Applying an operation does not read the data parts. If they become part of the state, they are copied by reference (see [Copying Blobs](data-storage.md#copying-blobs)).

### Signed Operations

Operations authored by a user are identified by their `Timestamp`. Part 0 is a `SignedOperationProto`: its `data` field contains the serialized operation (for a `USER` SyncUnit a `UserSyncUnitOperationProto`), its `signature` field the signature, and its `userPublicKey` field the public key of the user who made the change. The `UserId` is derived from this key. The signature is created with the user's private key over the following bytes:

```
"p2p-sync:operation:v1:" || timestamp || SHA-256(data)
```

The data parts are covered by the hashes in the operation. As the operation is only created after the data has been collected, the hashes can be calculated at the same time, so large parts do not have to be read again for signing. An operation taking over data from elsewhere takes over its hash too.

Binding the timestamp into the signature prevents moving an operation to another position in the history. The prefix prevents using a signature created for another purpose as an operation: everything signed with a user key starts with a different prefix.

The signature only proves which user has made the change. The unit decides whether this user may do so. Operations of a `USER` SyncUnit are only accepted from its owner. In a shared folder, this depends on the members at the position of the operation in the order. It is therefore only checked when applying the operation, see [Users of a Participant](#users-of-a-participant).

When authoring an operation locally, the node increments the SyncUnit clock, builds the timestamp from the new clock value and its own `ParticipantId`, signs the operation, appends it to the operation list and applies it to the current state.

## Participants

The nodes taking part in a unit are its **participants**. An **active participant** can author operations, and has to receive those of all others. This does not mean that its node is currently operating or reachable: a node can be offline for weeks while its participant is still active.

A participant is identified by its `ParticipantId`, and not by the `NodeId`. If a node leaves a unit or is removed from it, its participant is not active anymore and never becomes active again. The node can only join as a new participant. In the user interface, participants are just called nodes.

As long as it is clear which unit is meant, this document also refers to the node of a participant as an active node, or says that a node is added or removed.

The participants are part of the replicated state and are changed by operations, see [Participants of a Unit](#participants-of-a-unit). As operations are applied in the same order everywhere, all nodes arrive at the same set.

The other nodes wait for the acknowledgments of an active participant before they [remove operations](#log-truncation). A node which is not used anymore therefore has to leave, or has to be removed by another one. The users page lists the nodes of each user, tells which ones have not acknowledged the latest changes, and allows renaming and removing them. Nodes are only removed if the user decides it, so a node which was just not used for a long time is never removed by mistake.

### Joining

When a user is imported, the node creates an empty unit with a new `ParticipantId`, which is marked as _joining_. This is saved, so joining continues after a restart. Importing a user starts joining immediately, otherwise it happens as soon as a node hosting the user is available. There are two steps:

1. The node is added to the unit and receives a snapshot, using the [Join Protocol](#join-protocol).
2. The operations after the snapshot are retrieved and merged by the [Sync Protocol](#sync-protocol), in the same way as for units which are available. They are retrieved from the same node as the snapshot, the _supplier_.

While joining, the state of the unit is incomplete:

- It is treated as not available everywhere else, for example when messages are received.
- No operations can be recorded.
- The node rejects requests for its operations with `SYNC_UNIT_UNAVAILABLE`. Thus nodes which are both joining do not complete each other's units.

The unit becomes available once a transfer of operations has been completed, all of them have been merged, and the node has received the operation adding itself. The node then has everything the other node had at the start of the transfer. If all other nodes hosting the user are lost, joining never completes.

#### Join Protocol

The protocol `/p2p-sync/unit-join/1.0.0` uses the same message format, proofs and keep alive messages as the [Sync Protocol](#sync-protocol).

1. **Request.** The `JoinRequestProto` contains the new `ParticipantId` and the name of the node, and what it has received already.
2. **Adding the participant.** The responding node adds it to the [participants of the unit](#participants-of-a-unit) unless it knows it already. This happens before sending anything else, so no operation the new node needs can be removed. If several nodes add it, the later operations have no effect.
3. **Start.** The `JoinStartProto` contains the timestamp of the [base snapshot](#snapshots), and for each author up to which clock value its operations are contained in it. These become the `ReceivedClocks` of the new node.
4. **Snapshot.** The entries of all trees of the state are sent in order, large ones in chunks of up to 64 KiB. They do not depend on how the trees and blobs are stored. The short participant ids are sent first, as many keys contain them. The new node takes them over, since its own mapping is still empty.
5. **End.** The new node checks the snapshot, and uses it as its own base snapshot.

The base snapshot is used instead of the current state, as operations which are earlier than the current state could still arrive. Before adding the node, the responding one advances its base snapshot as far as possible. Afterwards, the base snapshot does not change until the new node has acknowledged something, since no later operation is stable.

**Interrupted transfers.** Up to 1 MiB is written per transaction, together with the position reached. The next request contains the position and the snapshot it belongs to. If the responding node still has this snapshot, it continues there. Otherwise, the transfer starts from the beginning. The same applies after switching to another supplier, even if its snapshot has the same timestamp, as its short participant ids can be different.

**A single supplier.** While joining, a node only uses the supplier. The other nodes do not know the new node yet, so they do not wait for its acknowledgments and can remove operations it is missing (see [Log Truncation](#log-truncation)). After joining, it can use any node:

- Without knowing the `PARTICIPANT_ADD`, another node only removes operations which the supplier authored or acknowledged before adding the new node. The operations of the supplier arrive in order, so its later ones only arrive after the `PARTICIPANT_ADD`.
- The supplier had all of these operations when it added the new node, so the new node has received them, or their effect as part of the snapshot.
- The supplier itself waits for the acknowledgments of the new node, as it has added it before sending anything.

**Supplier lost.** The new node stores the peer id and the name of the supplier. If the supplier cannot be used, for example because it is offline, the new node waits for it. The users page shows this, and if another node hosting the user is known, asks whether to use that one instead. Then the first node which sends a snapshot becomes the new supplier, and everything received before is discarded. If the previous supplier returns first, joining continues where it was interrupted.

**Validation.** The format of each entry is checked before storing it. In the end, `StateCheck`s verify that the entries are consistent, for example that each message in the inbox has an entry in the index. An invalid snapshot is discarded, and the peer is not used for some time. Changes which do not affect the consistency cannot be recognized, such as a missing contact. This is not a restriction, as every node hosting the user can author such changes anyway.

The classes involved are `JoinProtocol`, `JoinService` for the new node, and `JoinResponseService` with the `SnapshotReader` for the responding node. The trees are determined by the slots of the state block, see `SlotBlock.trees`. Thus additions to the state are transferred without further changes, but need a `StateCheck`.

### Leaving

When a user is removed from a node, the node records `PARTICIPANT_LEAVE` as its last operation. Whoever has applied it has all operations of the node, and does not wait for it anymore. Nothing else has to be agreed upon, so several nodes can leave concurrently. If no other active node remains, `PARTICIPANT_LEAVE` has no effect: the last node stays active and keeps the data, and the user is not removed from it. Therefore, a node which has left still retrieves the operations of nodes which do not know this yet.

Afterwards, the user is not available on the node anymore, but the data is kept until another node has received the operation. The [change notifications](#change-notifications) of the other nodes show this. This also works after a restart. If no other node can be reached, the user is asked whether to wait, or to remove the data immediately. In the latter case, the node has to be removed by another one.

### Removing Lost Nodes

A node which is lost cannot leave. Another active node removes it by recording `PARTICIPANT_REMOVE`. The remaining nodes can have received different operations of the lost one, and must all end up with the same ones:

1. After applying the `PARTICIPANT_REMOVE`, the participant of the lost node has the status _removing_. A node which knows this does not exchange operations with it anymore.
2. Operations of the lost node which others have received before are still passed on and applied. The nodes also still wait for its acknowledgments.
3. Each active node confirms the removal with its next acknowledgment. Everything it has received from the lost node was received before the confirmation. As operations are transferred in the order of their timestamps, whoever receives the confirmation has these operations too.
4. Once all active nodes have confirmed, no further operations of the lost node can arrive. The status changes to _removed_, and nobody waits for the node anymore.

If a second node is lost in the meantime, its confirmation is missing. The removal completes after removing this node too. Operations only the second node had received are lost.

A `PARTICIPANT_REMOVE` authored by a node which is being removed itself, according to the order of the operations, is ignored. Thus two nodes removing each other do not both disappear.

#### Returning Nodes

If a node returns after its participant has been removed, the others reject its requests with `SYNC_PARTICIPANT_REMOVED`. The node then [joins](#joining) the unit again as a new participant. The supplier is the node which has rejected it, as others might not know about the removal yet.

Joining replaces the data of the node with the current state. The operations others have received before the removal are part of it. Changes no other node has received are lost. The dialog for removing a node warns about this. See `OperationBasedSyncUnit.rejoin`.

A node only accepts a supplier hosting a user who is known to have access. The new unit is still empty, so it does not know the members of a shared folder. It therefore remembers the users who had access before. Otherwise, it would not accept a supplier whose user is not listed in the invitation, and joining would never complete.

Before a node joins a shared folder again, it is [excluded](#excluded-nodes). If there are changes nobody has received, it remains so until the user agrees to lose them, and the files can be exported before. Otherwise, it joins again at once. The data of a user is replaced without asking.

A node can also have been added by a removed one, without the others knowing about it. It is recognized because it has operations of the removed node which the others are missing, and has to join again as well.

#### Conflicting Removals

Nodes which cannot reach each other can remove one another. Therefore, they exchange the removals they know with each request. If the nodes A and B have removed each other:

- If B removed A after having been removed itself, the removal of A has no effect. A still accepts the operations of B as long as its own removal is not completed.
- Otherwise, a rejected node only joins again if it has not completed the removal of the other one. Until then it was waiting for the acknowledgments of the other node, so it has not removed any operations the other one is missing. Only the changes of the node joining again which nobody has received are lost.
- If both removals are completed, each side continued without the other. The side with the earliest removal the other one does not know remains, and the nodes of the other side join again one after the other.

#### Excluded Nodes

If a node has been removed because none of its users may access the unit anymore, it does not join again. The others reject its requests with `SYNC_USER_REMOVED`, provided that it proves to host the former user. The node then marks the unit as _excluded_. It keeps the data, but no changes can be made, and nothing is supplied to other nodes. It still asks the others in each cycle. If a user has got access again, the request is rejected with `SYNC_PARTICIPANT_REMOVED` instead, and the node joins again like a [returning node](#returning-nodes).

The rejection contains the clock of the last operation the other node has received from the excluded one, and whether the removal is completed. This is used as follows:

- **Unpublished changes.** The excluded node remembers whether it has made changes the other node has not received, or which it made after the removal. If so, it only joins again after the user has agreed, as these changes are lost.
- **Removing the history.** Until the removal is completed, the node keeps its operations, since an earlier removal can still cancel this one (see below). Afterwards, it removes all operations and snapshots, and keeps only the current state.
- **Canceled removal.** If the node receives an earlier removal of the author of its own removal, it is not excluded anymore and continues normally.

The excluded node cannot verify the rejection. A malicious member could wrongly claim that the removal is completed. The files remain, but the unpublished changes could then not be sent anymore. See `OperationBasedSyncUnit.exclusionAfter` and `removeObsoleteHistory`.

Two users can remove each other concurrently, each on nodes the other side cannot reach. As the earlier removal wins, the following rules apply until a removal is completed:

- A node does not supply operations to the nodes of a removed user. The user could claim to have removed the other one before, to get access to further changes.
- But it still retrieves operations from them, as only they might have the earlier removal. Their operations made after the removal have no effect.
- The rejection contains the removals known to the rejecting node. The rejected node ignores it if it has removed the author of its removal before, or if the rejection comes from the node of a user it considers to be removed.

If only the nodes of these two users exist, none of them can decide this for the other one. Each user then continues with a separate copy.

#### Previous Participants

After a node has joined again, its previous participant can still be active in the unit it has joined. It would never acknowledge anything anymore, so the node removes it.

## Operation Storage and Synchronization

This section describes how sync units which use operation based synchronization store and manage operations and state snapshots. Each sync unit defines a data structure stored in the data storage representing a snapshot. Then, each sync unit keeps track of

- `OperationList`: The operations of the sync unit, both applied and received ones. A `BlobPartMap` (see [Blob Parts](data-storage.md#blob-parts)) with the operation timestamp as key
- `SnapshotTree`: References a snapshot after a certain number of operations in order to enable quick operation revert/redo.
- `OperationReceiveStates`: Contains an entry for each operation in the `OperationList` which was retrieved from another node and has not been applied yet
- `ReceivedClocks`: For each author, the clock value of its last complete operation, including the own ones
- `CurrentState`: Snapshot containing the current state of the sync unit, after applying all operations of the `OperationList` without an entry in the `OperationReceiveStates`

This is implemented by `OperationBasedSyncUnit`, independent of the content of the sync unit. The subclasses define the state and how an operation is applied to it.

In order to incorporate operations received from other nodes, the state of the sync unit has to be reversed to a state before the new operations are applied. This is achieved by periodically keeping snapshots of state.

The key of each entry of the `SnapshotTree` is an operation timestamp. The value is the root block offset of the snapshot root block, representing the state of the file system AFTER applying the operation.

When a fresh sync unit is created, the lamport clock is set to 1, and an initial snapshot at operation 0 of the empty sync unit is created. This ensures that there is always a baseline snapshot to revert to when incorporating new operations.

```C
struct SnapshotKey {
    uint8_t operationId[40]; // the operation timestamp corresponding to this snapshot
};

struct SnapshotValue {
    uint64_t rootBlockOffset; // the root block offset of the file system root block
};
```

When a new operation is created locally, it is appended to the operation list and applied to the current state. This is possible, since by definition the new operation comes after all other known operations. Operations retrieved from other nodes are only merged periodically, as this requires reverting to an earlier state and applying all later operations again:

1. Determine the earliest operation which is ready to be merged.
2. If the current state contains a later operation, remove all snapshots at or after the operation determined, and revert to the latest remaining one. Otherwise, continue with the current state.
3. Apply all following operations in order. Ready operations lose their receive state, those which are not complete are skipped.

Applying an operation has to be deterministic. Malformed operations are ignored by all nodes. As they remain in the list, they must not cause an error: this would block the node again after each restart.

#### Participants of a Unit

The participants are part of the state of each unit, together with the state defined by the subclass. They are identified by their `ParticipantId`, and changed by the following operations, which are common to all units. The operation message of each unit reserves field 1 for them, see `UnitOperationProto`.

- `PARTICIPANT_ADD`: adds an active participant with the name of its node, which is the host name, and its first user. The first operation of a unit adds the participant creating it. All others are added by an active one when they join, see [Joining](#joining).
- `PARTICIPANT_LEAVE`: the last operation of a participant, see [Leaving](#leaving).
- `PARTICIPANT_REMOVE`: removes another participant, see [Removing Lost Nodes](#removing-lost-nodes).
- `PARTICIPANT_USER_ADD`, `PARTICIPANT_USER_REMOVE`: change the users of a participant, see [Users of a Participant](#users-of-a-participant).
- `PARTICIPANT_RENAME`: changes the name of any participant, also of a lost one. The latest change wins. Initially, two nodes on the same computer have the same name.
- `ACKNOWLEDGE`: contains the clocks up to which the author has received the operations of the other participants, and when it was authored. Only the clocks which changed since the last acknowledgment are included.

Operations of authors which are neither active nor being removed are ignored when they are applied. This is the same on all nodes, as the `PARTICIPANT_ADD` always has an earlier timestamp than the other operations of the participant.

For each participant, the state contains its status (active, removing, removed or left), its name, its users, the clock of its last operation, and the time of its last acknowledgment. In addition, it contains the clock of its last operation which is not an acknowledgment. If this is higher than the clock acknowledged for a participant by the local one, an acknowledgment has to be authored. This also works after a restart. The acknowledged clocks are stored for each pair of participants. This is implemented by `ParticipantStore`.

Operations are acknowledged one minute after they have been merged, so many changes cause a single acknowledgment. `LogMaintenanceAppCtrl` decides when this happens. It also starts the [Log Truncation](#log-truncation).

#### Users of a Participant

A node takes part in a unit on behalf of one or more of its users. In the unit of a user, this is always the owner. In a shared folder, there can be several, for example if two members use the same computer. A node is still a single participant per unit. The users of each participant are part of the state:

- An operation only has an effect if its user is one of the users of the author, and may still access the unit. There is one exception: `PARTICIPANT_USER_ADD` is signed by the user to be added.
- A node which joins proves which users it hosts. The responding node chooses one of them who may access the unit as the first user.
- Nodes can be renamed and removed by their own users, and by the managers of a folder.
- If a user loses the access to the unit, the user is removed from all participants. Those without any other user are removed as well, by the operation of the user removal instead of a `PARTICIPANT_REMOVE`.

#### Snapshots

A snapshot is created after every 100 operations applied, also while merging. Older ones are removed, such that the distance between snapshots grows with their age: a snapshot is not needed if the distance between its neighbors is at most half of the age of the newer one, both measured in clock values. Thus the number of snapshots only grows logarithmically, and reverting to an operation replays at most about half as many additional operations as there are after it. The oldest snapshot is always kept.

**Base snapshot.** This is the oldest snapshot. Initially, it is the empty one. Once all operations up to a later snapshot are stable, thus no earlier operation can arrive anymore, the later one becomes the base and those before it are removed. It is never necessary to revert further back.

- The operations up to the minimum of the `ReceivedClocks` of all active nodes and those being removed are stable. The local node is not considered, since its next operation is later than all known ones. This is determined after merging, as an operation which is not merged yet could add a node.
- If all operations of the current state are stable, a snapshot of it is created first. Otherwise, the base of a unit which is rarely changed would remain far behind.
- A snapshot is also created before each acknowledgment is applied. Once all nodes have acknowledged the last change, the base snapshot can advance to it. Otherwise it could remain far behind with three or more nodes: the last acknowledgment never becomes stable, as acknowledgments are not acknowledged themselves.
- When a node is added which has not authored anything yet, no further operations are stable until its first acknowledgment. The base snapshot remains valid: a node can only advance beyond the `PARTICIPANT_ADD` after having received it, and the new node only authors later operations.
- An operation which is not after the base snapshot is rejected. A node which adheres to the protocol never sends one. If such an operation has been retrieved partially, it is removed.

A snapshot shares its blocks with the current state. The current state in memory is not reference counted, which is a problem if it is the same as a snapshot: the roots of the trees seem to have a single owner, so the next modification would change the snapshot or take over its blocks (see [RefModes](data-storage.md#reference-count-tree-and-refmodes)). Therefore, whenever a snapshot is created or reverted to, an additional block referencing the current state is written. It is freed when the unit is saved.

### Operation Retrieval

The goal of each node is to retrieve all operations of all other nodes. Operations are always retrieved in-order per peer node (ordered by the distributed clock), without gaps. Thus to keep track of the progress, a node simply has to keep track of the maximum operation retrieved per node. (Stored in the `ReceivedClocks`)

To request operations from a peer, a node sends a list of participant ids / clock pairs, one for each author. The peer responds with all later operations of each author which are stored on the peer, see [Sync Protocol](#sync-protocol).

Retrieved data is written directly to the `OperationList`, so it does not have to be moved when the operation is merged. Until then, the operation has an entry in the `OperationReceiveStates`, mapping its timestamp to one of these states:

- **receiving**: contains the part number and the offset within the part up to which the operation has been retrieved.
- **ready**: the operation is complete and its signature has been verified, but it has not been merged yet.

A transfer can be interrupted at any position in any part of an operation. The remaining data is requested from the same or another peer, starting at the position in the receive state. No further operations of a node are retrieved until its incomplete operation has been retrieved completely.

Once an operation is complete, its signature is verified. If it is valid, the operation becomes ready and the maximum retrieved clock value in the `ReceivedClocks` and the clock of the sync unit are updated. Otherwise, the operation is removed and retrieved again.

### Sync Protocol

The protocol `/p2p-sync/unit-sync/1.0.0` retrieves the operations a node is missing. One stream is used per transfer. The messages are protobuf messages, each preceded by its length (4 bytes, big endian).

```mermaid
sequenceDiagram
    participant A as Requesting node
    participant B as Responding node
    A->>B: challenge to prove the user
    B->>A: proof
    A->>B: SyncRequestProto: unit, progress per author
    B->>A: challenge to prove the user
    A->>B: proof
    B->>A: SyncStartProto: clocks
    loop missing operations
        B->>A: OperationChunkProto
    end
    B->>A: SyncEndProto
```

1. **Proofs.** Both nodes prove that they host a user who may access the unit, see [User Proofs](#user-proofs). The operations contain private messages and contacts, so nothing is sent to a node which did not prove it. A proof made earlier on the same connection is sufficient. If the requesting node did not host the user when it was challenged before, it is always challenged again, as the user could have been imported since.
2. **Request.** It contains the id of the unit, and the progress for each author: the value from the `ReceivedClocks`, and the position within the following operation if it is incomplete. There is at most one per author, as the operations of an author are retrieved in order.
3. **Start.** The responding node answers with its own `ReceivedClocks`, or with a reason for rejection. Both nodes also send their `ParticipantId` and the removals they know, see [Removing Lost Nodes](#removing-lost-nodes).
4. **Operations.** They are sent in the order of their timestamps, all parts in chunks of up to 64 KiB. Only complete, verified operations are sent, whether they are merged or not. Thus a node also forwards the operations of others.
5. **End.** It allows distinguishing a complete transfer from an interrupted one.

#### Avoiding Gaps

Each node always has the operations of an author without gaps, up to the clock value in its `ReceivedClocks`. This has to be preserved by each transfer, even if it is interrupted. A gap would never be closed, as only operations after that clock value are requested. The requesting node cannot detect it either: the clock values of an author are not consecutive, since the clock also advances when operations of other authors are received.

Sending the operations in the order of their timestamps is not sufficient, because the responding node can retrieve operations from a third node while sending. These are newer than the ones it already has of the same author, but not necessarily newer than those of other authors. They can therefore be inserted before the position reached in the log.

For example, node B sends its operations to node A. The operations are shown as author:clock.

| Step                                                                        | Log of B                                          | Sent to A                          |
| --------------------------------------------------------------------------- | ------------------------------------------------- | ---------------------------------- |
| B starts sending                                                            | `C:30` `D:45` `D:50` `D:55`                       |                                    |
| B has sent the operations up to `D:50`                                      | `C:30` `D:45` `D:50` `D:55`                       | `C:30` `D:45` `D:50`               |
| B retrieves two operations of C, who authored `C:40` without knowing `D:45` | `C:30` **`C:40`** `D:45` `D:50` `D:55` **`C:60`** | `C:30` `D:45` `D:50`               |
| B continues after `D:50`                                                    |                                                   | `C:30` `D:45` `D:50` `D:55` `C:60` |

A would receive `C:60` without `C:40`, and set its clock value for C to 60. It would never request `C:40`.

Therefore, the responding node reads its `ReceivedClocks` once at the start, and only sends operations up to these values. In the example, they are 30 for C and 55 for D, so neither `C:40` nor `C:60` is sent. A still has the value 30 for C afterwards, and retrieves both with the next request. All operations up to the values of the start were in the log from the beginning, so none of them can be inserted later.

The values are also sent to the requesting node in the `SyncStartProto`. It rejects operations after them, and reports an error if any of the announced operations is missing at the end.

Sending the operations of one author after the other would avoid the problem as well. However, this requires an additional index, and an interrupted transfer could leave operations without those they build upon, such as the change of a contact without its creation. When ordered by timestamp, these always come first.

#### Incomplete and Invalid Operations

If the position of an incomplete operation does not exist on the responding node, the data received so far cannot be valid. The operation is sent from the beginning.

The requesting node verifies the signature as soon as the operation object is complete. Data parts are only accepted afterwards. Their hashes are calculated while the data arrives, and compared at the end of each part (`DataPartsVerifier`). After an interruption, the data of the current part which has been received before is read once to continue. The node lock is not held while hashing.

Up to 1 MiB is written per transaction, so a larger operation is written in several steps. While it is busy, the requesting node sends a `SyncKeepAliveProto` every five seconds, as either node aborts a transfer after 30 seconds without progress.

If an operation is not valid, or the response does not conform to the protocol, the transfer ends. The valid operations received before are kept. A unit only receives operations from one node at a time.

The classes involved are `SyncProtocol`, `SyncService` for the requesting node, and `SyncResponseService` for the responding node.

### Scheduling

A node retrieves operations from one peer at a time, and cycles through all known peers. For each peer, it retrieves and merges the operations of all units which can be accessed by a user the peer hosts, see `OperationBasedSyncUnit.supplyingUsers`. The units of users come first. As all operations come from a single peer in the order of their timestamps, an operation always arrives after those it builds upon. Changes also spread through third nodes.

There is a pause of one minute between two cycles. The cycle ensures that nothing is missed. To achieve quick updates, a peer is used next, without waiting for the cycle to continue, if

- it was discovered, or connected to this node
- it sent a notification that it has operations which are missing on this node

These peers and those of the cycle take turns, so a peer with many changes does not prevent using the others.

The transfer of a unit other than that of a user can take long, as it can contain large files. It is interrupted if a peer notifies the node about changes of a user, and after a minute, so the other peers are used too. The data received so far is kept, and the peer is used again afterwards.

#### Change Notifications

After a local change, and after merging operations of another node, a node notifies all connected peers which prove that they host a user who may access the unit. Nodes which are just being removed are notified too, so they find out soon. It uses the protocol `/p2p-sync/unit-changed/1.0.0`: the `UnitChangedProto` contains the id of the unit and the `ReceivedClocks`, the response is empty.

- Changes are combined for half a second. There is at most one notification per peer in progress.
- Notifications are independent of the cycle, so neither a running transfer nor a slow peer delays them.
- The receiving node compares the clocks with its own. If it is not missing anything, it does nothing. Thus the notifications end once all nodes are up to date.
- A notification is only a hint. It contains no operations, and both nodes prove that they host the user when retrieving. If it is lost, the operations are retrieved in the next cycle.

#### Failures

A peer is skipped for some time if it cannot be reached, a transfer fails, or it sends invalid data. The delay is one minute after the first failure, and is doubled each time up to one hour. Discovering the peer again, a connection opened by it, or a notification ends the delay early, except after invalid data.

#### Merging

The operations are merged after each transfer, also if it was interrupted, and regularly during long ones: after ten seconds, or five times the duration of the last merge if this is longer, as each merge can apply many later operations again. At most about 200 operations are applied per transaction, so the application can be used in between. If the unit has to be reverted, the state before remains visible until all operations have been applied again. The progress is kept in a snapshot, see `OperationMerger`. If the application is closed meanwhile, the operations are still marked as ready, and merging starts again. Merged messages which have not been delivered yet are delivered by any node hosting the sender.

`SyncAppCtrl` decides which peer is used next, `SyncNotificationAppCtrl` sends the notifications using the `UnitChangedProtocol`, and `SyncService` retrieves and merges.

### Log Truncation

The operation log is used for two purposes: replaying operations when an earlier one is merged, and supplying other nodes with the operations they are missing. An operation can only be removed when it is not needed for either of them.

**Replaying.** The operations of a node have increasing clock values and are retrieved in order. The stable timestamp is the minimum of the `ReceivedClocks` of all active nodes: no operation before it can arrive anymore. The history up to there is final, so a snapshot can be created for the stable timestamp, and it is never necessary to revert to an earlier state. Ready operations up to that timestamp have to be merged first.

**Supplying other nodes.** The stable timestamp only describes what the local node has received, not what the other nodes have. In the following example, the stable timestamp of node A is 5. If A removed its operations up to 5, B could not retrieve 4 and 5 anymore:

| Node | Maximum operation known to A | Operations of A received by that node |
| ---- | ---------------------------- | ------------------------------------- |
| A    | 5                            |                                       |
| B    | 20                           | up to 3                               |
| C    | 12                           | up to 5                               |

Therefore, each node regularly authors an `ACKNOWLEDGE` operation, which contains the maximum clock value it has received from each node. An operation can be removed once **every active node has acknowledged it**. In the example, A may only remove its operations up to 3.

This also implies that the operation is not after the stable timestamp: receiving an operation advances the clock of a node, so its acknowledgment always has a higher clock value than the acknowledged operation.

In addition, it answers whether a node can still author operations without knowing a given operation `X`. As the operations of a node are retrieved in order, its acknowledgment of `X` arrives after everything it authored before. Once all active nodes have acknowledged `X` and the retrieved operations are merged, all operations authored without knowing `X` are part of the state. This is used to remove data which concurrent operations might refer to, see [Drafts](messages.md#drafts).

- A node only authors an acknowledgment if it received operations other than acknowledgments since the last one. Otherwise, the nodes would acknowledge each other's acknowledgments forever.
- Acknowledgments also advance the stable timestamp if a node does not author any other operations.
- A node which is offline blocks the truncation until it returns or [is removed](#removing-lost-nodes).
- A joining node has to be added to the active nodes before it receives the snapshot, so no operations it needs are removed.

For the acknowledgments see [Participants of a Unit](#participants-of-a-unit).

**Removing operations.** One minute after a change, together with the acknowledgments, each node removes the operations which are not after the [base snapshot](#snapshots) and have been acknowledged by all active nodes and those being removed, except by their author and the node itself. This is done in steps of 200 operations, so the node is not blocked for long. The content of a deleted message is freed with the operation which added it. If there is only a single node, all operations are removed.

The space is not freed at the same time on all nodes. The base snapshot of a node which has acknowledged last is the one before its own acknowledgment, as the others do not acknowledge this one. If the acknowledgment causes data to be removed from the state, such as the files of a deleted draft, the snapshot still references the data until another node has authored something.

**Missing operations.** For each author, a node stores the clock of the last operation removed (`TruncatedClocks`). After joining, these are the clocks of the last operations contained in the snapshot, as the node never had the operations contained in it. If a node requests operations which are not available anymore, the request is rejected with `SYNC_TRUNCATED`. Sending only the later ones would leave a gap.

- An active node can retrieve the operations from another node: at least their author still has them, as the requesting node has not acknowledged them.
- A node which has just joined never misses a removed operation, see [Join Protocol](#join-protocol). But it does not have the operations contained in its snapshot, and rejects requests for them.

**While sending.** Truncation does not have to wait until operations have been sent. The node lock is released in between, but the operations sent are those missing on the other node, which has therefore not acknowledged them.

## Known Limitations

- If a manager removes a user before knowing all nodes of the shared folder, the removal can be completed without the missing ones. If one of these has removed the manager before, the excluded node has already dropped its history and remains excluded. It joins again after the user has been removed and invited again.
- If two nodes of a user receive the same message before synchronizing, each issues a receipt with its own receive time. The earlier operation determines the time shown.
- Everybody who has the user key can author any operation, also in the name of another node. This cannot be prevented by synchronization.
- A user who has been removed from a shared folder can author operations with an earlier timestamp than the removal, using a modified application. They are accepted until all nodes have confirmed the removal.
- A slow peer delays retrieving from the others: a peer which cannot be reached for up to 10 seconds, one which stopped responding for up to 30 seconds, and a large transfer until it is complete.
- If an author is new to a node, or authors an operation after a long time, the responding node examines a large part of the log to find the operations. Only the timestamps are read.
- If all other nodes hosting a user are lost, joining never completes.
- A node which has been added but never completes joining blocks truncation until it is removed.
- If two groups of nodes have completely removed each other, one of them has to join the other. The changes made on its side since then are lost. The same applies to a node which has removed all others by mistake.
- If a removed node returns, the changes to the data of a user no other node has received are lost without asking. This includes messages it has received: the sender already has the receipt, and does not send them again.
- A node which joins again after it was removed gets the host name as its name again.
- Changes of a lost node which only another lost node has received are lost.
- Restoring an old copy of `node.db` can lead to duplicate timestamps, as the node has forgotten its latest operations. After truncation, it can also be missing operations which no other node has anymore.
