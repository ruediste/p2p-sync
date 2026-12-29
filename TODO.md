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

Done, see [Sync Protocol](doc/core-concepts.md#sync-protocol). `NodeNetwork.sync.retrieve` retrieves the missing operations of a user from a connected node. It neither merges them, nor is it called yet. The tests are in `SyncServiceTest`.

### Step 3: Scheduling

A node retrieves operations from one peer at a time, and cycles through all known peers. This is simple, and changes also spread through third nodes. As all operations come from a single peer in the order of their timestamps, an operation always arrives after those it builds upon.

- [ ] `SyncAppCtrl`: a single background thread per node, similar to `MessageDeliveryAppCtrl`. For each peer, it calls `SyncService.retrieve` for all users hosted by both nodes, one after the other. Ask for the proofs of all users at once.
- [ ] After a cycle, wait for about a minute. Start the next one early when a peer is discovered or connects. The cycle ensures that nothing is missed; quick updates are achieved by the notifications.
- [ ] **Notify the other nodes of changes**, so they retrieve them at once. New protocol `/p2p-sync/unit-changed/1.0.0`, using `RequestProtocol`: contains the id of the unit and the highest clock per author, the response is empty.
  - Sent about half a second after a local operation, so several changes are combined, and after operations have been received from another node, so changes spread through nodes without a direct connection.
  - Sent to all peers which have proven that they host the user, at the same time and independent of the cycle. Thus neither a slow peer nor a running transfer delays it. At most one notification per peer is in progress; changes in the meantime lead to another one afterwards.
  - The receiving node compares the clocks with its own. If it is missing something, the sender is the next peer it retrieves from, before continuing the cycle. Otherwise it does nothing, so nodes do not notify each other forever.
  - It is only a hint: no operations are contained, and both nodes prove that they host the user when retrieving. A lost notification only causes a delay until the next cycle. Ignore notifications for unknown users, and from peers which are being skipped after a result `INVALID`.
- [ ] Skip a peer for some time if it cannot be reached or a transfer fails, with increasing delay, and also if the result is `INVALID`. Discovering the peer again or receiving a notification from it ends the delay, except after `INVALID`.
- [ ] Merge after retrieving from a peer, and regularly during long transfers. This also applies if the transfer was interrupted.
- [ ] Trigger `Node.changed` after merging, and wake the message delivery: the merged operations can contain messages to be sent.
- [ ] Start and stop the controller in `NodeNetwork`. Stopping has to end a running transfer. Handle users being removed during a transfer.
- [ ] Reduce how long the node lock is held when merging an operation from far back. Measured with a log of 10'000 small contacts: 1.2 s if all have to be replayed, 0.16 s for 1'000, 0.02 s for 10.

Tests:

- Changes propagate in both directions without waiting for the next cycle, and through a third node if there is no direct connection.
- A change arrives quickly at one node while the changed node is retrieving from another, slow one.
- Several changes made shortly after each other lead to few notifications, and all of them arrive. If a notification is lost, the next cycle retrieves the change.
- Nodes which are up to date stop sending notifications, and only exchange the requests of the cycle.
- A peer which cannot be reached or sends invalid data does not prevent retrieving from the others.
- An operation inserted before the position reached by a responding node does not lead to a gap, see [Avoiding Gaps](doc/core-concepts.md#avoiding-gaps).
- One integration test uses mDNS, like `MessageDeliveryIT`.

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
- A slow peer delays retrieving from the others: a peer which stopped responding for up to 30 seconds, and a large transfer until it is complete.
- If an author is new to a node, or authors an operation after a long time, the responding node examines a large part of the log to find the operations. Only the timestamps are read.
- If all other nodes hosting a user are lost, joining never completes.
- Restoring an old copy of `node.db` can lead to duplicate timestamps, as the node has forgotten its latest operations.

### Afterwards

1. **Active nodes and truncation:** `ACKNOWLEDGE` operations, stable timestamp, snapshot transfer for joining, removing the content of deleted drafts, leaving. Consider adding nodes by an ordinary operation instead of exchanging versioned sets. As the operations of a node are retrieved in order, everybody would know the new node before the stable timestamp passes its first operation.
2. **Participation list and shared folders**, using the same protocol and merge.
3. **Retrieving from several peers concurrently**, if cycling through them turns out to be too slow. Has to preserve that operations arrive without gaps, and consider that they can arrive before those they build upon.
4. **Use the `Proto` suffix for all protobuf messages**, as for those of the sync protocol. Still to be renamed in `sync.proto`: `UserProofRequest`, `UserProofResponse`, `MessageOffer`, `MessageChunk`, `DeliveryResponse`, `MessagePosition`, `DeliveryRejection` and `ContactProtoUpdate` (to `ContactUpdateProto`).
