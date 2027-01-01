# Relays

This file documents the future relay system. Note: it is not implemented yet.

In today's internet, NAT (Network Address Translation) is commonly used to allow multiple devices on a local network to share a single public IP address. This creates challenges for peer-to-peer communication, as devices behind NAT cannot be directly reached from the outside internet. In practice, most devices are only reachable if they are located in the same local network. Devices with public IPs are rare, especially for consumer devices, which this project is targeting. Relays help by acting as intermediaries, forwarding traffic between peers that cannot connect directly.

To avoid the need for individuals to set up their own relay servers, and to avoid the cost of running dedicated relay infrastructure, this project aims to use existing free services provided by the major cloud providers as relays.

To build a system which is flexible in terms of relay service capabilities, it is important to first formalize the various communication/relay patterns.

## Communication Patterns

We focus on the smallest common denominator: A relay can store blobs (typically files) under a chosen name/id. The available blobs can typically be listed. If this is not possible, index files can be used instead.

A relay can be used by multiple devices with writing access to the relay. Relays can often be read without authentication. (Relays with restricted read access are possible).

The relays introduce significant latency between one device writing data and another device observing the changes (10s of seconds)

A note on terminology: the relay never establishes a connection. Both patterns are store-and-forward, and devices do not have to be online at the same time. Anything that looks like a "connection" is a protocol layered on top of polled blobs, and its round-trip cost is a multiple of the polling interval.

In names below, `deviceId` is the 32-byte application `DeviceId` and `profileId` is
the 32-byte `ProfileId`; neither is a public key or a libp2p `PeerId`. The transport
may use `PeerId` internally, but relay identity and authorization use the
explicit application IDs.

### Pattern: Publication (one-to-many, store-and-forward)

_(also called: broadcast, bulletin board, shared log, publish/poll)_

One relay topic is read by a set of participants. Any participant with write access may append; nobody addresses a specific receiver. Receivers discover new data by listing the topic (or by polling an index blob when listing is unavailable), typically comparing the set of names against what they have already retrieved.

Requirements on the data layout:

- **Names carry meaning.** A blob name encodes topic, writer and a monotonically increasing position, for example `unit/<unitId>/log/<sourceDeviceId>/<clock>`, `profile/<profileId>/membership/<sequence>`, or `request/<originDeviceId>/<requestId>`. Readers can then compute "what is new to me" from the listing alone and never need to read blobs they already have.
- **Append-only by convention.** Overwriting a blob is avoided where possible, because a relay only offers last-writer-wins semantics and gives no ordering or conflict information. A sequence number in the name pushes conflicts into the application, where they can be handled.
- **Ordering is per writer, not global.** Participants see each writer's stream in order but may interleave writers differently. Consumers must merge, exactly as with the operation logs in `persistence.md`.
- **Retention is a protocol concern.** Publication data grows without bound. The common cycle is: publish operations, truncate at the causally stable timestamp. Participating devices publish the log timestamps they have retrieved from other devices periodically, such that the causally stable timestamp can be determined
- **Confidentiality.** Publication channels are often readable without authentication, so payloads are encrypted for the intended audience rather than relying on relay access control.
- **Snapshot Publishing.** For a small metadata payload, governed by a single device, the current state/snapshot can be published as well. Large snapshots may instead be served only by rendezvous, as described in the sync unit sections below.

The characteristic strength of this pattern is that the number of participants does not change the cost: one stream serves everyone, and a late participant only has to read the current snapshot plus the recent log tail. Its characteristic weakness is that there is no per-receiver acknowledgement and no way to direct a reply to one peer; anything interactive degenerates into everyone reading everyone's traffic.

Typical uses: sync unit operation logs, membership and participation announcements, contact requests and accept/reject notices inside a profile unit, and the pointer blobs that tell other devices where a newcomer's mailbox is.

### Pattern: Rendezvous (pairwise, duplex over two mailboxes)

