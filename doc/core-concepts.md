# Core Concepts

## Profiles, Devices and sync units

A **profile** is an identity with an Ed25519 key pair, its **access key**. The public key derives a `ProfileId`; the public key remains the material used to verify signatures. For replication, a profile also has a `PROFILE` sync unit: an independently replicated unit of data with its own operation history, materialized state, clock and membership rules.

A **device** is one process with its own device key pair and one `device.db` file. Its public key derives a `DeviceId`; the private key authenticates the device. A device can synchronize several profiles.

A **sync unit** is an independently replicated, identified collection of data
shared by a set of profiles. Data is typically synchronized between devices using an operation log, but other forms of data synchronization are possible as well. Each unit defines it's own content and authorization rules.

A device has the `PROFILE` sync unit of each of its profiles, and the units these profiles take part in. There are these types:

- `PROFILE`: the data of a single profile, see below.
- `SHARED_FOLDER`: files shared by several profiles with different roles, see [Shared Folders](shared-folder-storage.md).
- `PHOTO_LIBRARY`: the photos of a profile, see [Photos](photos.md). The large files are stored outside of the unit. Every profile has exactly one. Its id is derived like the one of the `PROFILE` sync unit, but the counter is 1.
- `PHOTO_ALBUM`: photos shared by several profiles with different roles, see [Albums](photos.md#albums).

### Profile sync units

Every profile has exactly one `PROFILE` sync unit. Its id is derived from the `ProfileId`, so every device hosting the profile arrives at the same id without any coordination or additional state: the 32 bytes of the `ProfileId` take the place of the `ParticipantId` in the `FullGuid`, and the counter is 0.

```C
struct ProfileSyncUnitId { // a FullGuid
    uint8_t profileId[32]; // ProfileId of the owner, in place of the ParticipantId
    uint64_t counter;   // always 0
};
```

The owner of a `PROFILE` sync unit is recovered from its id the same way.

How a device obtains the sync unit depends on how the profile got onto the device:

- **Creating a profile**: the profile, and thus its sync unit, is new and exists on no other device. The device creates the sync unit locally: the Lamport clock is set to 1 and the initial, empty snapshot is stored at timestamp `(0, ParticipantId 0…0)`.
- **Importing a profile**: the sync unit already exists on the devices hosting the profile. Creating a fresh, empty sync unit would start a diverging history, so the importing device instead looks for an existing device hosting the sync unit and joins it (see [Joining](#joining)) by retrieving all of its operations. Until the join is complete, the sync unit is not available on the importing device, and neither is the profile's data, such as the contact list.

When a profile is removed from a device, its sync unit is removed from that device as well.

The sync unit contains the profile's contact list (see [Contacts](contacts.md)), the outbox, sent messages and inbox for direct messages (see [Messages](messages.md)), the list of [shared folders](shared-folder-storage.md#folders-of-a-profile), the [units of each device](#units-of-a-device), and settings which are the same on all devices (`ProfileSettingsStore`, the latest change of each setting wins). Its operations are signed with the access key; see [Signed Operations](#signed-operations).

## Device State Locking

Each device has a single global lock, protecting the whole device state. Whenever reading or mutating the device state, the lock needs to be acquired. No blocking operations such as network access is performed while holding the device lock. The data storage is mutated and written while holding the lock.

## Identity concepts

The following table gives an overview of the key concepts and terms related to identity.

- **device** (running replica and its local database): One running `Device` instance and its `device.db`. A device has one device key pair and can host multiple profiles.
- **DeviceId** (device identity): A 32-byte identifier derived as `SHA-256(ASCII("p2p-sync:device-id:v1:") || PubKey.bytes())`. `PubKey.bytes()` is the canonical serialized libp2p `PublicKey` protobuf (key type and raw key data). A remote device's identifier may be named `peerDeviceId`.
- **device key pair** (device key material): The Ed25519 key pair associated with a device. The public key derives its `DeviceId`; the private key authenticates the device.
- **participant** (a device taking part in a sync unit): One participation of a device in one sync unit. It starts when the device creates or joins the unit, and ends when it leaves or is removed. A device is a separate participant in each of its units. If it joins a unit again, it becomes a new participant, while it remains the same device.
- **ParticipantId** (participant identity): A random 32-byte identifier, generated for each new participant and stored in the unit. It is used instead of the `DeviceId` in timestamps and guids. The clock and the guid counter of a unit are lost when it is removed from a device. Using the `DeviceId`, the device could create the same timestamps and guids again with a different content after joining again, and the devices would never converge.
- **author** (role of a participant): The participant which has created an operation. Its `ParticipantId` is part of the timestamp of the operation. Not to be confused with the profile which made the change and has signed the operation, see [Signed Operations](#signed-operations).
- **peer** (communication partner): A device with which this device communicates, typically a remote device. Identify it by the peer's `DeviceId` (`peerDeviceId`). `PeerId` is a distinct libp2p transport encoding, not an alias for `DeviceId`.
- **profile** (profile identity): An identity independent of any one device. The same profile can be hosted on multiple devices. A profile's `PROFILE` sync unit is its replicated data, not the identity itself.
- **access key** (profile key material): The Ed25519 key pair whose public key derives the `ProfileId`; the private key signs profile-authored operations.
- **ProfileId** (profile identifier): A 32-byte identifier derived as `SHA-256(ASCII("p2p-sync:profile-id:v1:") || PubKey.bytes())`. Public keys are retained separately wherever signature verification is required.
- **device configuration** (device key storage): The device key pair is generated when the `device.db` is created and stored as a `DeviceConfigurationProto` under root ref handle 3. It never changes afterwards.
- **guid** (entity identifier): A globally unique identifier, built from a `ParticipantId` and a counter. The counter is scoped to a participant, so the id is only unique within its scope. Represented by a `FullGuid` or `ShortGuid`.
- **`FullGuid`** (full entity identifier): `ParticipantId[32], counter[8]`, a 40-byte representation of the guid, containing the full `ParticipantId` and the counter
- **short participant ID** (local GUID component): A mapped 32-bit, device-local number used only in `ShortGuid`. It is not globally meaningful and must not be confused with `ParticipantId`.
- **`ShortGuid`** (local entity identifier): `shortParticipantId[4], counter[8]`, a 12-byte identifier used only in local file/GUID trees

The goal of the short participant ID and the short GUID is to reduce the storage overhead of using the full guid, by mapping the 32 byte participant ID to a much shorter 4 byte local ID. This mapping is local to each device and sync unit, and local IDs are never exchanged between devices, except potentially during initial snapshot transfers. The short IDs are allocated on-demand. Note that the entries are never removed (they might live indefinitely in the data), thus the mapping table grows indefinitely, although slowly.

## Profile Proofs

Many protocols need to know which profiles a peer hosts, for example to deliver messages or to synchronize a sync unit. The protocol `/p2p-sync/profile-proof/1.0.0` is a shared function of the device for this purpose. A peer proves that it hosts a profile by showing that it knows the profile's private key.

The verifying device (verifier) sends a random nonce together with the ids of up to 100 profiles. The other device (prover) returns a proof for each of these profiles it hosts, signed with the access key of the profile:

```C
struct ProfileProofData {
    char    domain[26];         // ASCII "p2p-sync:profile-proof:v1:"
    uint8_t channelBinding[32]; // Noise handshake hash of this connection
    uint8_t verifierDeviceId[32];
    uint8_t proverDeviceId[32];
    uint8_t nonce[32];
    uint8_t profileId[32];
};
```

Each side takes the channel binding and the device ids from its own end of the connection, never from received data. The channel binding is the final hash of the Noise handshake. It covers all keys of the handshake, including a fresh ephemeral key of each side, so it is the same on both ends and different for every connection.

If a device forwards the challenge to a device which really hosts the profile, that device signs the handshake hash and device ids of _its_ connection to the forwarding device. The verifier expects those of its own connection and rejects the proof. For the same reason, a proof cannot be used on a later connection.

Proofs are remembered for the connection they were made on, and are shared by all protocols using that connection. A profile which was not proven is asked for again after five minutes, or on a new connection.

A proof only shows that the peer knows the access key of the profile. It does not show that the profile's sync units are available on the peer: an imported profile is proven even if its PROFILE sync unit has not been joined yet.

Known limitations:

- Each challenged device learns which profiles the verifier is interested in.
- Everybody who knows a `ProfileId` can determine whether a reachable device hosts that profile. The other profiles of the device are not revealed.

## Distributed Clocks and Ordering

Each sync unit typically maintains a 64-bit Lamport clock. A device increments the unit clock for every operation it authors in that unit. Received operations advance the unit clock to at least the received value.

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

An operation consists of a list of parts. Part 0 is the operation object, a protobuf message. It is limited to 4 MiB, as it has to be loaded into memory. The limit applies when authoring an operation and when receiving one, so it has to be the same on all devices. It can be followed by data parts of any size, such as the attachments of a message or the content of a file. Their meaning depends on the operation.

The operation object contains a `DataPartProto` for each data part, with the length and the SHA-256 hash of the data. For example, the one of a file is in the attachment list. All of them are repeated in the field `parts` of the `UnitOperationProto`, which is the same for all operations. A receiving device only reads this field (`OperationBasedSyncUnit.expectedParts`). An operation with a missing or additional part, or without a hash, is not valid.

Thus a device can verify, store and pass on operations it does not know, and devices with different versions agree on which operations are valid. Otherwise, one of them would not receive anything after such an operation. When applying an operation, the type of sync unit determines the data parts from the other fields (`OperationBasedSyncUnit.dataParts`). If they differ from the list, the operation has no effect.

Applying an operation does not read the data parts. If they become part of the state, they are copied by reference (see [Copying Blobs](data-storage.md#copying-blobs)).

### Signed Operations

Operations authored by a profile are identified by their `Timestamp`. Part 0 is a `SignedOperationProto`: its `data` field contains the serialized operation (for a `PROFILE` sync unit a `ProfileSyncUnitOperationProto`), its `signature` field the signature, and its `profilePublicKey` field the public key of the profile which made the change. The `ProfileId` is derived from this key. The signature is created with the access key over the following bytes:

```
"p2p-sync:operation:v1:" || timestamp || SHA-256(data)
```

The data parts are covered by the hashes in the operation. As the operation is only created after the data has been collected, the hashes can be calculated at the same time, so large parts do not have to be read again for signing. An operation taking over data from elsewhere takes over its hash too.

Binding the timestamp into the signature prevents moving an operation to another position in the history. The prefix prevents using a signature created for another purpose as an operation: everything signed with an access key starts with a different prefix.

The signature only proves which profile has made the change. The unit decides whether this profile may do so. Operations of a `PROFILE` sync unit are only accepted from its owner. In a shared folder, this depends on the members at the position of the operation in the order. It is therefore only checked when applying the operation, see [Profiles of a Participant](#profiles-of-a-participant).

When authoring an operation locally, the device increments the sync unit clock, builds the timestamp from the new clock value and its own `ParticipantId`, signs the operation, appends it to the operation list and applies it to the current state.

## Participants

The devices taking part in a unit are its **participants**. An **active participant** can author operations, and has to receive those of all others. This does not mean that its device is currently operating or reachable: a device can be offline for weeks while its participant is still active.

A participant is identified by its `ParticipantId`, and not by the `DeviceId`. If a device leaves a unit or is removed from it, its participant is not active anymore and never becomes active again. The device can only join as a new participant. In the user interface, participants are just called devices.

As long as it is clear which unit is meant, this document also refers to the device of a participant as an active device, or says that a device is added or removed.

The participants are part of the replicated state and are changed by operations, see [Participants of a Unit](#participants-of-a-unit). As operations are applied in the same order everywhere, all devices arrive at the same set.

The other devices wait for the acknowledgments of an active participant before they [remove operations](#log-truncation). A device which is not used anymore therefore has to leave, or has to be removed by another one. The page with the details of "My devices" lists the devices of each profile, tells which ones have not acknowledged the latest changes, and allows renaming and removing them. Devices are only removed if the user decides it, so a device which was just not used for a long time is never removed by mistake.

### Joining

When a profile is imported, the device creates an empty unit with a new `ParticipantId`, which is marked as _joining_. This is saved, so joining continues after a restart. Importing a profile starts joining immediately, otherwise it happens as soon as a device hosting the profile is available. There are two steps:

1. The device is added to the unit and receives a snapshot, using the [Join Protocol](#join-protocol).
2. The operations after the snapshot are retrieved and merged by the [Sync Protocol](#sync-protocol), in the same way as for units which are available. They are retrieved from the same device as the snapshot, the _supplier_.

While joining, the state of the unit is incomplete:

- It is treated as not available everywhere else, for example when messages are received.
- No operations can be recorded.
- The device rejects requests for its operations with `SYNC_UNIT_UNAVAILABLE`. Thus devices which are both joining do not complete each other's units.

The unit becomes available once a transfer of operations has been completed, all of them have been merged, and the device has received the operation adding itself. The device then has everything the other device had at the start of the transfer. If all other devices hosting the profile are lost, joining never completes.

#### Join Protocol

The protocol `/p2p-sync/unit-join/1.0.0` uses the same message format, proofs and keep alive messages as the [Sync Protocol](#sync-protocol).

1. **Request.** The `JoinRequestProto` contains the new `ParticipantId` and the name of the device, and what it has received already. It also contains the unit version and the state format the device supports, see [Joining with Different Versions](#joining-with-different-versions).
2. **Adding the participant.** The responding device rejects the request if the new one is outdated. Otherwise, it adds it to the [participants of the unit](#participants-of-a-unit) unless it knows it already. This happens before sending anything else, so no operation the new device needs can be removed. If several devices add it, the later operations have no effect.
3. **Start.** The `JoinStartProto` contains the timestamp of the [base snapshot](#snapshots), and for each author up to which clock value its operations are contained in it. These become the `ReceivedClocks` of the new device.
4. **Snapshot.** The entries of all trees of the state are sent in order, large ones in chunks of up to 64 KiB. They do not depend on how the trees and blobs are stored. The short participant ids are sent first, as many keys contain them. The new device takes them over, since its own mapping is still empty.
5. **End.** The new device checks the snapshot, and uses it as its own base snapshot.

The base snapshot is used instead of the current state, as operations which are earlier than the current state could still arrive. Before adding the device, the responding one advances its base snapshot as far as possible. Afterwards, the base snapshot does not change until the new device has acknowledged something, since no later operation is stable.

**Interrupted transfers.** Up to 1 MiB is written per transaction, together with the position reached. The next request contains the position and the snapshot it belongs to. If the responding device still has this snapshot, it continues there. Otherwise, the transfer starts from the beginning. The same applies after switching to another supplier, even if its snapshot has the same timestamp, as its short participant ids can be different.

**A single supplier.** While joining, a device only uses the supplier. The other devices do not know the new device yet, so they do not wait for its acknowledgments and can remove operations it is missing (see [Log Truncation](#log-truncation)). After joining, it can use any device:

- Without knowing the `PARTICIPANT_ADD`, another device only removes operations which the supplier authored or acknowledged before adding the new device. The operations of the supplier arrive in order, so its later ones only arrive after the `PARTICIPANT_ADD`.
- The supplier had all of these operations when it added the new device, so the new device has received them, or their effect as part of the snapshot.
- The supplier itself waits for the acknowledgments of the new device, as it has added it before sending anything.

**Supplier lost.** The new device stores the peer id and the name of the supplier. If the supplier cannot be used, for example because it is offline, the new device waits for it. The details of "My devices" show this, and if another device hosting the profile is known, ask whether to use that one instead. Then the first device which sends a snapshot becomes the new supplier, and everything received before is discarded. If the previous supplier returns first, joining continues where it was interrupted.

**Validation.** The format of each entry is checked before storing it. In the end, `StateCheck`s verify that the entries are consistent, for example that each message in the inbox has an entry in the index. An invalid snapshot is discarded, and the peer is not used for some time. Changes which do not affect the consistency cannot be recognized, such as a missing contact. This is not a restriction, as every device hosting the profile can author such changes anyway.

The classes involved are `JoinProtocol`, `JoinService` for the new device, and `JoinResponseService` with the `SnapshotReader` for the responding device. The trees are determined by the slots of the state block, see `SlotBlock.trees`. Thus additions to the state are transferred without further changes, but need a `StateCheck`.

### Leaving

When a profile is removed from a device, the device records `PARTICIPANT_LEAVE` as its last operation. Whoever has applied it has all operations of the device, and does not wait for it anymore. Nothing else has to be agreed upon, so several devices can leave concurrently. If no other active device remains, `PARTICIPANT_LEAVE` has no effect: the last device stays active and keeps the data, and the profile is not removed from it. Therefore, a device which has left still retrieves the operations of devices which do not know this yet.

Afterwards, the profile is not available on the device anymore, but the data is kept until another device has received the operation. The [change notifications](#change-notifications) of the other devices show this. This also works after a restart. If no other device can be reached, the user is asked whether to wait, or to remove the data immediately. In the latter case, the device has to be removed by another one.

### Removing Lost Devices

A device which is lost cannot leave. Another active device removes it by recording `PARTICIPANT_REMOVE`. The remaining devices can have received different operations of the lost one, and must all end up with the same ones:

1. After applying the `PARTICIPANT_REMOVE`, the participant of the lost device has the status _removing_. A device which knows this does not exchange operations with it anymore.
2. Operations of the lost device which others have received before are still passed on and applied. The devices also still wait for its acknowledgments.
3. Each active device confirms the removal with its next acknowledgment. Everything it has received from the lost device was received before the confirmation. As operations are transferred in the order of their timestamps, whoever receives the confirmation has these operations too.
4. Once all active devices have confirmed, no further operations of the lost device can arrive. The status changes to _removed_, and nobody waits for the device anymore.

If a second device is lost in the meantime, its confirmation is missing. The removal completes after removing this device too. Operations only the second device had received are lost.

A `PARTICIPANT_REMOVE` authored by a device which is being removed itself, according to the order of the operations, is ignored. Thus two devices removing each other do not both disappear.

#### Returning Devices

If a device returns after its participant has been removed, the others reject its requests with `SYNC_PARTICIPANT_REMOVED`. The device then [joins](#joining) the unit again as a new participant. The supplier is the device which has rejected it, as others might not know about the removal yet.

If the returning device is outdated, it cannot join. It then keeps its data until it is updated, see [Joining with Different Versions](#joining-with-different-versions).

Joining replaces the data of the device with the current state. The operations others have received before the removal are part of it. Changes no other device has received are lost. The dialog for removing a device warns about this. See `OperationBasedSyncUnit.rejoin`.

A device only accepts a supplier hosting a profile which is known to have access. The new unit is still empty, so it does not know the members of a shared folder. It therefore remembers the profiles which had access before. Otherwise, it would not accept a supplier whose profile is not listed in the invitation, and joining would never complete.

The device which has rejected the request can host only profiles which have been removed, as far as the returning device knows. This happens if a manager removes a device, while another one concurrently removes this manager from the folder. Such a device is not accepted as supplier, so the returning device joins using any other device hosting an accepted profile instead. If that one does not know about the removal yet, the returning device removes its [previous participant](#previous-participants) itself.

Before a device joins a shared folder again, it is [excluded](#excluded-devices). If there are changes nobody has received, it remains so until the user agrees to lose them, and copies of the files can be saved before. Otherwise, it joins again at once. The data of a profile is replaced without asking.

A device can also have been added by a removed one, without the others knowing about it. It is recognized because it has operations of the removed device which the others are missing, and has to join again as well.

#### Conflicting Removals

Devices which cannot reach each other can remove one another. Therefore, they exchange the removals they know with each request. If the devices A and B have removed each other:

- If B removed A after having been removed itself, the removal of A has no effect. A still accepts the operations of B as long as its own removal is not completed.
- Otherwise, a rejected device only joins again if it has not completed the removal of the other one. Until then it was waiting for the acknowledgments of the other device, so it has not removed any operations the other one is missing. Only the changes of the device joining again which nobody has received are lost.
- If both removals are completed, each side continued without the other. The side with the earliest removal the other one does not know remains, and the devices of the other side join again one after the other.

#### Excluded Devices

If a device has been removed because none of its profiles may access the unit anymore, it does not join again. The others reject its requests with `SYNC_PROFILE_REMOVED`, provided that it proves to host the former profile. The device then marks the unit as _excluded_. It keeps the data, but no changes can be made, and nothing is supplied to other devices. It still asks the others in each cycle. If a profile has got access again, the request is rejected with `SYNC_PARTICIPANT_REMOVED` instead, and the device joins again like a [returning device](#returning-devices).

The rejection contains the clock of the last operation the other device has received from the excluded one, and whether the removal is completed. This is used as follows:

- **Unpublished changes.** The excluded device remembers whether it has made changes the other device has not received, or which it made after the removal. If so, it only joins again after the user has agreed, as these changes are lost.
- **Removing the history.** Until the removal is completed, the device keeps its operations, since an earlier removal can still cancel this one (see below). Afterwards, it removes all operations and snapshots, and keeps only the current state.
- **Canceled removal.** If the device receives an earlier removal of the author of its own removal, it is not excluded anymore and continues normally.

The excluded device cannot verify the rejection. A malicious member could wrongly claim that the removal is completed. The files remain, but the unpublished changes could then not be sent anymore. See `OperationBasedSyncUnit.exclusionAfter` and `removeObsoleteHistory`.

Two profiles can remove each other concurrently, each on devices the other side cannot reach. As the earlier removal wins, the following rules apply until a removal is completed:

- A device does not supply operations to the devices of a removed profile. The profile could claim to have removed the other one before, to get access to further changes.
- But it still retrieves operations from them, as only they might have the earlier removal. Their operations made after the removal have no effect.
- The rejection contains the removals known to the rejecting device. The rejected device ignores it if it has removed the author of its removal before, or if the rejection comes from the device of a profile it considers to be removed.

If only the devices of these two profiles exist, none of them can decide this for the other one. Each profile then continues with a separate copy.

#### Previous Participants

After a device has joined again, its previous participant can still be active in the unit it has joined. It would never acknowledge anything anymore, so the device removes it.

## Operation Storage and Synchronization

This section describes how sync units which use operation based synchronization store and manage operations and state snapshots. Each sync unit defines a data structure stored in the data storage representing a snapshot. Then, each sync unit keeps track of

- `OperationList`: The operations of the sync unit, both applied and received ones. A `BlobPartMap` (see [Blob Parts](data-storage.md#blob-parts)) with the operation timestamp as key
- `SnapshotTree`: References a snapshot after a certain number of operations in order to enable quick operation revert/redo.
- `OperationReceiveStates`: Contains an entry for each operation in the `OperationList` which was retrieved from another device and has not been applied yet
- `ReceivedClocks`: For each author, the clock value of its last complete operation, including the own ones
- `CurrentState`: Snapshot containing the current state of the sync unit, after applying all operations of the `OperationList` without an entry in the `OperationReceiveStates`

This is implemented by `OperationBasedSyncUnit`, independent of the content of the sync unit. The subclasses define the state and how an operation is applied to it.

In order to incorporate operations received from other devices, the state of the sync unit has to be reversed to a state before the new operations are applied. This is achieved by periodically keeping snapshots of state.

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

When a new operation is created locally, it is appended to the operation list and applied to the current state. This is possible, since by definition the new operation comes after all other known operations. Operations retrieved from other devices are only merged periodically, as this requires reverting to an earlier state and applying all later operations again:

1. Determine the earliest operation which is ready to be merged.
2. If the current state contains a later operation, remove all snapshots at or after the operation determined, and revert to the latest remaining one. Otherwise, continue with the current state.
3. Apply all following operations in order. Ready operations lose their receive state, those which are not complete are skipped.

Applying an operation has to be deterministic. Malformed operations are ignored by all devices. As they remain in the list, they must not cause an error: this would halt the device again after each restart.

#### Participants of a Unit

The participants are part of the state of each unit, together with the state defined by the subclass. They are identified by their `ParticipantId`, and changed by the following operations, which are common to all units. The operation message of each unit reserves field 1 for them, see `UnitOperationProto`.

- `PARTICIPANT_ADD`: adds an active participant with the name of its device, which is the host name, and its first profile. The first operation of a unit adds the participant creating it. All others are added by an active one when they join, see [Joining](#joining).
- `PARTICIPANT_LEAVE`: the last operation of a participant, see [Leaving](#leaving).
- `PARTICIPANT_REMOVE`: removes another participant, see [Removing Lost Devices](#removing-lost-devices).
- `PARTICIPANT_PROFILE_ADD`, `PARTICIPANT_PROFILE_REMOVE`: change the profiles of a participant, see [Profiles of a Participant](#profiles-of-a-participant).
- `PARTICIPANT_RENAME`: changes the name of any participant, also of a lost one. The latest change wins. Initially, two devices on the same computer have the same name.
- `PARTICIPANT_VERSION`, `VERSION_ACTIVATE`: see [Versions](#versions).
- `ACKNOWLEDGE`: contains the clocks up to which the author has received the operations of the other participants, and when it was authored. Only the clocks which changed since the last acknowledgment are included.

Operations of authors which are neither active nor being removed are ignored when they are applied. This is the same on all devices, as the `PARTICIPANT_ADD` always has an earlier timestamp than the other operations of the participant.

For each participant, the state contains its status (active, removing, removed or left), its name, its profiles, the unit version it supports, the clock of its last operation, and the time of its last acknowledgment. In addition, it contains the clock of its last operation which is not an acknowledgment. If this is higher than the clock acknowledged for a participant by the local one, an acknowledgment has to be authored. This also works after a restart. The acknowledged clocks are stored for each pair of participants. This is implemented by `ParticipantStore`.

Operations are acknowledged one minute after they have been merged, so many changes cause a single acknowledgment. `LogMaintenanceAppCtrl` decides when this happens. It also starts the [Log Truncation](#log-truncation).

#### Profiles of a Participant

A device takes part in a unit on behalf of one or more of its profiles. In the unit of a profile, this is always the owner. In a shared folder, there can be several, for example if two members use the same computer. A device is still a single participant per unit. The profiles of each participant are part of the state:

- An operation only has an effect if its profile is one of the profiles of the author, and may still access the unit. There is one exception: `PARTICIPANT_PROFILE_ADD` is signed by the profile to be added.
- A device which joins proves which profiles it hosts. The responding device chooses one of them who may access the unit as the first profile.
- Devices can be renamed and removed by their own profiles, and by the managers of a folder.
- If a profile loses the access to the unit, the profile is removed from all participants. Those without any other profile are removed as well, by the operation of the profile removal instead of a `PARTICIPANT_REMOVE`.

#### Units of a Device

A device is a different participant in each unit, and nothing else relates them. Each device therefore records an entry about itself in the `PROFILE` unit (`DEVICE_UNITS`, stored in `DeviceUnitsStore`): its `DeviceId`, and its `ParticipantId` in each unit the profile takes part in. So all devices of the profile know which units the others have, also those they do not have themselves.

- `DeviceUnitsService` records the entry again whenever it differs from the units of the device: after a change, and when the application is started. It replaces the previous one.
- If a device has several profiles, each entry only lists the units of its profile. Otherwise, two people sharing a computer would see each other's folders.
- The entry is removed when the device leaves the `PROFILE` unit, or is removed from it. A device which joins again records a new one, with the same `DeviceId`.

#### Snapshots

A snapshot is created after every 100 operations applied, also while merging. Older ones are removed, such that the distance between snapshots grows with their age: a snapshot is not needed if the distance between its neighbors is at most half of the age of the newer one, both measured in clock values. Thus the number of snapshots only grows logarithmically, and reverting to an operation replays at most about half as many additional operations as there are after it. The oldest snapshot is always kept.

**Base snapshot.** This is the oldest snapshot. Initially, it is the empty one. Once all operations up to a later snapshot are stable, thus no earlier operation can arrive anymore, the later one becomes the base and those before it are removed. It is never necessary to revert further back.

- The operations up to the minimum of the `ReceivedClocks` of all active devices and those being removed are stable. The local device is not considered, since its next operation is later than all known ones. This is determined after merging, as an operation which is not merged yet could add a device.
- If all operations of the current state are stable, a snapshot of it is created first. Otherwise, the base of a unit which is rarely changed would remain far behind.
- A snapshot is also created before each acknowledgment is applied. Once all devices have acknowledged the last change, the base snapshot can advance to it. Otherwise it could remain far behind with three or more devices: the last acknowledgment never becomes stable, as acknowledgments are not acknowledged themselves.
- When a device is added which has not authored anything yet, no further operations are stable until its first acknowledgment. The base snapshot remains valid: a device can only advance beyond the `PARTICIPANT_ADD` after having received it, and the new device only authors later operations.
- An operation which is not after the base snapshot is rejected. A device which adheres to the protocol never sends one. If such an operation has been retrieved partially, it is removed.

A snapshot shares its blocks with the current state. The current state in memory is not reference counted, which is a problem if it is the same as a snapshot: the roots of the trees seem to have a single owner, so the next modification would change the snapshot or take over its blocks (see [RefModes](data-storage.md#reference-count-tree-and-refmodes)). Therefore, whenever a snapshot is created or reverted to, an additional block referencing the current state is written. It is freed when the unit is saved.

### Operation Retrieval

The goal of each device is to retrieve all operations of all other devices. Operations are always retrieved in-order per peer device (ordered by the distributed clock), without gaps. Thus to keep track of the progress, a device simply has to keep track of the maximum operation retrieved per device. (Stored in the `ReceivedClocks`)

To request operations from a peer, a device sends a list of participant ids / clock pairs, one for each author. The peer responds with all later operations of each author which are stored on the peer, see [Sync Protocol](#sync-protocol).

Retrieved data is written directly to the `OperationList`, so it does not have to be moved when the operation is merged. Until then, the operation has an entry in the `OperationReceiveStates`, mapping its timestamp to one of these states:

- **receiving**: contains the part number and the offset within the part up to which the operation has been retrieved.
- **ready**: the operation is complete and its signature has been verified, but it has not been merged yet.
- **ready, with a required version**: the operation activates a unit version this device does not support, see [Pausing](#pausing). It is merged after an update.

A transfer can be interrupted at any position in any part of an operation. The remaining data is requested from the same or another peer, starting at the position in the receive state. No further operations of a device are retrieved until its incomplete operation has been retrieved completely.

Once an operation is complete, its signature is verified. If it is valid, the operation becomes ready and the maximum retrieved clock value in the `ReceivedClocks` and the clock of the sync unit are updated. Otherwise, the operation is removed and retrieved again.

### Sync Protocol

The protocol `/p2p-sync/unit-sync/1.0.0` retrieves the operations a device is missing. One stream is used per transfer. The messages are protobuf messages, each preceded by its length (4 bytes, big endian).

```mermaid
sequenceDiagram
    participant A as Requesting device
    participant B as Responding device
    A->>B: challenge to prove the profile
    B->>A: proof
    A->>B: SyncRequestProto: unit, progress per author
    B->>A: challenge to prove the profile
    A->>B: proof
    B->>A: SyncStartProto: clocks
    loop missing operations
        B->>A: OperationChunkProto
    end
    B->>A: SyncEndProto
```

1. **Proofs.** Both devices prove that they host a profile which may access the unit, see [Profile Proofs](#profile-proofs). The operations contain private messages and contacts, so nothing is sent to a device which did not prove it. A proof made earlier on the same connection is sufficient. If the requesting device did not host the profile when it was challenged before, it is always challenged again, as the profile could have been imported since.
2. **Request.** It contains the id of the unit, and the progress for each author: the value from the `ReceivedClocks`, and the position within the following operation if it is incomplete. There is at most one per author, as the operations of an author are retrieved in order.
3. **Start.** The responding device answers with its own `ReceivedClocks`, or with a reason for rejection. Both devices also send their `ParticipantId` and the removals they know, see [Removing Lost Devices](#removing-lost-devices).
4. **Operations.** They are sent in the order of their timestamps, all parts in chunks of up to 64 KiB. Only complete, verified operations are sent, whether they are merged or not. Thus a device also forwards the operations of others.
5. **End.** It allows distinguishing a complete transfer from an interrupted one.

#### Avoiding Gaps

Each device always has the operations of an author without gaps, up to the clock value in its `ReceivedClocks`. This has to be preserved by each transfer, even if it is interrupted. A gap would never be closed, as only operations after that clock value are requested. The requesting device cannot detect it either: the clock values of an author are not consecutive, since the clock also advances when operations of other authors are received.

Sending the operations in the order of their timestamps is not sufficient, because the responding device can retrieve operations from a third device while sending. These are newer than the ones it already has of the same author, but not necessarily newer than those of other authors. They can therefore be inserted before the position reached in the log.

For example, device B sends its operations to device A. The operations are shown as author:clock.

| Step                                                                        | Log of B                                          | Sent to A                          |
| --------------------------------------------------------------------------- | ------------------------------------------------- | ---------------------------------- |
| B starts sending                                                            | `C:30` `D:45` `D:50` `D:55`                       |                                    |
| B has sent the operations up to `D:50`                                      | `C:30` `D:45` `D:50` `D:55`                       | `C:30` `D:45` `D:50`               |
| B retrieves two operations of C, who authored `C:40` without knowing `D:45` | `C:30` **`C:40`** `D:45` `D:50` `D:55` **`C:60`** | `C:30` `D:45` `D:50`               |
| B continues after `D:50`                                                    |                                                   | `C:30` `D:45` `D:50` `D:55` `C:60` |

A would receive `C:60` without `C:40`, and set its clock value for C to 60. It would never request `C:40`.

Therefore, the responding device reads its `ReceivedClocks` once at the start, and only sends operations up to these values. In the example, they are 30 for C and 55 for D, so neither `C:40` nor `C:60` is sent. A still has the value 30 for C afterwards, and retrieves both with the next request. All operations up to the values of the start were in the log from the beginning, so none of them can be inserted later.

The values are also sent to the requesting device in the `SyncStartProto`. It rejects operations after them, and reports an error if any of the announced operations is missing at the end.

Sending the operations of one author after the other would avoid the problem as well. However, this requires an additional index, and an interrupted transfer could leave operations without those they build upon, such as the change of a contact without its creation. When ordered by timestamp, these always come first.

#### Incomplete and Invalid Operations

If the position of an incomplete operation does not exist on the responding device, the data received so far cannot be valid. The operation is sent from the beginning.

The requesting device verifies the signature as soon as the operation object is complete. Data parts are only accepted afterwards. Their hashes are calculated while the data arrives, and compared at the end of each part (`DataPartsVerifier`). After an interruption, the data of the current part which has been received before is read once to continue. The device lock is not held while hashing.

Up to 1 MiB is written per transaction, so a larger operation is written in several steps. While it is busy, the requesting device sends a `SyncKeepAliveProto` every five seconds, as either device aborts a transfer after 30 seconds without progress.

If an operation is not valid, or the response does not conform to the protocol, the transfer ends. The valid operations received before are kept. A unit only receives operations from one device at a time.

The classes involved are `SyncProtocol`, `SyncService` for the requesting device, and `SyncResponseService` for the responding device.

### Scheduling

A device retrieves operations from one peer at a time, and cycles through all known peers. For each peer, it retrieves and merges the operations of all units which can be accessed by a profile the peer hosts, see `OperationBasedSyncUnit.supplyingProfiles`. The units of profiles come first. As all operations come from a single peer in the order of their timestamps, an operation always arrives after those it builds upon. Changes also spread through third devices.

There is a pause of one minute between two cycles. The cycle ensures that nothing is missed. To achieve quick updates, a peer is used next, without waiting for the cycle to continue, if

- it was discovered, or connected to this device
- it sent a notification that it has operations which are missing on this device

These peers and those of the cycle take turns, so a peer with many changes does not prevent using the others.

The transfer of a unit other than that of a profile can take long, as it can contain large files. It is interrupted if a peer notifies the device about changes of a profile, and after a minute, so the other peers are used too. The data received so far is kept, and the peer is used again afterwards.

#### Change Notifications

After a local change, and after merging operations of another device, a device notifies all connected peers which prove that they host a profile which may access the unit. Devices which are just being removed are notified too, so they find out soon. It uses the protocol `/p2p-sync/unit-changed/1.0.0`: the `UnitChangedProto` contains the id of the unit and the `ReceivedClocks`, the response is empty.

- Changes are combined for half a second. There is at most one notification per peer in progress. It contains the clocks which caused it, as later changes cause another one.
- Notifications are independent of the cycle, so neither a running transfer nor a slow peer delays them.
- The receiving device compares the clocks with its own. If it is not missing anything, it does nothing. Thus the notifications end once all devices are up to date.
- A notification is only a hint. It contains no operations, and both devices prove that they host the profile when retrieving. If it is lost, the operations are retrieved in the next cycle.

#### Failures

A peer is skipped for one minute if it cannot be reached or a transfer fails. After invalid data, the delay starts at one minute too, but is doubled each time up to one hour. Discovering the peer again, a connection opened by it, or a notification ends the delay early, except after invalid data.

A device can disappear without saying goodbye, for example if it loses the Wi-Fi or the application is killed. It listens on another port after it has been started again.

- **Discovery.** mDNS records remain valid for an hour. If connecting to a discovered peer fails, `Discoverer.verify` asks it to announce itself. If it does not answer within five seconds, it is not known anymore, so it is neither tried again nor considered to be a problem. It is asked again each minute for an hour, as a device which was only asleep does not announce itself when it is back.
- **Connections.** An open connection to such a device looks like any other. If a transfer fails, or the device is found again, the connections to it are checked with a ping and closed if there is no answer within five seconds. If a connection was lost during a transfer, connecting is tried once more immediately.
- **New port.** JmDNS does not report a service again if only its port has changed, so `MDnsDiscovery` observes the changes of its cache.

All of this only depends on answers which earlier versions give as well.

#### Merging

The operations are merged after each transfer, also if it was interrupted, and regularly during long ones: after ten seconds, or five times the duration of the last merge if this is longer, as each merge can apply many later operations again. At most about 200 operations are applied per transaction, so the application can be used in between. If the unit has to be reverted, the state before remains visible until all operations have been applied again. The progress is kept in a snapshot, see `OperationMerger`. If the application is closed meanwhile, the operations are still marked as ready, and merging starts again. Merged messages which have not been delivered yet are delivered by any device hosting the sender.

#### Current Status

"My devices" shows what the device is doing at the moment. `StatusService.syncOverview` combines the state of `SyncAppCtrl` and `PhotoContentAppCtrl` for a profile: the running transfers, which devices of the user are connected, and the problems. Nothing of this is stored.

- A `SyncProblem` tells why nothing can be retrieved from a peer. It remains while trying again, and disappears once this has succeeded, or the peer is not known anymore. A device which is switched off is therefore not a problem. `StatusService.hint` tells about a problem with a device of the user after two minutes.
- A peer only tells which participant it is when it answers a request. A problem before that is listed as the one of an unknown device in the details.

`StatusService.otherDevices` tells for a profile or any other unit whether there are other participants, and whether they can be reached. These are separate states (`OtherDevices.State`): no other device, known devices which are not in the network, devices which are in the network but fail, and connected ones. The participants are known from the unit, also if no peer is in the network. A peer is assigned to its participant by what it has told since the start, or for the devices of the user by the recorded device ID. Somebody else's device which has just joined is recognized by the proof of its profile, until it has told its participant ID. While the unit is not available on this device, only the devices of the user which have recorded it, and the number of peers hosting it are known. `StatusService.syncNow` returns this state together with the other devices it synchronizes with.

`SyncAppCtrl` decides which peer is used next, `SyncNotificationAppCtrl` sends the notifications using the `UnitChangedProtocol`, and `SyncService` retrieves and merges.

#### Currency of the Devices

For each of their devices, the user can see up to when it has received the changes of the others, also if the two never connect to each other. The acknowledgments are not sufficient: they are only authored if something has changed, so a device which synchronizes every minute would look the same as one which is switched off.

Each device keeps a table per profile and unit, see `ReceptionTables`:

> `T[X][Y] = t`: device X has received all operations of this unit which Y had authored when the clock of Y showed `t`.

The tables are not part of the replicated state, and differ between the devices. But each entry is true, although possibly outdated. So tables are merged by using the maximum of each entry. Only times of the same clock are compared this way.

**The own row** is updated as part of each transfer. While reading its clocks, the responding device B sets `T[B][B]` to its current time, and copies its row. Both is done while holding the device lock once. The row is sent in the `SyncStartProto`, once per profile both devices host. If, and only if, the transfer is completed, the requesting device A has everything B had at the start, and merges the row into its own one. The row must not be taken at the end: B can receive operations of a third device in the meantime, which are not sent to A, see [Avoiding Gaps](#avoiding-gaps).

**All tables** of the profiles both devices host are exchanged after retrieving the units, even if this was interrupted. The protocol is `/p2p-sync/reception/1.0.0`: A sends all its tables of a profile, B merges them and answers with all of its own, and A merges those. This includes the tables of units A or B do not have. So they reach all devices, and B knows that A is up to date without having to retrieve anything from it.

- Both devices have to prove the profile. Another member of a folder receives neither rows nor tables, as it must not know which participants are the same device.
- Only entries about the participants in the [units of the devices](#units-of-a-device) are kept. Otherwise, removed devices would be brought back by others. Entries about a device whose units are not known yet arrive again with the next exchange.
- A change of the tables never causes a notification. Otherwise, the devices would notify each other forever.
- Malformed tables are ignored, and a failed exchange does not make the transfers fail.
- The tables are kept in memory. They are written to the `PROFILE` unit, next to its other local data, at most every 10 minutes, and when the network is stopped. After a crash, the entries are only older than necessary.

**Shown to the user** is a combined view, see `ReceptionOverviewService`. `C[X][Y]` is the oldest `T[X][Y]` of all units both X and Y take part in, according to their recorded units. The latest one would hide that some of the data is behind. Units without a time are left out and listed separately, otherwise a new folder would hide everything else. X was last updated at the latest `C[X][Y]` of all others. Times in the future are shown as now.

**Warnings.** The time after which to warn is a setting of the profile (`missingChangesWarningDays`, 0 for never). A pair of devices X and Y causes a warning if `C[X][Y]` is older. If another device is missing the changes of all others, there is a single warning about it instead, and none about its pairs. If nothing is known of a device, there is no warning.

**Photo files** are not part of the units. But the units contain which device [keeps](photos.md#what-a-device-keeps) the photos, and which full files it stores. `MissingPhotosService` derives from this which ones a device keeping all photos is missing, including the recycle bin. They are missing since they were added, or since the device keeps all photos, whichever is later. For other devices, this is as of `T[A][X]` of the local device A. `MissingPhotosAppCtrl` keeps the result, and only determines it again after changes while it is shown.

The times are only informative. They are not signed, and if the clock of a device was ahead and is corrected, they can be wrong until the earlier time is reached. They must never be used to decide what can be deleted. This requires acknowledgments.

### Log Truncation

The operation log is used for two purposes: replaying operations when an earlier one is merged, and supplying other devices with the operations they are missing. An operation can only be removed when it is not needed for either of them.

**Replaying.** The operations of a device have increasing clock values and are retrieved in order. The stable timestamp is the minimum of the `ReceivedClocks` of all active devices: no operation before it can arrive anymore. The history up to there is final, so a snapshot can be created for the stable timestamp, and it is never necessary to revert to an earlier state. Ready operations up to that timestamp have to be merged first.

**Supplying other devices.** The stable timestamp only describes what the local device has received, not what the other devices have. In the following example, the stable timestamp of device A is 5. If A removed its operations up to 5, B could not retrieve 4 and 5 anymore:

| Device | Maximum operation known to A | Operations of A received by that device |
| ------ | ---------------------------- | --------------------------------------- |
| A      | 5                            |                                         |
| B      | 20                           | up to 3                                 |
| C      | 12                           | up to 5                                 |

Therefore, each device regularly authors an `ACKNOWLEDGE` operation, which contains the maximum clock value it has received from each device. An operation can be removed once **every active device has acknowledged it**. In the example, A may only remove its operations up to 3.

This also implies that the operation is not after the stable timestamp: receiving an operation advances the clock of a device, so its acknowledgment always has a higher clock value than the acknowledged operation.

In addition, it answers whether a device can still author operations without knowing a given operation `X`. As the operations of a device are retrieved in order, its acknowledgment of `X` arrives after everything it authored before. Once all active devices have acknowledged `X` and the retrieved operations are merged, all operations authored without knowing `X` are part of the state. This is used to remove data which concurrent operations might refer to, see [Drafts](messages.md#drafts).

- A device only authors an acknowledgment if it received operations other than acknowledgments since the last one. Otherwise, the devices would acknowledge each other's acknowledgments forever.
- Acknowledgments also advance the stable timestamp if a device does not author any other operations.
- A device which is offline blocks the truncation until it returns or [is removed](#removing-lost-devices).
- A joining device has to be added to the active devices before it receives the snapshot, so no operations it needs are removed.

For the acknowledgments see [Participants of a Unit](#participants-of-a-unit).

**Removing operations.** One minute after a change, together with the acknowledgments, each device removes the operations which are not after the [base snapshot](#snapshots) and have been acknowledged by all active devices and those being removed, except by their author and the device itself. This is done in steps of 200 operations, so the device is not blocked for long. The content of a deleted message is freed with the operation which added it. If there is only a single device, all operations are removed.

The space is not freed at the same time on all devices. The base snapshot of a device which has acknowledged last is the one before its own acknowledgment, as the others do not acknowledge this one. If the acknowledgment causes data to be removed from the state, such as the files of a deleted draft, the snapshot still references the data until another device has authored something.

**Missing operations.** For each author, a device stores the clock of the last operation removed (`TruncatedClocks`). After joining, these are the clocks of the last operations contained in the snapshot, as the device never had the operations contained in it. If a device requests operations which are not available anymore, the request is rejected with `SYNC_TRUNCATED`. Sending only the later ones would leave a gap.

- An active device can retrieve the operations from another device: at least their author still has them, as the requesting device has not acknowledged them.
- A device which has just joined never misses a removed operation, see [Join Protocol](#join-protocol). But it does not have the operations contained in its snapshot, and rejects requests for them.

**While sending.** Truncation does not have to wait until operations have been sent. The device lock is released in between, but the operations sent are those missing on the other device, which has therefore not acknowledged them.

## Versions

**Not released yet:** this applies from the first release. Until then, formats can be changed without compatibility, see the section "Versions" in [AGENTS.md](../AGENTS.md).

The devices of a unit are not updated at the same time. Nevertheless, all of them have to arrive at the same state. There are these versions:

| Version             | Scope         | Describes                                                                       | Defined by                      |
| ------------------- | ------------- | ------------------------------------------------------------------------------- | ------------------------------- |
| file format version | `device.db`   | the structure of the file, see [Data Storage](data-storage.md)                  | `DataStorage.FORMAT_VERSION`    |
| state format        | type of unit  | how the state of a unit is stored, and sent to joining devices                  | `SyncUnitType.stateFormat`      |
| supported version   | type of unit  | the latest unit version the application supports                                | `SyncUnitType.supportedVersion` |
| unit version        | unit          | which operations can be used, and by which rules they are applied               | the replicated state            |

The file and state formats only matter for a single device and for joining. They can be changed without waiting for other devices. The unit version is the same on all devices at the same position of the operations. An updated device continues to use the previous one until the next one is active.

The versions of message attachments are independent of these, see [Messages](messages.md).

### Activating a Version

**Announcing.** The `PARTICIPANT_ADD` contains the version supported by the new device. After an update, a device records a `PARTICIPANT_VERSION` when it is started. The state contains the version of each participant.

**Automatic activation.** After an operation which changes the participants or their versions, the unit version is set to the highest one supported by all participants which are active or being removed. It never decreases. As this only depends on the state, it happens at the same position on all devices. An operation arriving later must not undo it:

- A `PARTICIPANT_ADD` has no effect if the new participant supports a lower version than its author has announced.
- An outdated device counts until its removal is completed, as its operations can still arrive.

There is no time limit for devices which are not used anymore. They have to be removed by the user.

**Activation by the user.** A `VERSION_ACTIVATE` activates a version supported by its author, although other devices do not support it. Only the owner of a profile or photo library, and the managers of a shared folder or album can do this. The devices which do not support it [pause](#pausing). Both apps have the texts and the confirmation for this (`StatusService.versionAvailability`), but no user interface offers it yet, as there is no function requiring a later version. The format of this operation must never change, as outdated devices have to read it.

See `ParticipantStore.updateUnitVersion`.

### Applying Operations of Other Versions

An operation is applied by the rules of the unit version at its position, also if it was authored concurrently by a device which did not know about the activation. If a version has to change the content of the state, this happens at the activation (`versionActivated`).

Each operation contains the unit version when it was authored, which determines its format. It is omitted for version 1. An operation whose version is later than the unit version at its position has no effect. This only happens if the author does not adhere to the protocol.

Before an operation is applied, it is converted to the latest format in memory, step by step from version to version (`OperationBasedSyncUnit.convertOperation`). The stores therefore only have to support the latest format.

- The stored operation is never changed, as it is signed and sent to other devices.
- The conversion only depends on the operation and the unit version at its position. If a rule has changed, the converted operation states which one applies. Thus an updated device gets the same result as an outdated one until the new version is active.
- The data parts remain the same.
- If an operation contains something which only exists in a later version than the one it was authored for, the conversion removes it. This only happens if the author does not adhere to the protocol.
- New operations are recorded in the format of the current unit version. Functions which require a later one are not available until then.

### Pausing

A device pauses the unit if a `VERSION_ACTIVATE` it does not support has an effect (`OperationBasedSyncUnit.isPaused`). Whether the author may activate the version is decided by the rules before the activation, which the device knows. An activation by anybody else is ignored.

- The author is checked when merging the operation, as the members at its position are only known then. The transfer therefore ends after receiving such an operation (`MERGE_REQUIRED`), and continues after the merge if the unit is not paused.
- The operation is kept in the log, but not merged (`requiredVersion` in the `OperationReceiveStateProto`). The later ones are not received from any device, even changes the device would understand: an incomplete state could mislead the user. The transfer ends with `UPDATE_REQUIRED`, which is not a failure of the peer.
- An earlier operation can arrive later and change the result, for example if the author was not a manager anymore. The activation is checked again whenever such an operation is merged. This can end the pause, or pause the unit although it has already merged later operations.
- The base snapshot remains before the activation, so everything after it can be replayed.
- Its own changes are still recorded and sent. Other units are not affected.
- Nothing is deleted based on what other devices have, as this is not known anymore: no originals are removed from the gallery, and photos are not removed from the recycle bin or from this device.
- After the update, the activation is merged, which replays the own changes made since. The missing operations are received as usual. The others keep them, as they have not been acknowledged. Until then, their logs grow, and the removal of a lost device is not completed.

### Joining with Different Versions

- The `JoinRequestProto` contains the supported version and state format of the new device, and the `JoinStartProto` the unit version and state format of the snapshot.
- A new device is rejected with `SYNC_UPDATE_REQUIRED` if it does not support the state format, the unit version, or the version announced by the supplier, whose `PARTICIPANT_ADD` would have no effect. This happens before adding the participant, which would otherwise block the log truncation.
- The new device converts a snapshot with an earlier state format before using it. There is only one format up to now.
- The responding device also sends its requirements (`UnitRequirementProto`) with each answer. If a device has been removed and does not meet them, it would lose its data without being able to join again. It is therefore [excluded](#excluded-devices) until it is updated, which also applies to the data of a profile: the data can be read, but not changed.

### Changing Something

| Change                                                                               | What to do                                                                   |
| ------------------------------------------------------------------------------------ | ---------------------------------------------------------------------------- |
| a new operation or field, or another result of an existing operation                  | increase `supportedVersion`, convert earlier operations, only use it once the unit version is high enough |
| other trees, keys or values of the state with the same meaning                        | increase `stateFormat`, and migrate earlier files and snapshots               |
| the structure of the file outside of the units                                        | increase `FORMAT_VERSION`, and migrate earlier files                          |
| another attachment of a message                                                       | a new kind or version of the attachment, see [Messages](messages.md)          |
| a protocol                                                                            | add optional fields. Incompatible changes get a new protocol ID               |

An optional field which an outdated device ignores also changes the result of an operation, so it needs a new unit version.

## Known Limitations

- A manager with a modified application can pause the devices of the other members by activating a version which does not exist. They can also remove all files and members.
- If a manager activates a version while another one withdraws their role, the activation can turn out to have no effect. The changes made with the activated version until then have no effect either.
- If a manager removes a profile before knowing all devices of the shared folder, the removal can be completed without the missing ones. If one of these has removed the manager before, the excluded device has already dropped its history and remains excluded. It joins again after the profile has been removed and invited again.
- If two devices of a profile receive the same message before synchronizing, each issues a receipt with its own receive time. The earlier operation determines the time shown.
- Everybody who has the access key can author any operation, also in the name of another device. This cannot be prevented by synchronization.
- A profile which has been removed from a shared folder can author operations with an earlier timestamp than the removal, using a modified application. They are accepted until all devices have confirmed the removal.
- A slow peer delays retrieving from the others: a peer which cannot be reached for up to 10 seconds each minute as long as it is announced in the network, one which stopped responding for up to 30 seconds, and a large transfer until it is complete.
- If an author is new to a device, or authors an operation after a long time, the responding device examines a large part of the log to find the operations. Only the timestamps are read.
- If all other devices hosting a profile are lost, joining never completes.
- A device which has been added but never completes joining blocks truncation until it is removed.
- If two groups of devices have completely removed each other, one of them has to join the other. The changes made on its side since then are lost. The same applies to a device which has removed all others by mistake.
- If a removed device returns, the changes to the data of a profile no other device has received are lost without asking. This includes messages it has received: the sender already has the receipt, and does not send them again.
- A device which joins again after it was removed gets the host name as its name again.
- Changes of a lost device which only another lost device has received are lost.
- Restoring an old copy of `device.db` can lead to duplicate timestamps, as the device has forgotten its latest operations. After truncation, it can also be missing operations which no other device has anymore.
