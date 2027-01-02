# Concept

Based on the [review](review-2026-12.md). **Status:** the terms, the navigation, conversations, sending the name and adding a device by PIN are [decided](README.md#decisions). The sketches and texts are drafts. All of it is implemented. Adding a device is described in [Adding a Device](../add-device.md).

## Terms

The code and the technical documentation use the same terms as both apps, so nobody has to translate between them. The apps leave out what is not needed, or describe it with a phrase. The words in other languages are in the [terminology](README.md).

| Term in the code         | In the apps                                              |
| ------------------------ | -------------------------------------------------------- |
| device                   | device ("this phone", "this computer")                   |
| profile                  | profile. Mostly not needed: "you", "your devices"        |
| profile name             | your name                                                |
| profile ID               | contact code. The digits are in the details              |
| access key               | access key: "gives full access to your profile"          |
| import a profile         | use your existing profile on this device                 |
| waiting, in the outbox   | waiting for Ben's device                                 |
| not delivered            | Not delivered. Ben has blocked you.                      |
| no other device          | there is no other device: the data is only here          |
| no other device found    | "Computer at home" cannot be reached, none of the other devices can be reached. See [Other Devices](#other-devices) |
| viewer, editor, manager  | can view, can change, can change and invite              |
| add files, save a copy   | add files, save a copy                                   |
| shared folder, directory | shared folder, folder                                    |
| contact, member, recipient, sender | contact, member, otherwise the name or "person". A _person_ is anybody, a _contact_ is in the contacts, a _member_ takes part in a folder or an album |
| photo library            | My photos, in sentences: your photos. Without those others have added to albums |
| original                 | original: the file in the gallery, or the added file on the computer |
| full file                | full quality: what is backed up and shared               |
| thumbnail                | –. Always on all devices                                 |
| display preview          | preview. Downloaded on request                           |
| import                   | add: copying a photo from the gallery or a file          |
| keep, pass on            | keep, pass on: whether a device stores the full files permanently |
| backed up                | backed up: two devices store the photo                   |
| sync window              | in the background: when phones connect while the app is not used |
| computer, desktop        | computer. _Computer_ is the device, _desktop_ the application and its module |
| delete                   | delete: the content disappears on all devices. Photos can be restored from the recycle bin for 30 days |
| remove                   | remove: something is taken out of a place, and can still exist elsewhere, such as a device, a member, a profile on a device, or an original in the gallery |
| leave                    | remove: a device or a profile does not take part in a sync unit anymore |
| purge                    | delete for good: after this, a photo cannot be restored  |
| discard                  | –. Received data is not used, for example messages of blocked people |
| blocked                  | blocked. Only refers to people                           |
| unit version             | –. Other devices "use an older version of the app"       |
| paused                   | "Update the app to receive further changes"              |
| halted                   | "An error occurred": the device cannot save anything until the app is restarted |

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

**While a page is shown**, changes arrive from other devices:

- Open lists stay open. Their entries are updated once they are closed.
- The selection and the visible part remain. Only at the top, new photos appear immediately.
- On the computer, a page is up to date as soon as the window is opened again from the system tray. Messages received in the meantime are only marked as read then.

**In a narrow window**, controls which do not fit are moved to the next line instead of being cut off. Implemented on the page _Photos_ of the computer.

## Status

One line at the top of the main pages, only if there is something to do or to know. The most important one wins:

| Situation                        | Text                                                            | Action         |
| -------------------------------- | --------------------------------------------------------------- | -------------- |
| app is outdated                  | Update the app to receive further changes. Your changes are still sent to your other devices. | – |
| app is too old to join           | Update the app on this device to use your profile.              | –              |
| no Wi-Fi                         | No Wi-Fi. New messages arrive as soon as you are connected.     | –              |
| permission is missing            | Messages only arrive while the app is open.                     | Change this    |
| synchronizing with a device keeps failing | Synchronizing with "Computer at home" does not work. | Show devices |
| single device                    | Your data is only on this phone.                                | Add a device   |
| a device is missing something for too long | "Computer at home" was last up to date on 12 December. | Show devices   |

Synchronizing keeps failing if it has not worked for two minutes, during which it is tried about three times. This is only said about the devices of the user, and only while the other device answers in the network: it is normal that a device is switched off or somewhere else. The reason and what the user can do is shown in [My devices](#my-devices). This hint precedes those about a single or outdated device, as it can be the reason for them.

The warning about the single device is left out on the page _Messages_ while the [next steps](#next-steps) suggest adding a device.

## Next Steps

The page _Messages_ suggests what has not been done yet, above the conversations. The order is the one of the [key tasks](users-and-tasks.md#key-tasks):

| Suggestion        | Key task | Shown until                                                             |
| ----------------- | -------- | ----------------------------------------------------------------------- |
| Add a device      | 2        | a second device uses the profile, also if it is still receiving the data |
| Add a contact     | 3        | there is a contact with a contact code, or a conversation               |
| Write a message   | 4        | there is a conversation. Replaces "Add a contact"                       |
| Create a folder   | 5        | the profile has a folder                                                |
| Back up photos    | 6        | there is a photo, or this device backs up its photos                    |

- **Without contacts:** folders and photos are suggested too, as they are useful with the own devices only. The texts say so.
- **First one:** adding a device is first, as everything else is lost without it, and the other tasks benefit from it. Only the first suggestion has a prominent button.
- **With a conversation**, only the first remaining suggestion is shown, so the conversations stay visible. Notes to oneself are not a conversation.
- **Hide suggestions** removes all of them, for this profile on this device. They do not come back, as everything can be reached in the navigation. It applies to this device only, since a phone and a computer are used for different things. The warning about a single device remains in the [status line](#status), then also on the page _Messages_.
- While the data is not available on this device yet, nothing is suggested.

**To be confirmed:** the order, the number of suggestions, and whether people find and understand "Hide suggestions" are assumptions. The usability test ([#13](https://github.com/ruediste/p2p-sync/issues/13)) should confirm them.

## Other Devices

Wherever the app tells whether other devices can be reached, it distinguishes these cases. This applies to the details of a profile, each folder, the settings on phones and the result of "Sync now".

| Situation                                       | Text                                                         |
| ----------------------------------------------- | ------------------------------------------------------------ |
| the user has no other device                    | There is no other device with this folder. If this computer breaks, it is lost. [Add a device] |
| the other devices do not have the folder        | Only on this computer, not on your other devices.            |
| switched off or somewhere else                  | "Computer at home" cannot be reached at the moment. It could be switched off or in another network. |
| the same with several devices                   | None of the other devices can be reached at the moment: "Computer at home", "Phone" of Ben. |
| found in the network, but it does not work      | Synchronizing with "Computer at home" does not work.         |
| connected                                       | Connected to "Computer at home".                             |
| this device is not connected                    | Not connected to the network.                                |
| the data is not on this device yet, and no device is found | No other device with this folder can be found at the moment. |

Up to three devices are named, more are only counted. For folders, the devices of other members count too, and are named with their owner. Other devices in the same network, such as those of strangers, are never counted.

"Sync now" tells on both phones and computers with which devices it synchronizes, or which of these cases applies.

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
- **State:** each sent message is either waiting, delivered or not delivered. The reason for waiting and the next attempt are in the details of the message. "Not delivered. Ben has blocked you." is shown at the message, with "Send again", and the list of the conversations shows that the message was not delivered. The user is notified once if they do not see the conversation.
- **Name:** it is sent with each message. The name in the contacts takes precedence. For anybody else, the name is marked with "not in contacts", as everybody can choose any name. "Add to contacts" is offered in the conversation.
- **Blocking:** "Block" is in the conversation, also for people who are not in the contacts. The user chooses between "Do not inform Ben" (preselected), where messages look delivered to Ben, and "Inform Ben when they send a message". Messages sent while being blocked are lost, which the dialog says. A blocked person is marked, and "Unblock" and changing the choice are offered there.
- **Drafts:** a conversation has at most one draft, which is shown in the input field.
- **Invitations** to folders appear in the conversation, with "Join folder" and "Not now".
- The conversations and their messages are loaded in pages, never completely.

### Choosing a Person

Writing a new message, sharing something from another app and inviting to a folder or an album show the same list, with a search field above it. The page "Contacts" has the same search.

- **Search:** all words have to occur in the displayed name, in any order, ignoring upper and lower case and accents. Email addresses and phone numbers are not searched, as only the name is shown everywhere.
- **Order:** up to five contacts with recent conversations are first, then "Myself (notes)", then all others by name. "Myself (notes)" is always at the same place, and can be searched as well. The order remains the same while searching. The page "Contacts" is only sorted by name.
- **Who is offered:** contacts with a contact code. Somebody who is not in the contacts can choose any name, and is only reached by the existing conversation. Members are not offered when inviting.
- **Nobody found:** "Add contact" is offered.
- **On the computer**, the search field of a new message has the focus. Typing selects the first person found, the arrow keys select another one, and Enter or a click opens the conversation. On phones, the field is not focused, as the keyboard would hide the list.
- People who are added in the meantime appear, without losing the search text or the selection.

### Files of a Folder

One directory is shown at a time, with its path above.

- **The position is kept** until the user changes it. Showing the files of a folder again, another folder or another profile returns to the same directory, until the application on the computer is closed. On the phone, this applies until the folder is left.
- **Going up:** the arrow at the top and the back gesture of the phone go up one level, and leave the folder at its top. The scroll position is the one the user has left.
- **Path:** each part can be selected, to go up several levels at once. If there is not enough space, the first parts are in the menu "…". The phone always shows at most the last three parts.
- **Deleted elsewhere:** if another device deletes the shown directory, the nearest parent which still exists is shown, and the app says so: The folder "b" was deleted. "a" is shown instead. A directory which was moved or renamed remains open.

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
│ Connected to 1 device        │
│                              │
│  This phone                  │
│  Computer at home            │
│    last updated 5 minutes ago│
│    connected                 │
│                              │
│ [ Add a device ] [ Sync now ]│
│                              │
│ Access and permissions     > │
│ Details                    > │
└──────────────────────────────┘
```

The second line tells what the app is doing. The first one which applies:

| Status                                         | When                                             |
| ---------------------------------------------- | ------------------------------------------------ |
| An update of the app is required …             | something cannot be received with this version   |
| Synchronizing photos with Computer at home: …  | a transfer is running. One line for each         |
| Synchronizing does not work with all of your devices | there is a problem with one of them        |
| Connected to 1 device                          | otherwise, if there is a connection              |
| Not connected to any of your devices           | otherwise, if there is another device. With a single one, the first line says what to do |

A problem is shown at the device concerned: what is wrong, what the user can do, since when, and when it is tried again. A device which is switched off or somewhere else is just not connected.

**How current** each device is, is shown as "Last updated". This is when it last had all changes of any other device, also if it never connects to this one. The lists of devices in the details and at the folders show it too. The devices of other members of a folder do not tell it, so "Last up to date" shows when they last confirmed changes.

A **warning** appears if a device has been missing something for too long. It is shown above the devices, and the earliest one also in the [status line](#status):

| Warning                                                               | When                                                     |
| --------------------------------------------------------------------- | -------------------------------------------------------- |
| "Tablet" was last up to date on 12 December.                          | another device is missing the changes of all others. It can also be switched off |
| This computer has not received changes from "Tablet" since 12 December. | otherwise, if a device is missing the changes of another one |
| "Computer" has been missing 340 photos since 12 December. There is no space left. | a device which keeps all photos has not received them |

The user chooses in the _Details_ whether this is after 1 day, 3 days, 1 week (default), 2 weeks, 1 month, or never. The choice applies to all devices of the profile.

For a device which keeps all photos, the number and size of the missing ones is shown, and for one which passes them on, how many are still waiting. For other devices, this is what was known at the time shown ("as of").

_Details_ contains what technical users need: profile ID, device names and IDs, connections, last windows, errors, and up to when each device has the changes of each other one, for each folder and album.

## Photos

Decided: the backup keeps photos which are deleted on the phone. The own photos and the albums are two separate [views](#backup-and-photos).

### Behavior

- **Backup:** the user switches it on once, and chooses the albums of the phone. New photos follow automatically.
- **Private:** the backup is only on the own devices. An album is a selection which is shared with others.
- **State:** each photo shows whether it is backed up. This is the case if two devices store it, including the phone itself.
- **Two different actions:** "Remove originals" only removes the files from the gallery, the photos remain in the library. "Delete everywhere" asks for a confirmation.
- **Independent of the gallery:** the app has its own copy of each photo, and does not rely on the files in the gallery. Photos which are not imported yet are counted, but not shown.
- **Two ways:** the phone either only passes the photos on to two other devices, and needs little additional space. The user can choose that one is enough, but then the photos are not backed up, and the app keeps saying so. Or it keeps them, which needs more space, but also works with a single other device.
- **Formats:** the backup contains JPEG, HEIC, PNG, WebP and AVIF photos, and MP4 videos. These are not converted. Everything else, such as GIF or RAW, is converted when it is added. The app tells how many files could not be converted and thus remain on this phone only.
- **Smaller files:** when switching on the backup, the user can choose between "Best quality", "No visible difference", "No visible difference unless enlarged" and an own target. They can [compare](#compare-the-quality) them with their own photos first. The resolution remains. The photos in the gallery are not changed.

### Backup and Photos

On the phone:

```text
┌──────────────────────────────┐   ┌──────────────────────────────┐
│ Photos                       │   │ Photos                       │
│ [ My photos ]  [ Albums ]    │   │ [ My photos ]  [ Albums ]    │
│                              │   │                              │
│ 1,240 not imported yet       │   │ Ben invites you to the       │
│ ↑ 34 not backed up yet       │   │ album Hiking.                │
│   Continues at home          │   │ [ Join album ] [ Not now ]   │
│                              │   │                              │
│ December 2026 ▾              │   │ [ New album ]                │
│ ▣ ▣ ▣ ▣↑                     │   │ ▣ Birthday                   │
│ ▣ ▣ ▣ ▣                      │   │   60 photos, from Ben,       │
│ ▣ = photo   ↑ = not backed up│   │   3 members                  │
│                              │   │ ▣ Trip                       │
│                              │   │   12 photos, shared with     │
│                              │   │   2 people                   │
└──────────────────────────────┘   └──────────────────────────────┘
```

On the computer:

```text
┌──────────────────────────────────────────────────────────────┐
│ Photos                                                       │
│ "My photos" are your own photos, …                           │
│                                                              │
│ [ My photos ] [ Albums ]                                     │
│ 4,820 photos                                                 │
│ All photos are backed up.                                    │
│                                                              │
│ [ Add photos … ] [ December 2026 ▾ ] [ Recycle bin ]         │
│ [ Photo settings ]                                           │
│                                                              │
│ December 2026                                                │
│ ▣ ▣ ▣ ▣ ▣ ▣ ▣ ▣                                              │
│ ▣ ▣                                                          │
│ November 2026                                                │
│ ▣ ▣ ▣ ▣ ▣ ▣ ▣ ▣                                              │
└──────────────────────────────────────────────────────────────┘
```

With selected photos, other buttons replace those above the photos:

```text
┌──────────────────────────────────────────────────────────────┐
│ 3 photos selected  [ Add to album … ] [ Save … ] [ Delete ]  │
│ [ Cancel ]                                                   │
└──────────────────────────────────────────────────────────────┘
```

- **Two views:** _My photos_ contains the photos of the library, and _Albums_ a list of all albums with their covers. Photos others have added to an album are never shown in _My photos_, not even as an option, until they are saved with "Save to my photos". A text on the page tells this.
- **Albums** show whose they are. Own ones also show whether they are shared and with how many people, those of others how many members there are. An opened album shows its name, and a way back to the list.
- **Invitations** to albums which have not been answered are at the top of the albums, on all devices of the profile. "Not now" removes an invitation from there, but the user can still join in the conversation. The same happens when joining, and when removing the album afterwards. Another invitation to the same album is shown again. Invitations of blocked people are not shown, and only the last 1000 received messages are considered.
- **Months:** each month has a header. The one of the first visible photos remains at the top while scrolling. The month is the one at the place where the photo was taken. On the phone, pressing a header opens a list of the months to go to. On the computer, the list is among the buttons. The recycle bin has no headers, as it is ordered by the time of deletion.
- **Selection:** actions for selected photos are only shown while photos are selected, with their number. On the computer, they replace the other buttons and need the same space, so the photos do not move while selecting, for example with a double click. "Cancel" and the Escape key end the selection. The arrow keys move between the photos across the headers, and clicking on a header does not change the selection.
- **Returning:** after opening a photo or an album, or changing between _My photos_ and _Albums_, the user is at the same place as before.

### Free Up Space

```text
┌──────────────────────────────┐
│ ←  Free up space             │
│                              │
│ Remove originals from the    │
│ gallery, but keep there:     │
│  Photos of the last          │
│  [ 30 days ▾ ]               │
│  Albums: Favorites         > │
│                              │
│ 1,820 photos are backed up.  │
│ Removing the originals frees │
│ 7.6 GB. The photos remain in │
│ this app. 420 are converted  │
│ or smaller files.            │
│                              │
│ [ Remove 1,820 originals ]   │
│ 34 photos are not backed up  │
│ and stay in the gallery.     │
└──────────────────────────────┘
```

The numbers change with the choice of what to keep. By default, these are the photos of the last 30 days and no albums. The sentence about converted or smaller files is only shown if there are such photos, and the details explain what it means.

If the user has chosen that one other device is enough, the first sentence is: "1,820 photos are on _Computer at home_. After removing the originals, this is the only copy."

If the photos are kept on this phone, those which are not backed up yet can be removed from the gallery too. Instead of the last sentence, the page then warns: "34 of them are only on this phone. If you lose it or uninstall the app, they are gone."

### Switch On the Backup

```text
┌──────────────────────────────┐
│ ←  Back up photos            │
│                              │
│ Albums on this phone         │
│  [x] Camera            2,310 │
│  [ ] Screenshots         412 │
│                              │
│ Copies                       │
│  (•) Pass on to my other     │
│      devices. Needs little   │
│      space here.             │
│  ( ) Keep on this phone too. │
│      Needs more space.       │
│                              │
│ [ ] Remove originals from    │
│     the gallery afterwards   │
│                              │
│ Quality                      │
│  (•) Best quality            │
│  ( ) No visible difference   │
│      Saves about 45%.        │
│  ( ) No visible difference   │
│      unless enlarged         │
│      Saves about 68%.        │
│  ( ) Own target              │
│ [ Compare with your own      │
│   photos ]                   │
│                              │
│ [ Start backup ]             │
└──────────────────────────────┘
```

"Pass on" is preselected if two other devices keep all photos. With a single one, "Keep on this phone too" is preselected. Choosing "Pass on" then needs a confirmation:

```text
┌──────────────────────────────┐
│ Only one copy                │
│                              │
│ Your photos will only be on  │
│ "Computer at home". If it    │
│ breaks, they are lost.       │
│                              │
│ Add another device to have   │
│ a backup.                    │
│                              │
│ [ Add a device ]             │
│ [ Continue with one copy ]   │
└──────────────────────────────┘
```

Without any other device, "Pass on" is disabled.

### Compare the Quality

```text
┌──────────────────────────────┐
│ ←  Compare the quality       │
│ [ No visible difference ▾ ]  │
│ [ 100% ▾ ] [ Swap ▾ ]        │
│ ┌──────────────────────────┐ │
│ │ Original                 │ │
│ │                          │ │
│ │   tap to swap,           │ │
│ │   drag to move           │ │
│ │                          │ │
│ └──────────────────────────┘ │
│ 3.1 MB → 1.6 MB, 48% saved   │
│ All 4 photos: 12 MB → 6.5 MB,│
│ 46% saved                    │
│ Nothing is added to your     │
│ library.                     │
│ [ Next photo ] [ Blind test ]│
│ [ Use this quality ]         │
└──────────────────────────────┘
```

The choices are menus, so all of them can be seen on a small phone, and enough space remains for the photo. With a large font, the controls below the photo are scrolled. On the computer, the controls continue on the next line if the window is narrow.

While the photos are being reduced, the name of the current one, an animation and a progress bar are shown instead of "Nothing is added". Cancelling takes effect at once, and "Continue" creates the missing results.

The user picks some photos first. The view starts where a difference is the most likely. In the blind test, the names and sizes are hidden, and the user answers "Which one is the original?" with "First", "Second" or "Can't tell".

### Photo Settings

Opened from the page _Photos_, on phones and computers. Also available if the device does not back up its own photos, such as a tablet which is only used as an additional copy.

```text
┌──────────────────────────────┐
│ ←  Photo settings            │
│                              │
│ This device keeps            │
│  ( ) All photos              │
│      From all my devices,    │
│      about 52 GB. 80 GB are  │
│      free here.              │
│  ( ) Photos added here       │
│  (•) None, pass them on to   │
│      my other devices        │
│                              │
│ Backup of this phone       > │
│                              │
│ Viewing without connection   │
│  Download previews           │
│  [ Off ▾ ]                   │
│  Space for viewed photos     │
│  [ 500 MB ▾ ]                │
└──────────────────────────────┘
```

- **All photos** is only offered here, and not when switching on the backup, as few people need it on a phone. It is the default on computers. If the free space does not suffice, the app says so before switching it on.
- **The same setting:** the second and third choice are "Keep on this phone too" and "Pass on" of the backup. If all photos are kept, the backup page shows this instead of the two choices.
- **Keeping less:** if this was the last device which keeps all photos, the app warns, and tells how many photos would not be backed up anymore.
- **Download previews:** off, the last 12 months, or all. For albums, this is a switch in each album.

### Removed From the Devices

If a phone or computer was removed from the devices and returns, it only continues without asking if no photo would be lost. Otherwise, the page _Photos_ shows:

```text
┌──────────────────────────────┐
│ This phone was removed from  │
│ your devices                 │
│                              │
│ 120 photos are only here.    │
│ They are lost if you         │
│ continue without saving.     │
│                              │
│ [ Save to gallery ]          │
│ [ Continue without saving ]  │
└──────────────────────────────┘
```

Until then, the backup is paused, and the photos can still be viewed.

### Implementation

[Photos](../photos.md) describes how to store, transfer and share photos, with the [decisions](../photos.md#decisions) and the remaining [open questions](../photos.md#open-questions).

## To Be Clarified in the Design

- How existing messages of a person who changes the profile are shown, as they then have another profile ID.
- What happens to several drafts for the same person, which are possible today.
- Whether deleting an entire conversation is needed.