_(also called: mailbox pair, two-way store-and-forward channel, relay-assisted connection setup)_

When two devices want to exchange large amounts of data, such as a snapshot of a shared folder when a device joins, it may not be practical to store the whole snapshot on the relay due to space constraints.

The general form is a pair of mailboxes: each side writes only under its own device prefix and polls the other side's index or immutable entries. This works even when the relay only provides "write blobs under a name" and "read/list blobs", and it is the same mechanism used for all request/response exchanges below, not only for large snapshots. Section [Sync unit specific Relay Patterns](#sync-unit-specific-relay-patterns) defines the concrete request/reply layout and applies it to every sync unit.

## Sync unit specific Relay Patterns

This section specifies the target design. None of it is implemented yet. It
starts from the requirement that two devices must be able to run the complete
synchronization protocol through relays alone: direct TCP connections are an
optimization, never a prerequisite. Consequently every protocol exchange has a
mailbox form, and every sync unit has a publication form.

### Relay-only invariant

- A device may run with no inbound reachability and no outbound TCP. It still
  reads and writes relay blobs.
- Each device executes the same synchronization algorithm as today, but a
  `RemoteSyncRequest`/`RemoteSyncResponse` round trip is carried by a mailbox
  pair instead of a Yamux stream. The logical protocol stays unchanged:
  per-unit clocks, byte budgets, segmented content offsets and resumable partial
  operations keep working as described in `persistence.md`.
- Relays are untrusted transport. Names, writers and ordering are not trusted.
  Every operation is verified against its author's signature and the unit's
  authorization rules before it is applied. A relay can withhold data, but it
  cannot forge or reorder accepted operations.
- All latency figures below are multiples of the poll interval. A "round trip"
  means: origin writes request, target polls, target writes reply, origin polls.

### Names and streams

Identifiers are lowercase hex. Sequence numbers in names are fixed-width
zero-padded (`%016x` for clocks, `%08x` for chunk/sequence numbers) so that a
listing sorts chronologically and a reader can compute "what is new" by name
comparison alone.

| Name                                                       | Writer           | Meaning                                                                                                                          |
| ---------------------------------------------------------- | ---------------- | -------------------------------------------------------------------------------------------------------------------------------- |
| `unit/<unitId>/log/<deviceId>/<clock>`                     | device           | One signed operation (or a chunk manifest for an oversized operation). Append-only.                                              |
| `unit/<unitId>/log/<deviceId>/<clock>/<offset>`            | device           | Payload chunk of an oversized operation.                                                                                         |
| `unit/<unitId>/log/<deviceId>/index`                       | device           | Index of that device's log entries, used when the relay cannot list.                                                             |
| `unit/<unitId>/snapshot/<deviceId>/<clock>`                | device           | Snapshot of the materialized unit state at a causally stable clock. Absent when the unit uses rendezvous-only snapshot transfer. |
| `unit/<unitId>/checkpoint/<deviceId>/<kind>/<clock>`       | device           | Optional large-state checkpoint (contacts, messages), written only when truncation requires it.                                  |
| `unit/<unitId>/active/<deviceId>`                          | device           | Versioned active-device set of the unit.                                                                                         |
| `unit/<unitId>/pointer/<deviceId>`                         | device           | Relay set and mailbox address of one active device.                                                                              |
| `unit/<unitId>/cursor/<deviceId>`                          | device           | Per-source accepted clocks of one device.                                                                                        |
| `profile/<profileId>/device/<deviceId>`                    | device           | Profile-level pointer: relays, mailbox, hosted units, current home unit ID.                                                      |
| `profile/<profileId>/join/<deviceId>`                      | joining device   | Signed join request for bootstrapping a new device of this profile.                                                              |
| `profile/<profileId>/inbox/<senderDeviceId>/<messageId>`   | sender           | Direct-message envelope for the recipient profile.                                                                               |
| `profile/<profileId>/receipt/<senderDeviceId>/<messageId>` | recipient device | Signed delivery receipt, encrypted to the sender profile.                                                                        |
| `request/<originDeviceId>/<requestId>`                     | origin           | One mailbox request.                                                                                                             |
| `request/<originDeviceId>/index`                           | origin           | Outstanding request IDs and their targets.                                                                                       |
| `reply/<responderDeviceId>/<requestId>/manifest`           | responder        | Reply metadata, chunk list, sizes and total length.                                                                              |
| `reply/<responderDeviceId>/<requestId>/<seq>`              | responder        | Reply chunk.                                                                                                                     |
| `ack/<originDeviceId>/<requestId>`                         | origin           | Origin has received and verified the complete reply.                                                                             |
| `content/<unitId>/<deviceId>/<sha256>`                     | device           | Content-addressed file/attachment bytes referenced by operations.                                                                |

