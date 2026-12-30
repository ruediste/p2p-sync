# Concept

Based on the [review](review-2026-12.md). **Status:** the terms, the navigation, conversations, sending the name and adding a device by PIN are [decided](README.md#decisions). The sketches and texts are drafts. All of it is implemented, except for the photos. Adding a device is described in [Adding a Device](../add-device.md).

## Terms

The code and the technical documentation use the same terms as both apps, so nobody has to translate between them. The apps leave out what is not needed, or describe it with a phrase.

| Term in the code         | In the apps                                              |
| ------------------------ | -------------------------------------------------------- |
| device                   | device ("this phone", "this computer")                   |
| profile                  | profile. Mostly not needed: "you", "your devices"        |
| profile name             | your name                                                |
| profile ID               | contact code. The digits are in the details              |
| access key               | access key: "gives full access to your profile"          |
| import a profile         | use your existing profile on this device                 |
| outbox, not delivered    | waiting for Ben's device                                 |
| no other device found    | none of your other devices can be reached                |
| viewer, editor, manager  | can view, can change, can change and invite              |
| add files, save a copy   | add files, save a copy                                   |
| shared folder, directory | shared folder, folder                                    |

These terms differ on purpose:

- **User** is the person using the app, in comments and the documentation.
- **Peer and key pair** are terms of the network protocol libp2p.
- **Participant, author and sync unit** have a precise meaning, see [Core Concepts](../core-concepts.md), and do not appear in the apps.
- **Directory** is used in the code, as "folder" would be confused with shared folders.
- **Contact code** contains the ID and the name. It is not another name for the `ProfileId`.

## Navigation

| Now      | Proposed       | Contents                                                             |
| -------- | -------------- | -------------------------------------------------------------------- |
| Messages | **Messages**   | start page: the conversations, the status and the next steps         |
| Contacts | **Contacts**   | "Add contact" with the own code and the scanner                      |
| –        | **Photos**     | backup and albums, as soon as they exist                             |
| Folders  | **Folders**    | list of folders, then the files. Members and devices are one step away |
| Users    | **My devices** | is the data protected, the devices, "Add a device", permissions      |
| Sync     |                | part of _My devices_, the technical part in its details              |
| Overview |                | removed, replaced by the status on the start page                    |

Other profiles, the background interval, the licenses and the technical details are in the settings, which are reached from _My devices_.

## Status

One line at the top of the main pages, only if there is something to do or to know. The most important one wins:

| Situation                        | Text                                                            | Action         |
| -------------------------------- | --------------------------------------------------------------- | -------------- |
| no Wi-Fi                         | No Wi-Fi. New messages arrive as soon as you are connected.     | –              |
| permission is missing            | Messages only arrive while the app is open.                     | Change this    |
| single device                    | Your data is only on this phone.                                | Add a device   |
| other device not seen for a week | Your computer was last up to date on 12 December.               | Show devices   |

## Sketches

### Add a Contact

```text
┌──────────────────────────────┐
│ ←  Add contact               │
│                              │
│   Let your contact scan this │
│        ┌──────────┐          │
│        │ QR code  │          │
│        └──────────┘          │
│            Carla             │
│  This code is not secret.    │
│                              │
│ [ Scan the code of others ]  │
│ [ Send my code ]             │
└──────────────────────────────┘
```

The code contains the ID and the name.

### Conversations

Conversations replace inbox, drafts, outbox and sent.

```text
┌──────────────────────────────┐   ┌──────────────────────────────┐
│ Messages                     │   │ ←  Ben                       │
│                              │   │                              │
│ Ben                    17:36 │   │ Hi Ben, here is the photo    │
│   You: Still there?  waiting │   │ [ photo ]                    │
│                              │   │            17:33  delivered  │
│ Carla (not in contacts)    1 │   │                              │
│   Hello                17:35 │   │ Still there?                 │
│                              │   │   waiting for Ben's device   │
│ Anna                  Monday │   │                              │
│   Draft: See you on          │   │ [ + ] Message…      [ Send ] │
│                [ + New ]     │   │                              │
└──────────────────────────────┘   └──────────────────────────────┘
```

- There is one conversation per person, identified by the profile ID. The latest one is at the top.
- **State:** each sent message is either waiting or delivered. The reason and the next attempt are in the details of the message.
- **Name:** it is sent with each message. The name in the contacts takes precedence. For anybody else, the name is marked with "not in contacts", as everybody can choose any name. "Add to contacts" is offered in the conversation.
- **Drafts:** a conversation has at most one draft, which is shown in the input field.
- **Invitations** to folders appear in the conversation, with "Join folder" and "Not now".
- The conversations and their messages are loaded in pages, never completely.

### Add a Device

Transfers the access key to a new device in the same network, without a file or a camera. A PIN ensures that the key is sent to the right device.

```text
 New device (receives)               Existing device (sends)
┌──────────────────────────────┐    ┌──────────────────────────────┐
│ Use my existing profile      │    │ Add a device                 │
│                              │    │                              │
│ On your other device, select │    │ Found: "Computer at home"    │
│ "Add a device".              │    │ Enter this PIN there:        │
│                              │    │                              │
│ PIN: [ _ _ _  _ _ _ ]        │    │          482 915             │
│                              │    │                              │
│ [ Continue ]                 │    │ Only do this with your own   │
│                              │    │ devices.          [ Cancel ] │
└──────────────────────────────┘    └──────────────────────────────┘
```

1. On the new device, the user selects "Use my existing profile". It can then be found in the network.
2. On the existing device, the user selects "Add a device", and the new device from the list. The existing device shows a PIN.
3. The user enters the PIN on the new device.
4. **Only after the existing device has verified the PIN does it send the key.** Both devices then show that it worked, and the new one starts downloading the data.

Requirements, to be checked in a security review before the implementation:

- The PIN is random, only valid for this attempt, and expires after a few minutes.
- After a few wrong entries, the attempt ends and a new PIN is needed.
- The PIN is never sent, and nothing is sent from which it could be guessed offline, such as its hash. A password-authenticated key exchange (PAKE) provides this.
- The verification is bound to the encrypted connection, so that a device in between cannot forward it.
- Without a verified PIN, the existing device sends nothing about the profile, not even the name.

The QR code remains as a faster way to add a phone, and the exported file for technical users, in the details.

### My Devices

```text
┌──────────────────────────────┐
│ My devices                   │
│                              │
│ ✓ Your data is on 2 devices  │
│                              │
│  This phone                  │
│  Computer at home            │
│    up to date, 5 minutes ago │
│                              │
│ [ Add a device ]             │
│                              │
│ Access and permissions     > │
│ Details                    > │
└──────────────────────────────┘
```

_Details_ contains what technical users need: profile ID, device names and IDs, connections, last windows, and errors.

## Photos

Decided: the backup keeps photos which are deleted on the phone.

### Behavior

- **Backup:** the user switches it on once, and chooses the albums of the phone. New photos follow automatically.
- **Private:** the backup is only on the own devices. An album is a selection which is shared with others.
- **State:** each photo shows whether it is only on this phone, or backed up as well. A photo counts as backed up once another device has confirmed it.
- **Two different actions:** "Remove from this phone" is only offered for photos which are backed up. "Delete everywhere" asks for a confirmation.
- **No waste:** a photo must not use the space on the phone twice.

### Backup and Photos

```text
┌──────────────────────────────┐
│ Photos                       │
│ [ All ]  [ Albums ]          │
│                              │
│ ↑ 34 of 2,310 not backed up  │
│   Continues at home          │
│                              │
│ December                     │
│ ▣ ▣ ▣ ▣↑                     │
│ ▣ ▣ ▣ ▣                      │
│ ▣ = photo   ↑ = not backed up │
└──────────────────────────────┘
```

### Free Up Space

```text
┌──────────────────────────────┐
│ ←  Free up space             │
│                              │
│ 1,950 photos are safe on     │
│ "Computer at home".          │
│                              │
│ Removing them here frees     │
│ 8.2 GB. You then have only   │
│ one copy of them.            │
│                              │
│ [ Remove from this phone ]   │
│ 34 photos are not backed up  │
│ and stay here.               │
└──────────────────────────────┘
```

### To Be Clarified

- Which permission for the photos is acceptable for Google Play, and whether the backup works with the Android versions supported.
- How photos are stored: one folder with a structure by month, or a format of its own with previews.
- How previews reach a phone which does not have the photos.
- Whether large backups fit into the sync windows, or only run while charging.
- How others see photos in an album if they only have a phone with little space.

## To Be Clarified in the Design

- How existing messages of a person who changes the profile are shown, as they then have another profile ID.
- What happens to several drafts for the same person, which are possible today.
- Whether deleting an entire conversation is needed.
