# Nomenclature Review January 2027

Compares the code, both apps, the documentation, the web page and the open issues with the [terms of the concept](concept.md#terms), see [#19](https://github.com/ruediste/p2p-sync/issues/19). **Status:** approved and implemented completely. "Now" describes the state before.

## Summary

The big change is complete: _user_ for a profile, _node_ for a device, _inbox_ and _outbox_ do not appear in the apps anymore, and _node_ in the code only means the nodes of a B-tree. What remains:

1. **The apps** still use a few technical words, and the desktop and Android name some things differently.
2. **The code** has two ambiguous names: `SharedFolder…` is also used for albums, and _blocked_ means both a person and a device after an error.
3. **The concept** does not define the terms of the photos and of deleting, which were added later.
4. **Three open issues** use the old terms.

## Texts of the Apps

Small changes of texts, also in the tests which look for them.

| No. | Now | Proposed | Reason |
| --- | --- | --- | --- |
| A1 | "Your messages and your **identity** will be lost", "restore the identity" (both apps, and `index.md` and `delete.md` of the web page) | "Your messages and your **profile** will be lost", "restore the profile" | The apps never explain what an identity is |
| A2 | "removed from the **photo library**", "Nothing is added to your **library**" (both apps) | "removed from **your photos**", "Nothing is added to your photos" | The page is called _Photos_, and the album function "Save to my photos" |
| A3 | Desktop: "The photos of the **current profile**. They are the same on all devices **of the profile**", the same for folders | "They are the same on **all your devices**", as on Android | The concept avoids _profile_ where "you" is enough. The pages of the profiles keep it |
| A4 | Desktop: 24 texts with "this **device**", 13 with "this **computer**" | always "this **computer**" | Concept: "this phone", "this computer" |
| A5 | Desktop: "**p2p-sync**" in the window, the menu and the texts | "**P2P Sync**" | Name of the app on Android and on the web page. The project, the packages and the files remain `p2p-sync` |
| A6 | Desktop: "**Import** …" for photos. Android: "**Add** photos" | "**Add** photos …" | Same function. Also matches "Add files". In the code, _import_ remains |
| A7 | State of a device: "Last **confirmed changes**" (desktop), "Last **up to date**" (Android) | "Last up to date" | Also used by the page _My devices_. Later replaced by "Last updated" for the own devices, see [My Devices](concept.md#my-devices). Only remains for the devices of other members of a folder |
| A8 | "Replace **copy**" (desktop, albums), "Replace the **files**" (folders on Android) | "Replace the files", "Replace the photos" | "Save a copy" means something else, and is recommended in the same dialog |
| A9 | "The message is sent when a device of the **recipient** is found" | "The message is sent when a device of **Ben** is found" | The conversation says "waiting for Ben's device" |
| A10 | Blocking: "Existing messages and shared **folders** remain" | "… shared folders **and albums** remain" | Albums remain too |
| A11 | Desktop, inviting: "add the **profile** to your contacts first" | "add their **contact code** to your contacts first", as on Android | A profile cannot be added |
| A12 | "**Import** file" (Android), "Import access key …" (desktop) | "Use the file with the access key …" | Concept: _import a profile_ is "use your existing profile" |

## Code

| No. | Now | Proposed | Size |
| --- | --- | --- | --- |
| B1 | `SharedFolderRole`, `SharedFolderMember`, `SharedFolderMemberStore`, `SharedFolderInvite`, `SharedFolderListStore`, `SharedFolderInfo`, `SharedFolderProfiles` and `SharedFolderMembersPanel` are also used for albums | `SharedUnitRole`, `SharedUnitMember` and so on, like `SharedUnitType` and `SharedUnitService`. Also `SharedSyncUnit`, and the protobuf messages used by both. The noun becomes _invitation_ as in the apps: `SharedUnitInvitation` | The largest change: about 300 uses of these classes, `SharedFolderRole` alone is used in 19 files. Mechanical |
| B2 | These classes are in the package `folder`, and `photo` depends on it | New package `sharing` for them. `folder` only contains files and folders | Together with B1 |
| B3 | `Device.blocked`, `Device.blockedBy()` and `DeviceBlockedException`: nothing can be saved after an error. `BlockedStore`, `BlockActions`: blocked people | `Device.halted`, `Device.haltedBy()`, `DeviceHaltedException`. _Blocked_ then only refers to people. Also the names of the texts and of the component `deviceBlocked` | 50 files, mostly single calls of `blockedBy()` |

What is stored and exchanged does not change, as protobuf does not store the names of messages and fields.

## Documentation

| No. | Now | Proposed |
| --- | --- | --- |
| C1 | `relays.md`: "profile **credential**" | "access key" |
| C2 | "SyncUnit" in running text, on about 30 lines, besides "sync unit" | "sync unit". `SyncUnit` only for the class |
| C3 | Manual tests: "device **peer identity**", "device peer ID" | "`PeerId` of the device" |
| C4 | `concept.md`: "All of it is implemented, except for the photos" | The photos are implemented too |
| C5 | The table of the terms does not contain the following ones | Add them |

Terms to add to the concept. They describe how the words are mostly used already:

| Term in the code | In the apps | Meaning |
| --- | --- | --- |
| contact, member, recipient, sender | contact, member, otherwise the name or "person" | A _person_ is anybody, a _contact_ is in the contacts, a _member_ takes part in a folder or an album |
| photo library | your photos | The photos of a profile |
| original | original | The file in the gallery, or the added file on the computer |
| full file | "full quality" | What is backed up and shared |
| thumbnail, display preview | –, preview | Always on all devices, or downloaded on request |
| import | add | Copying a photo from the gallery or a file |
| keep, pass on | keep, pass on | Whether a device stores the full files permanently |
| backed up | backed up | Two devices store the photo |
| sync window | "in the background" | When phones connect while the app is not used |
| computer, desktop | computer | _Computer_ is the device, _desktop_ the application and its module |
| delete | delete | The content disappears on all devices. Photos can be restored from the recycle bin for 30 days |
| remove | remove | Something is taken out of a place, and can still exist elsewhere: a device, a member, a profile from a device, an original from the gallery |
| leave | remove | A device or a profile does not take part in a sync unit anymore |
| purge | delete for good | After this, a photo cannot be restored |
| discard | – | Received data is not used, for example messages of blocked people |

"Remove folder" and "Remove album" are consistent with this, as the other members keep them. If there are none, the dialogs already say that the files are lost.

## Open Issues

| No. | Issue | Now | Proposed |
| --- | --- | --- | --- |
| D1 | [#12](https://github.com/ruediste/p2p-sync/issues/12) | "node.db" in the title and the text, "nodes with different versions" | "device.db", "devices with different versions" |
| D2 | [#8](https://github.com/ruediste/p2p-sync/issues/8) | "Create a user", "the node is blocked", "Provoke a blocked node" | "Create a profile", "the device is halted" (see B3), "Provoke an error while saving" |
| D3 | [#7](https://github.com/ruediste/p2p-sync/issues/7) | "The page _Sync_ shows the last windows" | "_My devices_ > _Access and permissions_". The explanation in [#13](https://github.com/ruediste/p2p-sync/issues/13) is then not needed anymore |

The other open issues use the current terms.

## Not to Be Changed

- **Peer, key pair, participant, author, sync unit:** have a precise meaning and do not appear in the apps, see the [concept](concept.md#terms).
- **Inbox and outbox** in the code and in `messages.md`: these are the parts of the stored state. The apps only show conversations.
- **User** in comments: always the person using the app.
- **Access key** and **private key:** the access key is the key pair of a profile, and the private key a part of it.
- **Directory** in the code, "folder" in the apps.
- **Host:** a device hosts a profile. Only used in the code and the documentation.
- **Library** for software, such as libheif: clear from the context.
- **Review of December 2026:** describes the state at that time.

## Order

1. A, C and D: texts only, can be done together.
2. B3.
3. B1 and B2 in a separate commit, which only renames and moves. Other changes should not be in progress at that time, as they would conflict.