`log`, `inbox`, `receipt` and `reply` entries are immutable. `index`, `pointer`,
`active` and `cursor` are small last-writer-wins snapshots rewritten atomically
by their owner. The owner is always the device whose ID appears in the name, so
the layout also works on relays that only permit each writer to write under its
own prefix.

If listing is available, a reader lists a prefix and computes new entries by
comparing names with its local cursor. If the relay cannot list, the owner
rewrites its `index` blob after every append; the index is a compact list of
`(name, size, digest)` and is the only thing a reader polls.

### Mailbox rendezvous protocol

The mailbox pair is the relay-only replacement for a stream. Both directions
use the same request/reply shape.

1. **Request.** Origin `A` writes a signed request blob under its own prefix.
   The request contains `requestId`, origin and target device IDs, the logical
   request type, the profile or unit ID, a serialized `RemoteSyncRequest` body and a
   signature by `A`'s device key. `A` updates `request/<A>/index`.
2. **Discovery.** Target `B` polls the request indexes of the devices it knows:
   the active-device set of each unit it hosts, the profile-device pointers of each profile
   it hosts, and `profile/<profileId>/join/` while it is bootstrapping. If the relay
   supports global listing, `B` may instead list `request/` and filter on target.
3. **Reply.** `B` verifies the request signature, processes it with the existing
   sync handler and writes a manifest plus ordered chunks under
   `reply/<B>/<requestId>/`. The manifest carries the total length, chunk names,
   a digest of the complete `RemoteSyncResponse` and a signature. Chunks are
   written in ascending order; the manifest is written last so a reader never
   sees an incomplete set as complete.
4. **Completion.** `A` polls `reply/<B>/<requestId>/manifest`, fetches missing
   chunks, reassembles the response, verifies length, digest and signature, and
   applies it exactly as a response received over a stream. `A` then writes
   `ack/<A>/<requestId>`. `B` may stop serving and let the reply expire.
5. **Retry and resumption.** If a reply or some chunks are missing, `A` repeats
   the request with the same `requestId`; `B` treats repeated requests
   idempotently. If the logical transfer was partial, the next request carries
   the persisted `fromClock`/`offsets`/content offsets, so the responder resumes
   from those positions instead of restarting.
6. **Cleanup.** Blobs have a TTL in their metadata. A responder may delete its
   reply after seeing the ack. On relays without delete, devices stop referencing
   the names and rotate to fresh request IDs; readers ignore expired entries.

A mailbox round trip costs at least four poll intervals (request visible, reply
manifest visible, chunks fetched, ack visible). The sync loop therefore batches
requests: a device asks for everything it is missing for one unit in one request
and uses the existing byte budget to bound the reply. Small units may be synced
in a single request; large unit histories are paged.

### Relay sets, pointers and discovery

A profile or unit may use several relays. The profile-level relay set is part of the
exported access key and is refreshed through `profile/<profileId>/device/<deviceId>`
pointers. Each unit has a relay set, stored in its signed metadata and carried
in invitations, so a device knows where to look before it has any unit history.
A device that adds its own relay publishes a pointer naming every relay it uses;
peers merge pointers and may use any common relay. If two devices of a unit share
no relay, that unit cannot be synchronized between them, and the situation is
reported in the device status rather than silently retried.

