# Remaining Work

## Sync Between Nodes

**Goal:** the nodes hosting the same user exchange the operations of the USER sync unit over direct connections, and converge to the same contacts, drafts and messages. A user imported on a second node becomes usable there.

**Not included:** log truncation, acknowledgments, active node set, snapshot transfer, participation list, shared folders, relays. See [Afterwards](#afterwards).

### Decisions

1. **Join by downloading the whole log, without a snapshot.** As nothing is truncated yet, every node has all operations. An importing node starts with an empty unit and retrieves everything, using the same protocol as for normal synchronization. The snapshot transfer described in [Joining](doc/core-concepts.md#joining) is only needed once logs are truncated. Drawback: the content of deleted messages is transferred too.
2. **No active node set yet.** It is only needed for truncation. Until then, the highest clock retrieved per author is sufficient.
3. **A new author id each time a node creates or joins a unit.** Removing a user and importing it again on the same node resets the clock and `guidCounter`, but not the `NodeId`. The node could then create a timestamp or guid which already exists on another node with different content, and the nodes would never converge. Therefore, a random 32 byte id, stored in the unit, is used instead of the `NodeId` in timestamps and guids.

### Step 1: Merge Received Operations

Done, see [Operation Storage](doc/core-concepts.md#operation-storage-and-synchronization). `OperationBasedSyncUnit` contains `receivedClock`, `receive` and `completeReceive`, an `OperationMerger` merges the operations. The tests are in `MergeTest`.

### Step 2: Sync Protocol

Done, see [Sync Protocol](doc/core-concepts.md#sync-protocol). `NodeNetwork.sync.retrieve` retrieves the missing operations of a user from a connected node. It does not merge them. The tests are in `SyncServiceTest`.

### Step 3: Scheduling

Done, see [Scheduling](doc/core-concepts.md#scheduling). `SyncAppCtrl` cycles through the peers, `SyncNotificationAppCtrl` notifies them of changes. The tests are in `SyncAppCtrlTest`, merging in steps is tested by `MergeTest`.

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
- A slow peer delays retrieving from the others: a peer which cannot be reached for up to 10 seconds, one which stopped responding for up to 30 seconds, and a large transfer until it is complete.
- If an author is new to a node, or authors an operation after a long time, the responding node examines a large part of the log to find the operations. Only the timestamps are read.
- If all other nodes hosting a user are lost, joining never completes.
- Restoring an old copy of `node.db` can lead to duplicate timestamps, as the node has forgotten its latest operations.

### Afterwards

1. **Active nodes and truncation:** `ACKNOWLEDGE` operations, stable timestamp, snapshot transfer for joining, removing the content of deleted drafts, leaving. Consider adding nodes by an ordinary operation instead of exchanging versioned sets. As the operations of a node are retrieved in order, everybody would know the new node before the stable timestamp passes its first operation.
2. **Participation list and shared folders**, using the same protocol and merge.
3. **Retrieving from several peers concurrently**, if cycling through them turns out to be too slow. Has to preserve that operations arrive without gaps, and consider that they can arrive before those they build upon.
4. **Use the `Proto` suffix for all protobuf messages**, as for those of the sync protocol. Still to be renamed in `sync.proto`: `UserProofRequest`, `UserProofResponse`, `MessageOffer`, `MessageChunk`, `DeliveryResponse`, `MessagePosition`, `DeliveryRejection` and `ContactProtoUpdate` (to `ContactUpdateProto`).
5. After changes by the agent/claude, the code is not formatted the same way as the IDE formats it (on save). Find a way of formatting the code after modifications by the agent.
