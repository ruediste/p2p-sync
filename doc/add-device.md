# Adding a Device

A profile is used on another device by transferring its access key. There are three ways:

- **By PIN**, over the local network: neither a file nor a camera is needed. Described here.
- **By QR code**: a phone scans the access key shown on the existing device.
- **By file**: the access key is exported and imported.

The access key gives full access to the profile, forever. The security review below was written
before the implementation, as required by the [UX Concept](ux/concept.md#add-a-device).

## Sequence

The **new device** receives the access key, the **existing device** sends it.

```mermaid
sequenceDiagram
    actor User
    participant N as New device
    participant E as Existing device
    User->>N: Use my existing profile
    User->>E: Add a device
    E->>N: Are you waiting? (asked of all devices found)
    N->>E: Yes, "Computer at home"
    User->>E: selects "Computer at home"
    E->>N: start
    N->>E: ready
    E->>User: shows the PIN
    User->>N: enters the PIN
    N->>E: J-PAKE round 1
    E->>N: J-PAKE round 1
    N->>E: J-PAKE round 2
    E->>N: J-PAKE round 2
    N->>E: key confirmation
    Note over E: verifies that the PIN was entered
    E->>N: key confirmation and access key
    Note over N: verifies the existing device,<br/>then imports the access key
    N->>E: imported
```

If the key confirmation of the new device is wrong, the existing one answers with the number of
remaining entries, and the user can enter the PIN again. Each entry runs a new key exchange with
the same PIN.

The new device then joins the profile like after importing a file, see
[Core Concepts](core-concepts.md).

## Protocols

| Protocol                            | Purpose                                                                   |
| ----------------------------------- | ------------------------------------------------------------------------- |
| `/p2p-sync/waiting-device/1.0.0`    | one request per stream: is the device waiting, and what is its name       |
| `/p2p-sync/add-device/1.0.0`        | one stream per PIN, opened by the existing device                         |

Both use the encrypted connection between the devices. Each protobuf message is preceded by its
length.

## Security Review

### What Is Protected

The access key, and that a profile exists on a device at all. The new device must not import the
access key of somebody else either, as the user would then write messages in a profile which others
can read.

### Attackers

Anybody in the same network. They can connect to all devices, pretend to be waiting, choose any device
name, and use as many device keys as they like. They can stay between the devices, if they manage to
be selected in the list. They cannot read the PIN on the screen of the existing device.

An attacker who sees the screen, controls one of the devices, or convinces the user to enter the PIN
elsewhere is not covered. The existing device therefore tells that the PIN is only meant for own
devices.

### Threats and Measures

| Threat                                                     | Measure                                                                                                                                                                                                                                                                                                                                             |
| ---------------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Reading the access key in transit                          | The connection is encrypted and authenticated by the device keys (Noise)                                                                                                                                                                                                                                                                            |
| The user selects the device of an attacker                 | The access key is only sent once the device has shown that it knows the PIN, which was entered on the right device. The attacker has to guess                                                                                                                                                                                                      |
| Guessing the PIN                                           | It has 6 random digits (`SecureRandom`), and at most 3 entries are possible: the chance is 3 in 1,000,000. The entry is counted at the beginning of the exchange, so aborting it does not help. Afterwards the user has to start again, and gets a new PIN                                                                                       |
| Trying many PINs over time                                 | Each PIN requires that the user selects the device again. It is valid for 5 minutes, for a single attempt                                                                                                                                                                                                                                           |
| Finding out the PIN offline                                | The PIN is never sent, nor its hash. It is the password of J-PAKE ([RFC 8236](https://www.rfc-editor.org/rfc/rfc8236)), a password-authenticated key exchange: what is sent reveals whether one single guess was right, and nothing else                                                                                                         |
| A device in between forwards the messages of both sides    | The password contains the channel binding of the connection, the hash of its Noise handshake. The two connections of the attacker differ in it, so the exchange fails even though the PIN is right. The identities in the exchange are the peer IDs seen by each device itself, together with the role                                         |
| Reflecting the messages of a device back to it             | The roles are part of the identities, and J-PAKE rejects equal identities and values                                                                                                                                                                                                                                                                 |
| The new device gets the access key of somebody else        | It only imports the key after verifying that the existing device knows the PIN too. An attacker contacting the new device can test one PIN per entry of the user, and the new device stops after 3 wrong entries, regardless of the number of devices contacting it                                                                             |
| Learning something about the profile                       | Until the PIN is verified, the existing device only sends "start" and the exchange. Neither the name nor the ID of the profile nor the name of the device is sent                                                                                                                                                                                  |
| Learning which devices are there                           | A device only answers with its name while the user has selected "Use my existing profile" there. This is necessary to find it, and visible for everybody in the network during this time                                                                                                                                                            |
| Misleading names                                           | The name of the new device is chosen by it. It is only used to select the device, not to trust it. Its length is limited and control characters are removed                                                                                                                                                                                        |
| Overloading a device                                       | The new device handles one existing device at a time, and only while the user is waiting. The size of all values is checked before calculating with them. The size of the queue is limited                                                                                                                                                         |
| Blocking the new device by connecting to it first          | Possible for somebody in the same network, like disturbing the network itself. Nothing is disclosed. The user can start again, or use the QR code or the file                                                                                                                                                                                     |
| The PIN remains visible                                    | It is only in memory, is never logged, and is removed from the screen when the attempt ends                                                                                                                                                                                                                                                         |

### Choice of the Key Exchange

- J-PAKE needs no fixed relation of the groups' generators, no conversion of the password to a point,
  and has a security proof. Both devices learn whether the PIN was the same.
- The implementation is the one of [Bouncy Castle](https://www.bouncycastle.org/), which the Android app
  uses anyway. It also verifies the zero-knowledge proofs and that the values are in the right subgroup.
  Its variant with elliptic curves is not used, as it does not allow creating the received payloads.
- The group is the 3072-bit one of NIST, the hash function SHA-256.
- The order of the key confirmations is chosen: the new device confirms first. Otherwise, a device which
  does not know the PIN could test a guess without the existing device noticing it.

### Remaining Risks

- With a chance of 3 in 1,000,000 per attempt of the user, an attacker who is selected gets the access
  key. As for a PIN of a bank card, this is accepted.
- Once a device has the access key, it cannot be taken away. Removing a device only stops the
  synchronization with it.

## Classes

The classes are in the package `adddevice`.

- `AddDeviceAppCtrl` is the state of the existing device: it finds the devices waiting, creates the PIN,
  and ends the attempt.
- `NewDeviceAppCtrl` is the state of the new device: whether it is waiting, and the entries of the user.
- `PinExchange` runs the key exchange for a single entry.
- `AddDevicePage` and `UseExistingPage` are the pages of the desktop, `AddDeviceScreen.kt` contains the
  screens of the app. The devices can be found and add others only while these are shown.
- `AddDeviceProtocol` and `WaitingDeviceProtocol` are the network protocols, `AddDeviceChannel` the
  stream of an attempt.