For a known unit, discovery is entirely relay-based:

- The active-device set lists the devices that participate.
- Each active device's `pointer` names its relays and mailbox.
- Each device's `cursor` tells the others how far it has consumed every source,
  which drives log truncation.

While a unit's active set contains only the local device, the device also polls the
pointers of all devices that host participating profiles, plus the unit creator's
pointer. That replaces the current "probe all known peers" bootstrap.

### Common per-unit mechanics

Every unit follows the same cycle, parameterized as described in the unit
sections below:

1. Read the active set and pointers of the unit.
2. Read the log indexes or listings of every active device and fetch operations
   after the local per-source cursor.
3. Verify signatures and authorization, stage and reconcile as in
   `persistence.md`, and advance the local cursor.
4. Publish locally authored operations immediately, one blob per operation (or
   a chunk manifest plus chunks for an oversized operation).
5. Publish a cursor snapshot periodically, subject to the snapshot storage
   policy below. The causally stable timestamp is the minimum of the active
   devices' cursors; a device may publish or serve a snapshot for that timestamp and
   drop log entries older than it.
6. Serve mailbox requests from other active devices for snapshots, missed log
   ranges, content bytes, invitations and bootstraps.

A device that has fallen behind the stable timestamp bootstraps from the relevant
snapshot or large-state checkpoint plus the recent log tail instead of replaying
the truncated prefix. A device that was never active bootstraps from a snapshot or
checkpoint plus a mailbox transfer, as described in each unit section.

Large operation payloads are handled by chunking: the log entry becomes a
manifest `unit/<unitId>/log/<deviceId>/<clock>` and the bytes are stored under the
same prefix as `.../<offset>` chunks. File bytes and message attachments may
additionally be published as content-addressed
`content/<unitId>/<deviceId>/<sha256>` blobs so that late joiners can fetch only
the bytes they need; the signed operation records both the digest and the
publishing device ID. The digest is over the plaintext, so encryption for the
relay does not change it. If a content blob has been garbage-collected, a device
asks any active device for the digest through the mailbox protocol.

### Snapshot storage policy

Whether a snapshot is stored on the relay is not fixed. It is a per-unit setting
(including each shared folder and the home unit) constrained by each relay's
capability record:

- **`relay`** — publish the snapshot at
  `unit/<unitId>/snapshot/<deviceId>/<clock>`. This is the default for small units
  such as the PROFILE unit, todo lists and message channels.
- **`rendezvous`** — never publish the snapshot blob. A joining or lagging device
  requests it from an active device through the mailbox protocol; the host
  serializes the snapshot, pages it into reply chunks and the requester
  reassembles and stores it locally. The reply chunks are deleted or expire
  after the ack, so the relay never holds the complete snapshot at rest.
- **`auto`** — use `relay` when the snapshot fits the relay's advertised blob
  limit, storage budget and retention, otherwise use `rendezvous`.

Large shared folders default to `rendezvous`, avoiding full snapshot storage on
the relay at any time. The policy is part of the signed unit metadata and is
replicated to members; the home unit uses the profile's default. A relay can force
`rendezvous` when it cannot store the snapshot, but it cannot force relay
storage when the folder policy says `rendezvous`. Rendezvous transfer requires
an active device that can serve the snapshot to come online; until then the join
waits, while publication logs and content blobs remain available. A relay-stored
snapshot is a compaction aid only, never the sole durable copy of active data.

### PROFILE sync unit

The PROFILE unit is the profile's control plane. It is deterministic from the profile
key (`SyncUnitId.forProfile`), so any device with the access key of the profile can name it
without out-of-band unit metadata. It holds status, contacts, participation,
shared-folder labels and direct messages. File-system operations live in the
separate home unit (below).

