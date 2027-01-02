# Backup Devices

**Status:** draft, nothing is implemented. See [Open Questions](#open-questions).

A **backup device** keeps an encrypted copy of the sync units of a user. It is not trusted: whoever controls it can neither read nor change the data.

## Terms

| Term in the code | In the apps                                                                      |
| ---------------- | -------------------------------------------------------------------------------- |
| backup device    | backup device: "Keeps an encrypted copy of your data. It cannot read or change it." |
| encrypted copy   | encrypted copy                                                                   |
| restore          | restore: get your data back from a backup device                                 |
| unit key         | –                                                                                |
| backup key       | –                                                                                |

## What a Backup Device Is

- It does not host a profile, and never gets an access key or a unit key.
- It is not a participant. It authors no operations and no acknowledgments, so it never delays the [log truncation](core-concepts.md#log-truncation).
- It cannot apply operations. It only stores what the other devices send, and returns it.

## Keys

### Unit Key

Each sync unit has a symmetric **unit key**, which is part of its state. Everything sent to a backup device is encrypted and authenticated with it (AEAD).

After a member of a shared folder or an album is removed, a new key is used for new data. The earlier ones are kept to read old data, and each encrypted record names its key. The removed member can still read what it could read before.

For restoring without any other device, the backup device also stores the unit keys, encrypted for each profile with access. The access key is sufficient to decrypt them. For other members, this needs an encryption key, derived from their access key, whose public part they publish in the unit.

### Backup Key

Each participant gets an additional key pair for its backup devices:

- The public key is part of the participant in the state of the unit.
- The private key is given to the backup devices which the participant adds.
- A backup device proves with it that it may receive the encrypted data. The proof is bound to the connection, like a [profile proof](core-concepts.md#profile-proofs).
- It gives no access to the content.

If the participant leaves or is removed, its backup key becomes invalid. Removing a single backup device requires a new key pair, which is given to the remaining ones.

## Stored Data

Devices keep working with unencrypted operations and state. They encrypt when sending to a backup device. Thus the local storage, the existing signatures and [copying blobs](data-storage.md#copying-blobs) stay as they are.

The backup device stores for each unit:

- **Operation records**: one encrypted operation each, with all its parts. The timestamp is not encrypted, so the devices can request the missing ones as in the [Sync Protocol](core-concepts.md#sync-protocol).
- **Snapshot records**: the encrypted state, with the clock of each author it contains, as in the [Join Protocol](core-concepts.md#join-protocol). It is signed by the profile of the uploading device.
- **Content records**: large data, such as files and photos, encrypted and stored once. Operations and snapshots refer to them. Their id is a keyed hash, so the backup device cannot test whether it has a known file.

Full devices remove old operations, and a new device cannot be restored from the operations alone. Therefore, a device uploads a new snapshot from time to time. Afterwards, the backup device can delete the operation records and earlier snapshots it covers, and content which is not referenced anymore. As content is stored separately, a snapshot only contains the small data.

## Restoring

1. The user imports the profile with the access key, on a device which can reach the backup device.
2. The device proves to host the profile, and receives the unit keys, the latest snapshot and the operation records after it.
3. It decrypts them, and verifies the authentication and the signatures.
4. It adds itself as a new participant.

Step 4 is new: at the moment, only an active participant can add another one.

The restored device gets a new backup key. The participants of the lost devices have to be removed, as they would never acknowledge anything.

## Security

| A backup device ...                        | Outcome                                                        |
| ------------------------------------------ | -------------------------------------------------------------- |
| reads the data                             | not possible without the unit key                              |
| changes or creates data                    | detected by the authentication and the signatures              |
| deletes or withholds data                  | possible. Only further copies help                             |
| returns an older state                     | possible, and not detected if no other device is available     |
| observes metadata                          | possible: ids of units, profiles and participants, clocks, sizes and times |

## Compatibility

- The unit keys and backup keys are new operations, so `SyncUnitType.supportedVersion` increases.
- Communicating with backup devices uses new protocol ids. Existing protocols are not changed.

## Open Questions

1. **Backup key per participant or per profile?** Per participant, a backup device loses its access when the device which added it is lost and removed, although this is when it is needed. A key per profile would avoid this.
2. **Is a separate key pair needed?** A backup device already authenticates with its device key. The unit could list the ids of the backup devices instead. This is simpler, and a single device can be removed.
3. **Who may upload?** The backup device cannot read the members of a unit. It has to be told which devices or profiles may store and delete records, and how much.
4. **Shared folders:** may each member add backup devices without the consent of the managers?
5. **"Backed up":** does a backup device count, once it has the full files?
