# Remaining Work

## Sync Between Nodes

**Goal:** the nodes hosting the same user exchange the operations of the USER sync unit over direct connections, and converge to the same contacts, drafts and messages. A user imported on a second node becomes usable there.

**Not included:** log truncation, acknowledgments, active node set, snapshot transfer, participation list, shared folders, relays. See [Afterwards](#afterwards).

### Decisions

1. **Join by downloading the whole log, without a snapshot.** As nothing is truncated yet, every node has all operations. An importing node starts with an empty unit and retrieves everything, using the same protocol as for normal synchronization. The snapshot transfer described in [Joining](doc/core-concepts.md#joining) is only needed once logs are truncated. Drawback: the content of deleted messages is transferred too.
2. **No active node set yet.** It is only needed for truncation. Until then, the highest clock retrieved per author is sufficient.
3. **A new author id each time a node creates or joins a unit.** Removing a user and importing it again on the same node resets the clock and `guidCounter`, but not the `NodeId`. The node could then create a timestamp or guid which already exists on another node with different content, and the nodes would never converge. Therefore, a random 32 byte id, stored in the unit, is used instead of the `NodeId` in timestamps and guids.

### Step 1: Merge Received Operations

Done, see [Operation Storage](doc/core-concepts.md#operation-storage-and-synchronization). `OperationBasedSyncUnit` contains `receivedClock`, `receive`, `completeReceive` and `merge`, `MergeTest` the tests.

### Step 2: Sync Protocol

New protocol `/p2p-sync/unit-sync/1.0.0`. The requesting node pulls the operations it is missing, one stream per round:

1. **Request:** id of the unit, highest clock per author, and the position within incomplete operations.
2. **Response:** a rejection (`NOT_HOSTED`, `UNIT_UNAVAILABLE`), or the highest clock per author of the responding node, followed by the operations.
3. **Operations:** ordered by timestamp, thus in order and without gaps for each author. All parts, including part 0, are sent in chunks of up to 64 KiB with timestamp, part number, offset, and whether it is the last chunk of the part and of the operation.

- [ ] Add the messages to `sync.proto`. Remove the unused `SignedOperationTransferProto`.
- [ ] `SyncProtocol`: the exchange only. Share the watchdog and the chunking with `MessageProtocol`.
- [ ] `SyncService`, responding: read the log in pages, starting at the first operation the requester is missing. Authors for which nothing is missing must not affect the start, otherwise a node which has been offline for long causes a scan of the whole log each time. Only send complete, verified operations, whether merged or not.
- [ ] `SyncService`, requesting: write up to 1 MiB per transaction, as for messages. Calculate the content hash without holding the node lock; `OperationList.completeReceive` currently reads all parts while holding it.
- [ ] Discard an invalid operation, end the round, and wait before using this peer again.
- [ ] **Both sides prove that they host the user before anything is exchanged.** The responding node has to challenge the requester, as the operations contain private messages and contacts. This requires access to the `Connection` when handling an incoming stream; currently there is only `RemotePeer`.
- [ ] When a node requests a unit, the responding node must challenge it again, even if it remembers that the node does not host the user (`UserProofProtocol` keeps this for five minutes): call `forgetNotHosted` for the requester before `hostedUsers`. Otherwise, a node which just imported the user can be rejected: the responding node might have asked it shortly before the import. A remembered positive proof can still be used.

Tests:

- Operations of all kinds arrive, including attachments larger than a chunk and empty texts.
- An interrupted transfer continues at the same position, also with a third node.
- A peer which does not host the user gets no data, neither does one reusing a proof of another connection.
- A node is asked for a user it does not host, then imports the user and requests the unit on the same connection: the request is accepted at once.
- Operations with an invalid signature are not merged.
- A node forwards operations of a third node.

### Step 3: Scheduling

- [ ] `SyncAppCtrl`: a background thread, similar to `MessageDeliveryAppCtrl`. A round is started
  - when the network starts, or a peer is discovered or connects
  - about one second after a local operation, so several changes are combined
  - when a retry is due after a failure, with increasing delay
  - every few minutes, in case something was missed
- [ ] The request also tells the responding node what the requester has. If the responding node is missing operations, it starts a round in the other direction. A separate notification is thus not required: a node with new operations simply starts a round. After receiving operations from one peer, start rounds with the others, so changes spread without a direct connection between all nodes.
- [ ] Only one round per unit at a time, so an operation is not received twice.
- [ ] Merge at the end of a round, and regularly during long ones.
- [ ] Trigger `Node.changed` after merging, and wake the message delivery: the merged operations can contain messages to be sent.
- [ ] Start and stop it in `NodeNetwork`. Handle users being removed during a round.
- [ ] Reduce how long the node lock is held when merging an operation from far back. Measured with a log of 10'000 small contacts: 1.2 s if all have to be replayed, 0.16 s for 1'000, 0.02 s for 10.

Tests: changes propagate in both directions, and through a third node. Nodes which are up to date stop exchanging requests. One integration test uses mDNS, like `MessageDeliveryIT`.

### Step 4: Joining

- [ ] Importing a user creates an empty unit marked as _joining_. This is saved, so joining continues after a restart.
- [ ] While joining, the unit is treated as not available: `Node.findUserSyncUnit` returns `null`, and no operations are authored.
- [ ] Remember the highest clocks reported by the first peer. The unit becomes available once these operations have been merged. Merge in batches during joining, each in its own transaction.
- [ ] A peer which is joining itself responds with `UNIT_UNAVAILABLE`.
- [ ] Remove the restriction from `Node.importUserKeyPair`.

Tests: import into an empty node; interrupt and restart while joining; use the unit on both nodes afterwards; remove the user and import it again on the same node.

### Step 5: User Interface and Documentation

- [ ] Users page: show the state per user (joining with progress, last synchronization, number of nodes found, last error) and a "Sync now" button.
- [ ] Contacts and messages page: show that the user is being joined instead of the current text.
- [ ] Check what happens if a merge changes or removes what is being edited: an open draft which was changed or sent on another node, or a contact which was deleted. Entered text must not be lost silently.
- [ ] Update `core-concepts.md` (joining, retrieval, author id, protocol), `contacts.md`, `messages.md`, the relevant comments in the code, and the setup in `doc/tests/README.md`, which describes a UI that does not exist anymore.
- [ ] Execute the manual test [CONFLICT-02](doc/tests/conflict-02-concurrent-contact-field-updates.md), and [FAILURE-01](doc/tests/failure-01-sync-recovery-after-network-interruption.md) with a large attachment.

### Known Limitations

- If two nodes of a user receive the same message before synchronizing, each issues a receipt with its own receive time. The earlier operation determines the time shown.
- Everybody who has the user key can author any operation, also in the name of another node. This cannot be prevented by synchronization.
- If all other nodes hosting a user are lost, joining never completes.
- Restoring an old copy of `node.db` can lead to duplicate timestamps, as the node has forgotten its latest operations.

### Afterwards

1. **Active nodes and truncation:** `ACKNOWLEDGE` operations, stable timestamp, snapshot transfer for joining, removing the content of deleted drafts, leaving. Consider adding nodes by an ordinary operation instead of exchanging versioned sets. As the operations of a node are retrieved in order, everybody would know the new node before the stable timestamp passes its first operation.
2. **Participation list and shared folders**, using the same protocol and merge.