- **Publication.** Every device hosting the profile appends signed `ProfileOperation`s
  to `unit/<profileUnitId>/log/<deviceId>/<clock>`. The author is always the profile,
  the device records its `DeviceId` in the operation ID, and the existing
  Lamport-clock/`DeviceId` ordering applies. A device must never accept an
  operation whose author is not the access key. Since the relay may be publicly
  readable, operation payloads are encrypted with a key derived from the profile
  key; only devices holding the access key of the profile can read status, contacts and
  message contents. Operation IDs, clocks and device IDs remain visible.
- **Snapshot.** `unit/<profileUnitId>/snapshot/<deviceId>/<clock>` contains only the
  small control-plane state: status, participation list, label map and the
  per-source clocks, plus cursors for the contact and message streams. It
  deliberately excludes the contact list, the message history and file data.
- **Contacts.** The contact list can become large, so it is replicated as
  `CONTACT_CREATE`/`CONTACT_UPDATE`/`CONTACT_DELETE` operations in the log, not
  as part of every snapshot. A late device pages through the contact operations
  using the mailbox byte budget and then follows the log incrementally.
  Concurrent field updates are merged by the contact rules in `contacts.md`.
- **Labels.** Shared-folder labels are ordinary small operations, so they stay
  in the log and in the routine snapshot.
- **Messages.** Direct-message and receipt operations are the authoritative
  message history. They are not copied into the routine snapshot, so a snapshot
  refresh never retransfers the whole conversation. A device that joins or falls
  behind reads the message operations incrementally by their per-source clocks.
- **Large-state checkpoints.** Contact and message checkpoints are written at
  `unit/<profileUnitId>/checkpoint/<deviceId>/<kind>/<clock>` only when log
  truncation requires them, not at every causally stable timestamp. Routine
  snapshots therefore stay small, while the large state is transferred once as
  operations (or once as an explicit checkpoint) and is never repeatedly
  retransferred through snapshots.
- **Participation.** `PARTICIPATE_SYNC_UNIT` and `LEAVE_SYNC_UNIT` operations are
  published in this unit. They are what tells every device of the profile which
  sync units to synchronize. Participation changes are therefore visible to a
  newly joined device as part of its snapshot and subsequent log.
- **Direct messages.** The data model and the delivery over direct connections
  are implemented, see [Messages](messages.md). A message is first a signed `MESSAGE_SEND` operation in
  the sender's PROFILE log, which makes it available to the sender's other devices
  and lets any of them deliver it. To reach the recipient, the sender also
  publishes an envelope at
  `profile/<recipientProfileId>/inbox/<senderDeviceId>/<messageId>`. The envelope
  contains the signed operation and is encrypted to the recipient profile, because
  the relay may be publicly readable. Recipient devices poll their inbox, verify
  the sender's profile signature, store the message and publish a signed
  `MESSAGE_RECEIVE` operation in the recipient's PROFILE log. The same receipt is
  published at
  `profile/<recipientProfileId>/receipt/<senderDeviceId>/<messageId>` so the sender's
  devices can stop redelivering even though they do not host the recipient's PROFILE
  unit. The receipt is encrypted to the sender profile and contains the original
  signed operation, so it is self authenticating after decryption and the
  message body is not exposed on a public relay. Inbox blobs expire after the
  receipt is observed; the receipt and the recipient's encrypted PROFILE log retain
  the message for the recipient's other devices.
- **Invitations.** Shared-folder, todo-list and message-channel invitations are
  direct messages with an invitation type. The payload carries the target unit
  ID, unit type, offered role and the unit's relay set. The invitee's devices
  receive it through the recipient inbox, and the invitee then bootstraps the
  shared unit through the mailbox protocol.
- **Active set.** The profile's active-device set is published as
  `unit/<profileUnitId>/active/<deviceId>` by each device and merged as described in
  `persistence.md`. A joining device is admitted only if its join request carries
  a PROFILE-unit operation signed by the profile that announces the new device key. This
  prevents an arbitrary device from adding itself to a profile's active set.
