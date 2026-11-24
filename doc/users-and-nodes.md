# Users and Nodes

This document describes the relationship between users, SyncUnits, and nodes,
along with the current implementation boundary.

## Identities and Names

A **user** has a cryptographic identity represented by a key pair. Its
`UserId` is `SHA-256(ASCII("p2p-sync:user-id:v1:") || PubKey.bytes())`, using
the canonical serialized libp2p `PublicKey` protobuf. The public key remains
separate key material used to verify signatures. For replication, a User is
also a **SyncUnit**: the replicated unit containing that user's own data.
Identity and replicated data are distinct concepts.

A **SyncUnit** is an independently replicated unit of data, such as a User,
SharedFolder, TodoList, or MessageChannel. A **node** is a running network
participant with its own `NodeId`, derived with the separate
`p2p-sync:node-id:v1:` domain, and local storage. A node may store multiple
users' SyncUnits, and a SyncUnit may be stored on multiple nodes. libp2p's
multihash-based `PeerId` is a transport identifier derived from the node key; it
is not the application's `NodeId`.

A node-local user name is a display and filesystem label, not a network
identity. The same user can have different names on different nodes. Names
must be unique within a node so they can be used as directory names in a
node-level filesystem view.

## Participation and Authorization

Each user maintains a list of SyncUnits they participate in. Participation
changes are signed operations in the User SyncUnit, so the list can be
replicated to the user's other nodes. A node is configured with the users it
synchronizes; it synchronizes every SyncUnit in those users' participation
lists. Thus, unit participation is a user-level choice, while node selection
is made by choosing users.

Operations are authored and signed by users, even when a node relays or stores
them. Before accepting an operation for a SyncUnit, a receiving node verifies
the signature and checks that the author is authorized for that operation under
the unit's membership and permission rules. For example, a shared-folder Editor
may modify contents, while a Viewer may not. The rules for membership changes
and operations arriving out of order must be specified by the SyncUnit
authorization model.

Removing a user's participation removes that SyncUnit's replicated data from
their active local store and records a leave operation in the User SyncUnit.
Remote nodes remove their copy when they next synchronize and learn of the
revocation. This cannot prevent the user from keeping a copy made before
removal.

## User Data and Synchronization

The intended design separates each SyncUnit's replicated operation history
from its materialized view. The User SyncUnit's materialized view is the user's
file tree. For each replicated unit, the design calls for:

- **Main operation history:** the combined history of accepted, authorized
  operations for that SyncUnit.
- **Local operation history:** operations authored on this node that have not
  yet been incorporated into the main history.
- **Incoming staging area:** operations received from other nodes, held until
  they can be validated and reconciled.
- **Materialized view:** the current local view derived from that unit's main
  history. For a User SyncUnit, this is the user's file tree.

Local changes are signed operations ordered by Lamport clock and author identity.
Incoming operations are verified and authorized before reconciliation replays
them in the unit's operation order. A stable snapshot can replace the prefix of
the main log acknowledged by every active node participating in that unit.
`doc/persistence.md` describes the transfer, membership, snapshot, and conflict
rules.

## Node Interface

The intended user-facing interface provides a separate directory for each
configured user, named with that node's local user name. Applications working
in a user's directory see that user's materialized file tree, not the operation
logs or staging data. Other SyncUnit types may provide different interfaces.

A node provides APIs for creating and joining a user, setting a unique local
name, and reading redacted node and synchronization status. Its desktop console
shows those statuses, offers local user management, and places a status menu in
the system tray when the desktop environment supports one. Node storage is not
password-locked; private signing keys are stored in the local DataStorage file
and are not included in status summaries. Portable credential exports are
separately password-protected.

## Current Implementation

The current implementation supports User, SharedFolder, TodoList, and
MessageChannel SyncUnits. Unit metadata, signed membership/content operations,
per-user participation, inboxes, and delivery acknowledgements are persisted
in the node's DataStorage state. Existing mechanisms include:

- [`Node`](../src/main/java/com/github/ruediste/p2psync/node/Node.java) identifies
  users by `UserId` in a node-local map, retaining their public keys for signing
  and verification. `createNewUser()` generates an
  Ed25519 key pair. `join()` looks only for a user hosted by the in-process
  `Node.Network`; the desktop application joins remote users through
  `joinRemote()`, which probes known mDNS/manual peers.
- [`DataUserRoot`](../src/main/java/com/github/ruediste/p2psync/node/DataUserRoot.java)
  is the in-memory facade over a user's status message, root-directory GUID,
  and materialized contact list.
