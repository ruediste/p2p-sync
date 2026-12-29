# Remaining Work

## Active Nodes and Log Truncation

**Goal:** operations are removed from the log once no node needs them anymore, so the content of deleted messages and drafts is freed. A new node joins using a snapshot instead of the whole log. Nodes which are not used anymore can be removed, so they do not block this forever.

**Not included:** removing inactive nodes automatically, participation list, shared folders, relays.

### Concepts

- **Active node:** a node which can author operations, and which has to receive all operations of the others. It is identified by its `AuthorId`, not by its `NodeId`, since it gets a new one each time it joins.
- **Acknowledgment:** an operation containing the received clock of each author. An operation is _acknowledged by a node_ if one of its acknowledgments covers it, or if the node is the author.
- **Stable timestamp:** no operation before it can arrive anymore. It is the minimum of the received clocks of all active nodes.
- **Base snapshot:** the oldest snapshot. It is at or before the stable timestamp, so it is never necessary to revert further back.

### Decisions

1. **The active nodes are part of the replicated state, and are changed by operations.** This replaces the versioned node sets in [Active Nodes](doc/core-concepts.md#active-nodes), which would need their own transfer and conflict resolution. As operations are applied in the same order everywhere, all nodes arrive at the same set.
2. **The node supplying the snapshot adds the joining node.** It records `NODE_ADD` before sending the snapshot. No confirmation by the other nodes is necessary:
   - _Nothing the new node needs is removed._ An operation missing in the snapshot was not known to the supplying node at that time. It can only acknowledge the operation after the `NODE_ADD`. As its operations are retrieved in order, everybody who knows this acknowledgment also knows the new node, and waits for its acknowledgment too.
   - _The stable timestamp remains correct._ It can only pass the `NODE_ADD` on nodes which have received it. The new node only authors later operations.
3. **Leaving does not need several phases.** A node which leaves records `NODE_LEAVE` as its last operation. Everybody who receives it has all operations of that node.
4. **A lost node is removed by another one** using `NODE_REMOVE`. Whoever knows the removal does not exchange anything with the removed node anymore, and confirms it with the next acknowledgment. Once all active nodes have confirmed, no further operations of it can arrive. See [Removing Lost Nodes](doc/core-concepts.md#removing-lost-nodes). The nodes do not have to agree on the last operation, as originally planned: operations are transferred in the order of their timestamps, so whoever has the confirmation of a node also has the operations it received before.
5. **Joining always uses a snapshot.** Joining by downloading the whole log is removed. The new node receives the base snapshot, and then all later operations using the existing sync protocol. It cannot use the current state of the other node, as operations which are earlier than this state could still arrive.
6. **The snapshot is transferred as entries, not as storage blocks.** The entries can be validated, and do not depend on the block layout. The short author ids are transferred too, as the keys contain them; the new node takes them over, since its own mapping is still empty. Drawback: content which is contained both in the snapshot and in an operation is transferred twice.
7. **A removed node which returns joins again**, and authors its operations nobody has received once more using its new `AuthorId`. Thus no changes are lost.
8. **Only the user decides that a node is lost**, on the Users page. A node which was just not used for a long time is therefore never removed by mistake.
9. **A node which is switched off blocks truncation without limit.** The user is shown which node this is, and can remove it.

### Step 1: Active Nodes and Acknowledgments

- [x] Allow operations handled by `OperationBasedSyncUnit` itself in addition to those of the subclass, and add a part of the state common to all units. It contains for each author: status (active, removed, left), last acknowledgment of each other author, clock of the last operation applied, node name, time of the last acknowledgment.
- [x] `NODE_ADD`: recorded by the node creating the unit as its first operation. Until step 3, a joining node adds itself.
- [x] `ACKNOWLEDGE`: only contains the clocks which changed since the last one. Recorded if operations other than acknowledgments have been received, after a delay such that many changes cause a single one. A controller in `sync` decides when.
- [x] Ignore operations of authors which are not active when applying them. This is deterministic, as `NODE_ADD` is always earlier.
- [x] Tests: acknowledgments end once all nodes are up to date; the state is the same for any order of arrival.

### Step 2: Base Snapshot

- [x] Calculate the stable timestamp after merging. Operations which are ready but not merged can contain a `NODE_ADD`.
- [x] Use the latest snapshot at or before the stable timestamp as base, and remove the earlier ones. If all applied operations are stable, create a snapshot of the current state first. Otherwise, up to 100 operations would remain in the log of a unit which is rarely changed.
- [x] The code assumes that the snapshot `INITIAL_SNAPSHOT` always exists, for example `lastApplied()`. Use the base snapshot instead.
- [x] Reject received operations which are not after the base snapshot. They must neither block the node nor be merged.
- [x] Tests: compare the state with a node which keeps everything, using random operations, delays and merges in steps.
- [x] Added to this step: the responding node records `NODE_ADD` for a joining one before sending the operations. If the joining node added itself afterwards, this would be before the base snapshot of nodes which have advanced in the meantime.

### Step 3: Joining Using a Snapshot

- [x] New protocol `/p2p-sync/unit-join/1.0.0`: both nodes prove that they host the user. The request contains the new `AuthorId` and the node name. The other node records `NODE_ADD` and sends the base snapshot, the short author ids, and the clock of the last operation of each author contained in the snapshot.
- [x] The new node uses these clocks as its received clocks, and retrieves the later operations. Its unit becomes available as before, once a transfer is complete and merged. It must have received its own `NODE_ADD`.
- [x] The base snapshot must not be replaced while it is being sent.
- [x] Continue an interrupted transfer if the other node still has the same base snapshot, otherwise start again. This matters for large attachments.
- [x] Validate the entries before storing them. A malformed snapshot must not block the node.
- [x] Added to this step: if the supplying node is lost after the snapshot, another one can be used. Changed in step 4: the user decides about it, and joining starts again.
- [x] Tests: join while others make changes; join a second node through the first one; supplying node lost after the snapshot; interruption and restart on both sides; storage check afterwards.

### Step 4: Truncation

- [x] Remove operations which are not after the base snapshot and are acknowledged by all active nodes, in limited steps per transaction. Remember the clock of the last operation removed for each author.
- [x] `SyncResponseService`: if the requesting node is missing operations which are not available anymore, reject the request with `SYNC_TRUNCATED`. Another node has the operations: a node which joined recently never had those contained in its snapshot.
- [x] A joining node only uses the node which has added it, so it is not missing any removed operations afterwards. If this node is lost, the user can switch to another one.
- [x] Tests: the space of a deleted attachment is freed on all nodes; an offline node blocks truncation and receives everything when it returns.
- [x] The base snapshot advances after merging, and with each snapshot created by a local operation. If a unit has only a single node, up to 100 operations therefore remain in the log. Create a snapshot regularly in this case.

### Step 5: Leaving and Removing Nodes

- [x] Removing a user from a node records `NODE_LEAVE`, and waits until another node has received it before removing the data. If no other node can be reached, ask the user whether to continue: the node then has to be removed by another one.
- [x] `NODE_REMOVE` with confirmations, see decision 4.
- [x] `SyncResponseService` rejects requests of nodes which are not active anymore with `SYNC_NODE_REMOVED`.
- [x] A node which finds out that it was removed joins again with a new `AuthorId`, and authors its operations nobody has received once more, see decision 7. They have to be kept until this is done, also if the application is closed.
- [x] Added to this step: nodes which cannot reach each other can remove one another. They exchange the removals to determine who joins again.
- [x] Tests: the removed node has sent different operations to two others; two nodes remove each other; a second node is lost during the removal; a node is added during the removal; a removed node returns with new changes; random changes, removals and restarts.

### Step 6: Content of Removed Attachments

- [x] Remove hidden attachments of [drafts](doc/messages.md#drafts) once all active nodes have acknowledged the operation which removed them. Has to happen when applying an acknowledgment, so it is the same on all nodes. Requires storing the timestamp of the removal.
- [x] Test: a draft is sent on one node while its attachment is removed on another one, before and after the acknowledgments.

### Step 7: User Interface and Documentation

- [x] Users page: list the nodes of each user with their name and last activity, and allow removing a node. Tell which node blocks truncation.
- [x] `NODE_RENAME`: contains the `AuthorId` and the new name, the latest one wins. Any active node can rename any other one, also a lost one before removing it. Add renaming to the node list. Initially, the name is the host name, so two nodes on the same computer cannot be distinguished.
- [x] Tests: concurrent renames result in the same name on all nodes; a name which is too long is rejected when entered, and ignored when received.
- [x] Replace the sections about active nodes, joining, leaving and truncation in `core-concepts.md`. Remove the unused classes `ActiveNodeSet` and `ActiveNodeController`, also from `design-blueprint.md`.
- [x] Manual test with two application windows: join, delete a large attachment, and check that the space is reused.

### Known Limitations

- If two nodes of a user receive the same message before synchronizing, each issues a receipt with its own receive time. The earlier operation determines the time shown.
- Everybody who has the user key can author any operation, also in the name of another node. This cannot be prevented by synchronization.
- A slow peer delays retrieving from the others: a peer which cannot be reached for up to 10 seconds, one which stopped responding for up to 30 seconds, and a large transfer until it is complete.
- If an author is new to a node, or authors an operation after a long time, the responding node examines a large part of the log to find the operations. Only the timestamps are read.
- If all other nodes hosting a user are lost, joining never completes.
- A node which has been added but never completes joining blocks truncation until it is removed.
- If two groups of nodes have completely removed each other, one of them has to join the other. It has not kept the operations removed from its logs since, so these changes are lost. The same applies to a node which has removed all others by mistake.
- If a removed node returns and has sent a draft with a file which the others have removed meanwhile, the message is lost.
- A node which joins again after it was removed gets the host name as its name again.
- Changes of a lost node which only another lost node has received are lost.
- Restoring an old copy of `node.db` can lead to duplicate timestamps, as the node has forgotten its latest operations. After truncation, it can also be missing operations which no other node has anymore.

## Afterwards

1. **Participation list and shared folders**, using the same protocol and merge.
2. **Retrieving from several peers concurrently**, if cycling through them turns out to be too slow. Has to preserve that operations arrive without gaps, and consider that they can arrive before those they build upon.
3. split `sync.proto`