- **Retention.** Status, labels and participation are compacted into the routine
  snapshot at the stable timestamp. Contacts are compacted only into an explicit
  contact checkpoint; until then all contact operations remain in the log.
  `MESSAGE_SEND` and `MESSAGE_RECEIVE` operations are not truncated until an
  explicit message checkpoint replaces them. Checkpoints are not part of routine
  snapshots, so compaction of large state does not cause repeated snapshot
  transfer.

#### Adding a profile to a device

This is the relay-only equivalent of `Device.joinRemote`/`Device.join`. It requires
exactly two out-of-band facts: the access key of the profile and at
least one relay address. In this design the access key file is extended to carry
the relay hints, so no peer ID or listening address is needed. The new device has
its own peer key pair before it starts.

1. The new device `N` imports the access key, derives the PROFILE unit ID and
   publishes a signed join request at `profile/<profileId>/join/<N>`. The request
   names `N`'s peer key, relays, mailbox pointer and the home-unit ID it is
   looking for (it may be empty).
2. Every existing device of the profile polls `profile/<profileId>/join/`. The device with
   the lowest device ID, or the first to answer, serves the join. If it fails,
   `N` retries; the next device answers. This avoids requiring a specific host.
   First contact therefore needs a listable `profile/<profileId>/join/` prefix; if the
   relay cannot list it, the access key must name one host device and `N` writes
   the join request into that device's request mailbox instead.
3. The host replies through the mailbox protocol with a `RemoteSyncResponse`
   equivalent containing:
   - the accepted PROFILE history, including contact and message operations, or
     the routine PROFILE snapshot plus that history tail,
   - the home-unit ID, the file-tree snapshot entries and the file content
     references,
   - status, participation list and shared-folder labels (contacts and messages
     arrive as operations, not as a repeated contact/message snapshot),
   - the active-device set and pointers of the other devices,
   - metadata for every invited-but-not-yet-accepted unit, including relay sets.
4. `N` verifies every signature, rebuilds its local state, writes
   `profile/<profileId>/device/<N>`, publishes a PROFILE-unit operation announcing its device
   key, and publishes its own active-set entry and cursor.
5. `N` fetches the home-unit log tail and any file content it still misses,
   either from `content/<homeUnitId>/<deviceId>/<sha256>` or from the host by mailbox, then
   enters the normal sync loop.
6. Pending units are joined by asking any active member for the unit snapshot and
   log, then publishing the invitee's `ACCEPT_INVITATION` operation. A unit for
   which no active member can be found remains listed as pending; it does not
   block the profile join.

An existing device may also hand the access key to `N` through a relay by
publishing `profile/<profileId>/enroll/<N>` containing the exported access key
encrypted to `N`'s peer key. This only replaces the out-of-band access key
transfer; the join sequence above is unchanged.

### Home SHARED_FOLDER sync unit

Each profile has one home unit of type `SHARED_FOLDER` with `home = true`. It is not
shareable and has no invitations; its membership is exactly the devices hosting
the profile.

- **Publication.** File-system operations (create, write, truncate, rename,
  move, delete) are published in
  `unit/<homeUnitId>/log/<deviceId>/<clock>`. They are signed by the profile and
  verified like PROFILE-unit operations.
- **File content.** Small files stay inline in the operation. Above the inline
  threshold, the operation references `content/<homeUnitId>/<deviceId>/<sha256>` blobs
  published by the writing device. Because only the profile's devices read this unit,
  those blobs are encrypted with a key derived from the access key.
- **Snapshot.** When the snapshot policy is `relay`,
  `unit/<homeUnitId>/snapshot/<deviceId>/<clock>` is a file-tree entry manifest
  `(entityId, parentId, name, directory, contentDigest, size)`, not the file
  bytes; the snapshot plus content blobs reconstructs the tree. A large home
  tree may instead use the `rendezvous` policy, in which case no snapshot blob is
  stored and the manifest is transferred only from an active device. This splits
  the currently bundled `ProfileSnapshot` into unit-local state: the PROFILE unit
  carries status, labels and participation in its routine snapshot, contacts and
  messages as operations (with occasional checkpoints), and the home unit
  carries the file tree.