- [`NodeUserHandle`](../src/main/java/com/github/ruediste/p2psync/node/NodeUserHandle.java)
  records signed status and filesystem operations, transfers them in per-origin
  order with resumable truncation, reconciles the main/local/staging histories,
  and creates causally stable snapshots. Participation changes and direct
  messages are signed User SyncUnit operations; direct-message events are kept
  out of stable-log truncation until message history is materialized elsewhere.
- [`SyncUnitRegistry`](../src/main/java/com/github/ruediste/p2psync/node/SyncUnitRegistry.java),
  reached through `Node.syncUnits()`, creates, joins and synchronizes shared units and
  removes revoked local unit copies. [`SyncUnit`](../src/main/java/com/github/ruediste/p2psync/syncunit/SyncUnit.java)
  holds what every unit type shares: the signed log, the membership with its role
  checks, and the transfer of operations. Each type lives in a package of its own and
  offers the typed API that the UI and the FUSE adapter call:
  [`SharedFolderUnit`](../src/main/java/com/github/ruediste/p2psync/syncunit/sharedfolder/SharedFolderUnit.java),
  [`TodoListUnit`](../src/main/java/com/github/ruediste/p2psync/syncunit/todolist/TodoListUnit.java),
  [`MessageChannelUnit`](../src/main/java/com/github/ruediste/p2psync/syncunit/messagechannel/MessageChannelUnit.java)
  and the `syncunit.user` package (user unit, home folder unit, inbox). Signed logs,
  unfinished transfers, the inbox and the todo item indexes are B-trees of the node's
  DataStorage and are never held in memory; `Node` persists the registry metadata.
  Remote unit synchronization uses the existing framed TCP, Noise, and Yamux protocol.
- [`SyncUnitAuthorization`](../src/main/java/com/github/ruediste/p2psync/syncunit/SyncUnitAuthorization.java)
  replays signed membership operations in deterministic Lamport/`NodeId`
  order. Channel Members can view and send; Managers can also manage other
  members and Managers, with a last-Manager safeguard.
- [`SyncUnitContentOperation`](../src/main/java/com/github/ruediste/p2psync/syncunit/SyncUnitContentOperation.java)
  signs and stores shared-file, todo-item, and channel-message content events,
  including attachment bytes.
- [`ContactList`](../src/main/java/com/github/ruediste/p2psync/node/ContactList.java)
  materializes the per-user contact list from signed User SyncUnit operations
  and snapshot state. [`contacts.md`](contacts.md) describes the contact
  model, replication, conflict handling, and UI integration.
- [`BlobStorage`](../src/main/java/com/github/ruediste/p2psync/node/BlobStorage.java)
  stores caller-identified blobs, including the `NodeState` metadata document,
  in a B-tree whose chains of DATA blocks live in the same file as the node
  catalog and user roots. The node's own DataStorage file is not encrypted;
  exported user credentials use password-derived AES-GCM encryption.
- [`NodeFuseFS`](../src/main/java/com/github/ruediste/p2psync/node/NodeFuseFS.java)
  exposes `/<local-user-name>/...` as isolated per-user trees.
  [`DesktopApp`](../src/main/java/com/github/ruediste/p2psync/ui/DesktopApp.java)
  provides the single-window management UI with left-hand navigation, optional
  tray status menu, a chat view, an email-client style mail view, and per-user
  SyncUnit/account panels. Actions use inline forms; file selection and discard
  confirmations use standard dialogs.
- [`UserSyncProtocol`](../src/main/java/com/github/ruediste/p2psync/node/UserSyncProtocol.java)
  carries framed protobuf sync requests over the existing TCP, Noise, and Yamux
  host. The desktop launcher enables mDNS discovery; remote joins can probe known
  peers for the imported user ID or use an explicit peer ID and optional listen
  multiaddress with a password-protected user credential file. The dashboard
  synchronizes with known active peers in the background every four seconds,
  can trigger an immediate round, and reports a combined pending operation count
  (local plus incoming) in both the table and tray menu.

The node's mutable state is protected by a single per-node lock; FUSE requests, sync applies,
and persistence all serialize on it. [`synchronization.md`](synchronization.md) describes the
lock, the guarded state, and the rules for blocking boundaries.

The [`Node.Network`](../src/main/java/com/github/ruediste/p2psync/node/Node.java)
in-process network remains for tests. The desktop console runs the real host and
sync protocol for separate processes; peers must be reachable over the configured
TCP multiaddress, and mDNS discovery is limited to the local network.