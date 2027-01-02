# Contacts

This document describes the per-profile contact list: its data model,
replication, conflict handling, API, and desktop UI integration.

## Overview

Each profile has a contact list that is replicated with the profile's `PROFILE` sync unit.
Contacts are not device-local and are not shared with other profiles on the same
device. They are used to identify recipients for mail and direct chat, to invite
profiles to sync units, and to display profile names throughout the desktop UI.

A contact may be linked to a network profile through a profile ID or may exist only as
a descriptive address-book entry with an email address, phone number, or notes.

## Data Model

Each contact has a stable internal contact ID and the following fields:

| Field        | Required | Description                                     |
| ------------ | -------- | ----------------------------------------------- |
| contact ID   | yes      | Internal GUID                                   |
| profile ID   | no       | `ProfileId`                                     |
| first name   | no       | Free-form text                                  |
| last name    | no       | Free-form text                                  |
| email        | no       | Free-form text; not used as a transport address |
| phone number | no       | Free-form text                                  |
| notes        | no       | Free-form text                                  |

The contact ID is generated like file and directory entity IDs: the 32-byte
`ParticipantId` followed by a counter per sync unit. Local edits trim leading and
trailing whitespace from text fields. Empty values are stored as empty strings;
an unset profile ID is stored as `null`.

A contact must have at least one non-empty field. Empty local creates and
updates that would clear the last field are rejected. An update replayed from a
remote device that leaves a contact empty removes that contact, preserving the
same invariant on every device.

The first name, last name, email and phone number can each have at most 500 bytes in
UTF-8, the notes 5000 bytes. Local creates and updates exceeding a limit are rejected,
replayed ones are ignored as malformed.

The limits exist because a contact has to fit into a storage block, together with a second
one. They apply to each field instead of the whole contact, so concurrent updates of
different fields cannot result in a contact which is too large.

### Uniqueness

Within one profile's contact list:

- Contact IDs are unique.
- At most one contact may have a given non-empty profile ID.
- Any number of contacts may be unlinked.
- A contact must not reference the owner's own profile ID.

Local mutations reject duplicate or self-referencing profile IDs. Replay resolves
conflicts deterministically as described below.

### Contact Code

A person gives their contact code to others, so they can add the person as contact without
copying a profile ID. It consists of the profile ID and the name of the person
(`ContactCode`), and is shown as QR code or sent as text, for example by email:

```
p2psync-contact:<base64url of ContactCodeProto and the first 4 bytes of its SHA-256>
```

- The code is not secret. It is clearly different from the access key, which starts with
  `p2psync-access-key:`. Both apps tell the user if one is used in place of the other.
- The code is found within a longer text, so a whole message can be pasted.
- The checksum recognizes codes which have not been copied completely.
- Adding a code creates a contact with the name as first name, or shows the existing
  contact of the profile.

The exchange has to happen in both directions, as messages are only delivered to devices found
in the local network, and both sides need the profile ID of the other one. However, a
person who has received a message can add the sender as contact without a code, see
[Messages](messages.md).

### Display Name

The display name is derived and not stored:

1. First name and last name, omitting empty parts.
2. Email address.
3. Phone number.
4. `Profile <short profile ID>` when a profile ID is present.
5. `Contact <short contact ID>` for an otherwise empty contact.

Search uses the individual fields plus the contact and profile IDs, so a match is
possible even when the matching text is not part of the display name.

### Names

Names of other people come from two sources (`PersonNames`):

1. The display name of the contact.
2. For anybody else, the name sent with the last message received. It is marked with "not in
   contacts", as everybody can choose any name. The conversation offers to add the sender to
   the contacts.

If neither exists, the beginning of the profile ID is shown.

## Replication

Contact changes are `PROFILE` sync unit operations authored by the owning profile. The
operation kinds are:

- `CONTACT_CREATE`: creates a contact with its initial field values. The
  operation carries the complete contact record and is the only operation that
  does so.
- `CONTACT_UPDATE`: updates individual fields of an existing contact
  (`ContactUpdateProto`). Only the fields present in the update are changed; a
  local edit records only the fields that actually changed. A text field is
  cleared with an empty value. The profile ID is changed if `hasProfileId` is set, and
  cleared if `profileId` is absent or empty. Updates to different fields are
  independent.
- `CONTACT_DELETE`: deletes the contact with the given contact ID. Deleting a
  missing contact is a no-op.

Using per-field updates avoids replacing unrelated fields when two devices edit
the same contact concurrently.

# Snapshot Data Format

Snapshots are represented as B-Trees, using the `ShortGuid` of the contact as key,
and the protobuf serialized contact as value.

## Blocked People

The profile also contains the people whose [messages are discarded](messages.md#blocked-people)
(`BlockedStore`). They are identified by their profile ID and do not have to be contacts. The name
at the time of blocking is stored too, as the contact and the messages can be deleted afterwards.
The entry also contains whether the person is informed when they send a message.

- `BLOCK`: adds a person with the name and the choice. The owner cannot be blocked.
- `BLOCK_CHANGE`: changes the choice. It has no effect if the person is not blocked anymore.
- `UNBLOCK`: removes the person.

If two devices change the same person at the same time, the later operation wins. This also decides
which choice applies if both block the person.

## Conflict Resolution

Operations are applied in the existing total order: Lamport clock first, then
`ParticipantId`. Within one contact and one field, the later operation wins.

- Concurrent updates to the same field: the later value wins.
- Concurrent updates to different fields: both changes survive.
- updates to a deleted contact: ignored
- Concurrent operations that assign the same non-empty profile ID to different
  contacts: the later operation keeps the profile ID, and the earlier contact
  becomes unlinked while retaining its other fields.

Malformed contact operations are ignored during replay so that they cannot break
processing of the rest of the profile's history. A replayed contact that references
the owner's own profile ID is treated as unlinked.

The operations are exchanged between the devices as described in
[Operation Storage and Synchronization](core-concepts.md#operation-storage-and-synchronization).

## Desktop UI

The desktop application has the concept of a **current profile**. It is shown in
the sidebar above the navigation and is selected in the details of
"My devices" ("Make current"). It defaults to the first profile of the device and is not persisted.

The Contacts page shows the contact list of the current profile as a
master-detail view. The list on the left shows the contacts ordered by display
name; the detail on the right edits the selected contact (first and last name,
email, phone number, profile ID as 64 hex digits, notes). Saving records a
`CONTACT_UPDATE` with the changed fields, deleting a `CONTACT_DELETE`. "Add
contact" shows the own contact code and a field to paste the one of the contact. The
details can also be entered by hand. Both record a `CONTACT_CREATE` and select the new
contact. On Android, the code of the contact can be scanned, and the own one is sent using
other apps.

The contacts can be searched, like everywhere a person is chosen, see
[Choosing a Person](ux/concept.md#choosing-a-person). `PersonSearch` decides who is found, and
`PersonChoice` who is offered in which order. The user interface is `PersonList` in both apps. While
searching, the shown contact and what has been entered remain.

A person is blocked and unblocked in the conversation, or in the contact if it has a profile ID.
Once somebody is blocked, the contacts offer the list of the blocked people. It also shows whether
the person is informed, which can be changed there and in the conversation.