- **Catch-up.** A device reads the newest relay-stored snapshot, or requests a
  rendezvous snapshot from an active device, then reads the log tail and fetches
  missing content digests from the relay or, if a blob has expired, from any
  active device by mailbox. This is the same data the current initial sync
  transfers as `ProfileTreeEntry` list plus contacts.
- **Bootstrap.** The home unit is transferred as part of "adding a profile to a
  device". There is no separate invitation. If the home unit uses `rendezvous`
  snapshots, the bootstrap host also serves the file-tree manifest through the
  mailbox protocol; the joining device waits for an active host if necessary.
- **Retention.** Snapshots at the stable timestamp allow truncation of old
  file-system operations. A device that was inactive longer than retention
  bootstraps from a relay-stored snapshot or requests a rendezvous snapshot, then
  fetches the referenced content.

### SHARED_FOLDER sync unit

A shared folder is a normal unit with Viewer/Editor/Manager roles and
`SHARED_FILE_SET`/`SHARED_FILE_DELETE` content operations.

- **Publication.** Authorization operations (`INVITE`, `ACCEPT_INVITATION`,
  `CHANGE_ROLE`, `REMOVE_MEMBER`) and content operations share the per-source
  ordered log `unit/<unitId>/log/<deviceId>/<clock>`. Members read all active
  devices' logs; authorization operations are always applied before content
  operations, exactly as today.
- **File content.** A `SHARED_FILE_SET` carries small content inline and
  references `content/<unitId>/<deviceId>/<sha256>` for larger content. The content blobs
  are encrypted with the unit key, which is distributed in the invitation and
  rotation is described under membership changes.
- **Snapshot.** When the folder uses the `relay` policy, the snapshot contains
  the authorization state (members, roles, pending invitations), the accepted
  operation clocks and a file index `(path, contentDigest, size)`; it is enough
  for a new member to build the folder without reading the full history. Large
  shared folders default to `rendezvous`: no snapshot is stored on the relay at
  any time, and the snapshot is streamed directly from an active member through
  the mailbox protocol. The policy is configurable per folder and per relay as
  described above.
- **Bootstrap of a new member.**
  1. The inviter publishes the `INVITE` authorization operation and sends the
     invitation direct message through the PROFILE inbox, including unit ID, type,
     role, relay set and snapshot policy.
  2. The invitee's device requests the unit state from the inviter (or any active
     member) through the mailbox protocol and receives the snapshot plus the
     authorization log. For `rendezvous` folders this transfer is the only copy
     of the snapshot; the reply chunks expire after the ack and are never a
     durable relay snapshot.
  3. It verifies the invitation chain, replays authorization in deterministic
     order and applies the file index.
  4. It publishes its `ACCEPT_INVITATION` operation and active-set entry, then
     fetches missing content blobs.
  5. It may now serve other members' snapshot requests as well.
- **Membership changes.** Role changes and removals are ordinary published
  authorization operations. A removed device observes its own removal and deletes
  its local copy; it cannot delete relay history it already published. To limit
  future disclosure, the remaining members rotate the unit key and publish the
  new key encrypted to each remaining member. Old ciphertext remains readable by
  the removed member, matching the existing limitation in `profiles-and-devices.md`.
- **Retention.** The stable cursor is the minimum over active members.
  Relay-stored snapshots compact operations. A `rendezvous` folder compacts logs
  against a snapshot that members materialize on demand, but keeps at least one
  active member able to serve it; an active member that falls behind retention
  must rejoin from a relay-stored or rendezvous snapshot.

### TODO_LIST sync unit

Todo items are small and have no large payloads, so this unit uses publication
only.

- **Publication.** Authorization operations plus `TODO_SET`/`TODO_DELETE` are
  appended to `unit/<unitId>/log/<deviceId>/<clock>`. Payloads are encrypted with
  the unit key, since the relay may be publicly readable.
- **Snapshot.** The snapshot is the authorization state, item map
  `(itemId, payload)` and per-source clocks. It is normally a single small blob.
- **Bootstrap of a new member.** Invitation arrives as a direct message; the
  invitee requests the snapshot plus authorization log by mailbox, verifies and
  replays it, publishes `ACCEPT_INVITATION`, and then polls the log. No
  rendezvous for bulk data is needed unless the item map exceeds the relay's blob
  limit, in which case the snapshot itself is chunked.
- **Retention.** Snapshots at the stable cursor allow dropping old `TODO_*`
  operations.

### MESSAGE_CHANNEL sync unit

Message channels append messages and may carry large attachments.

- **Publication.** Authorization operations and `CHANNEL_MESSAGE` operations are
  appended to `unit/<unitId>/log/<deviceId>/<clock>`. Small message text stays
  inline; attachments are published as `content/<unitId>/<deviceId>/<sha256>` and referenced
  from the signed message. Message text and attachments are encrypted with the
  unit key.
- **Snapshot.** The snapshot contains the authorization state, the conversation
  prefix (message IDs, authors, clocks and text) and the per-source clocks.
  Attachments are not embedded; only their digests are.
- **Bootstrap of a new member.** The invitation direct message names the unit
  and relays. The invitee requests the snapshot plus authorization log and the
  recent message tail by mailbox. If the relay can store the snapshot and the
  member can fetch the content blobs, no further transfer is needed; otherwise
  the inviter pages the message history through the mailbox protocol.
  The invitee then publishes `ACCEPT_INVITATION` and enters the normal loop.
- **Read cursors and truncation.** Each device publishes
  `unit/<unitId>/cursor/<deviceId>` with the highest message clock it has applied
  per source. The stable clock is the minimum over active members, and snapshots
  at that clock allow log truncation. Unlike direct messages, channel messages
  have no per-recipient acknowledgement; the cursor is the only receipt.
- **Attachments and retention.** Attachment blobs may expire earlier than the
  message log. A reader that needs an expired attachment requests the digest from
  any active member by mailbox; if no member still has it, the message remains
  but the attachment is reported as unavailable.

### Capability degradation

The patterns above assume only "store, read, optionally list, optionally
delete". The following fallbacks keep the system usable on weaker relays:

- **No listing.** Owners maintain the `index` blobs. Readers poll indexes only.
  For first contact during a profile join, a relay without listing requires the
  access key to name a host device, because the new device has no peer whose index it
  could poll yet.
- **Own-prefix writes only.** All request, reply, log and pointer blobs are under
  the writer's own device prefix. No pattern requires writing into another device's
  namespace.
- **No delete.** Expired names are ignored by readers. A relay that never deletes
  is rotated when its storage cost grows, and devices republish their pointers.
- **Small blob limit.** Operations, snapshots and replies are chunked with
  manifests. The relay's limit is part of its advertised capability record.
- **Slow or unreliable polling.** Requests are idempotent and resumable, so a
  missed poll only delays the transfer. A device backs off exponentially per relay
  and switches to another relay from the unit pointer set.
- **Read-only relays.** They can still be used as extra publication replicas for
  immutable log entries, snapshots and content blobs, while mailbox traffic uses
  a writable relay from the same set.

### Relationship to the current protocol

The mailbox body is the existing `RemoteSyncRequest`; the mailbox reply is the
existing `RemoteSyncResponse`. That keeps `ProfileSyncProtocol`, the per-source
clocks, the byte budget, segmented operations, content offsets and partial-state
persistence unchanged. The current direct TCP, Noise and Yamux path remains as a
low-latency transport when two devices happen to be reachable, but the sync worker
must not depend on it: for every unit the relay path above is sufficient to
bootstrap, synchronize and exchange direct messages between two devices.
