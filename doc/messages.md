# Messages

This document describes direct messages between profiles: their storage in the PROFILE
sync unit, the protocol handing them over to devices of the recipient, and the
security properties.

## Overview

A profile sends a message to another profile, identified by its `ProfileId`. A message
contains text and optionally attachments. The message is stored in the outbox of the
sender. Each device hosting the sender looks for devices hosting the recipient and hands
the message over. The recipient's device returns a receipt signed by the recipient, and
the message moves from the outbox to the sent messages.

- The user sees one conversation per person, see [Conversations](#conversations). Outbox, sent
  messages and inbox are only used internally.
- Messages from any sender are accepted. The name of the sender is part of the message, and is
  marked with "not in contacts" unless the user has added the sender to the contacts, see
  [Names](contacts.md#names).
- A message to a profile of the same device is delivered immediately, without network. If this
  fails, the message remains in the outbox and is tried again while the network is running.
- A message to oneself is put into the sent messages right away, and not into the inbox.
- Messages of [blocked people](#blocked-people) are discarded. The user decides whether the sender
  is told, or the messages look delivered to them.

## Message Structure

A message consists of numbered parts. Part 0 is the message object, a `MessageProto`.
It contains the metadata of the message. The other parts contain the content:

| Part         | Content                                                                      |
| ------------ | ---------------------------------------------------------------------------- |
| 0            | the message object                                                           |
| 1            | the text in UTF-8; always present, but can be empty if there are attachments |
| 2 and higher | the data of the attachments, such as files, which can be multiple GB in size |

The same `MessageProto` is used in the outbox, the sent messages, the inbox and for
the transfer:

| Field                         | Present in | Signed |
| ----------------------------- | ---------- | ------ |
| message id, sender, recipient | everywhere | yes    |
| name of the sender            | everywhere | yes    |
| send time                     | everywhere | yes    |
| attachment list               | everywhere | yes    |
| length and hash of the text   | everywhere | yes    |
| sender public key, signature  | everywhere | no     |
| receipt or rejection          | sent       | no     |
| receive time                  | inbox      | no     |

The fields which are not signed are optional.

### Attachments

The attachment list describes all attachments in order. Each entry consists of the kind of
the attachment, the version of this kind, its content as serialized bytes, and the length
and SHA-256 hash of its data parts. The data parts of all attachments follow the text, in
the order of the list. There are two kinds:

- **File**: the content contains the file name and the media type. The data of the file is
  the only data part. If all attachments are files, the first one is part 2, the second one
  part 3, and so on.
- **Invitation**: a `SharedUnitInvitation` to a
  [shared folder](shared-folder-storage.md#inviting), without data parts. It contains the id
  of the folder, its label, the role, and some of the members, whose devices can supply the
  folder.

The sender does not know which kinds and versions the devices of the recipient support.
Messages are therefore received, stored and sent without evaluating the content of the
attachments: only the data parts have to be known. The content is only evaluated to show or
use the attachment (`Attachment.fromProto`). If the kind or its version is not supported, the
user is asked to update the app, and can open the attachment afterwards. An attachment with an
invalid content is shown as damaged. The sender is not informed in both cases. A new kind or
version of an attachment does not increase the
[unit version](core-concepts.md#versions) of the profile.

The file name is chosen by the sender and must not be trusted. When saving an
attachment, it is only used as a suggestion, after removing any path.

## Signatures

| Structure                   | Signed by | Signed bytes                                |
| --------------------------- | --------- | ------------------------------------------- |
| `MessageProto`              | sender    | `p2p-sync:message:v1:` \|\| object hash     |
| `SignedMessageReceiptProto` | recipient | `p2p-sync:message-receipt:v1:` \|\| receipt |
| `SignedMessageRejectionProto` | recipient | `p2p-sync:message-rejection:v1:` \|\| rejection |

The object hash is the SHA-256 hash of the message object, serialized with all fields
removed which are not signed. The object contains the hashes of the text and the files, so
the signature covers them too, as for
[operations](core-concepts.md#signed-operations).

A `ProfileId` is a hash of the public key, so each structure carries the public key of
the signer. The verifier checks that the key belongs to the expected profile, then the
signature. The distinct prefixes prevent using a signature for another purpose.

The message id is a `FullGuid` which is only unique within the PROFILE sync unit of the
sender. Globally, a message is identified by the sender and the message id.

## Storage

All data is stored in the PROFILE sync unit, in two kinds of structures:

- **Maps** (`BlobPartMap`, see [Blob Parts](data-storage.md#blob-parts)) contain the
  content. Each entry consists of numbered parts: part 0 is a small protobuf object
  describing the entry, the following parts are blobs of any size with the text and the
  files.
- **Trees** (`BTree`) contain small values only, and are used to find or order the entries
  of the maps.

They belong to one of three areas:

| Area             | Maps and trees                                                          | Replicated                     |
| ---------------- | ----------------------------------------------------------------------- | ------------------------------ |
| Operation log    | `operations`                                                            | yes                            |
| Current state    | `outbox`, `sent`, `inbox`, `drafts`, `draftAttachments` and their trees | calculated from the operations |
| Partial messages | `partialMessages`, `partialMessageStates`                               | no, local to the device        |

The same content usually passes through several maps, see
[The Path of the Content](#the-path-of-the-content). It is passed on by reference (see
[Copying Blobs](data-storage.md#copying-blobs)), so the data blocks are stored only once.
Only parts below 2 KiB are stored in the entry itself and are actually copied.

### Messages

| Map      | Key                              | Part 0                               | Part 1 | Parts 2 and higher |
| -------- | -------------------------------- | ------------------------------------ | ------ | ------------------ |
| `outbox` | send time, message id            | `MessageProto`                       | text   | one file each      |
| `sent`   | send time, message id            | `MessageProto` with the receipt or the [rejection](#blocked-people) | text   | one file each      |
| `inbox`  | receive time, sender, message id | `MessageProto` with the receive time | text   | one file each      |

The parts are those of the [Message Structure](#message-structure). The name, media type and
size of a file, as well as the content of invitations, are in the attachment list of the
`MessageProto`. A message to oneself has no receipt.

The keys start with the wall clock time, so the messages are ordered by it. The message id
breaks ties. As the time is not known when looking for a message, two trees locate it by its
id:

| Tree            | Key                | Value                                                                                      |
| --------------- | ------------------ | ------------------------------------------------------------------------------------------ |
| `outgoingIndex` | message id         | send time, state: waiting (in `outbox`), delivered or not delivered (both in `sent`) |
| `inboxIndex`    | sender, message id | receive time, state: unread, read, deleted, discarded or rejected |

A repeated delivery is detected using the `inboxIndex` alone, without reading any
message. The index entry of a deleted message is kept, so a repeated delivery
does not bring the message back, and still results in the same receipt. The same applies to
messages of blocked people, which have never been in the `inbox`.

The number of unread messages is stored next to the `inboxIndex` and updated with each
change of a state, so it is available without reading the index.

The number of messages is not limited, so the maps are only read in pages, starting at the
position (time, message id) of the last message of the previous page. Listing messages
only reads the message objects and the beginning of the texts, not the file attachments.

### Conversations

The conversation with a person contains the messages of all three maps which have been
exchanged with this person, and the draft for this person. It is identified by the
`ProfileId`. Three trees list them, without copying anything:

| Tree                   | Key                                               | Value                                                                                                      |
| ---------------------- | ------------------------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| `conversationMessages` | person, time, box (inbox or outgoing), message id | empty                                                                                                      |
| `conversations`        | person                                            | time of the latest message or draft, number of unread messages, name sent with the last message received   |
| `conversationTimes`    | time of the latest message or draft, person       | empty; used to read the conversations in pages, latest first                                               |

The time is the one of the maps: the send time of the own messages, and the receive time of
the others. The clock of a sender thus has no influence on the order.

A conversation exists as long as there is a message or a draft. Its entries only depend on
the other trees and maps, so they are the same on all devices of the profile.

### Drafts and Their Attachments

| Map or tree        | Key                               | Part 0 or value                                                                         | Part 1                                       |
| ------------------ | --------------------------------- | --------------------------------------------------------------------------------------- | -------------------------------------------- |
| `drafts`           | draft id                          | `DraftProto`: recipient, time of the last change, list of attachment ids                | text                                         |
| `draftAttachments` | attachment id                     | `DraftAttachmentProto`: draft id, description of the attachment, which operation removed it | the file; missing for invitations            |
| `draftsByRecipient` | recipient, time of the last change, draft id | empty; used to find the draft of a conversation                                   |                                              |
| `deletedDrafts`    | draft id                          | the operation which deleted the draft, see [Removing files](#drafts)                    |                                              |
| `draftRemovals`    | operation, id                     | empty; the deleted drafts and removed files by the operation which removed them         |                                              |

In contrast to a message, the attachments of a draft are not parts of the draft itself. They
have their own entries in `draftAttachments`, as they are added and removed individually,
possibly on several devices at the same time:

- **Adding** an attachment creates an entry in `draftAttachments` and adds its id to the
  list in `drafts`. The list also defines the order of the attachments.
- **Showing** a draft reads the list, and part 0 of each attachment for its name and size.
- **Removing** an attachment removes its id from the list. The entry of an
  invitation is removed as well. The entry of a file is only marked as removed and keeps its
  content, as a `MESSAGE_SEND` of another device might still need it, see
  [Removing files](#drafts).
- **Sending** the draft builds the message: the descriptions become the attachment list of
  the `MessageProto`, and each file (part 1 of its entry) becomes the next part of the
  message, starting with part 2. The entries of the draft and its attachments are removed.

### Partial Messages

Storing a large message takes a while and must not happen in a single transaction. The
map `partialMessages` contains the data until it is complete and an operation takes it over.
Despite the name, this can also be just the text or a file of a draft:

| Used for            | Key                | Part 0         | Part 1                                   | Parts 2 and higher |
| ------------------- | ------------------ | -------------- | ---------------------------------------- | ------------------ |
| Changing a draft    | owner, new guid    |                | the new text, or the file being attached |                    |
| Sending a draft     | owner, new guid    |                | the text                                 |                    |
| Receiving a message | sender, message id | `MessageProto` | text                                     | one file each      |

- **Changing a draft**: the text or the file is copied chunk by chunk, while calculating its
  hash. Then the operation containing the hash is created.
- **Sending a draft**: the entry gets a copy of the text by reference, so changing the draft
  in the meantime has no effect. Then the `MESSAGE_SEND` operation is created. The
  hashes of the text and the files are those of the draft, so the files are not read.
- **Receiving**: the received data is appended. The tree `partialMessageStates` contains the
  position reached (part number, offset) and the time of the last change, with the same key.
  After an interruption, the transfer continues there. Once the message is complete, the
  `MESSAGE_RECEIVE` operation is created. The signature and the hashes have been verified
  while receiving. A message of
  another profile of the same device is copied by reference from the `outbox` of the sender
  instead, and has no position.

The partial message is removed after the operation has taken over the data. If this does not
happen, those of the owner are removed when the device starts. Others are removed if no data
has been received for 7 days, if the message is not valid, or when the sender is blocked.

### The Path of the Content

The map `operations` contains the signed operations with their timestamp as key: part 0 is
the operation object, the following ones are its data parts (see [Operations](#operations)).
The following example shows where the content is stored when a file is attached to a draft
and the draft is sent.

On the device of the sender:

| Step                               | Content is stored in                                                                                                                                           |
| ---------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| The file is copied                 | `partialMessages`: part 1 is the file                                                                                                                          |
| `DRAFT_ADD_ATTACHMENT` is recorded | `operations`: part 0 contains the description, part 1 is the file. The partial message is removed                                                              |
| ... and applied                    | `draftAttachments`: part 0 contains the description, part 1 is the file. `drafts`: the attachment id is added to part 0                                        |
| The draft is sent                  | `partialMessages`: part 1 is the text from `drafts`                                                                                                            |
| `MESSAGE_SEND` is recorded         | `operations`: part 0 contains the `MessageProto` and the ids of the attached files, part 1 is the text. The partial message is removed                         |
| ... and applied                    | `outbox`: part 0 is the `MessageProto`, part 1 the text from the operation, part 2 the file from `draftAttachments`. The draft and its attachments are removed |
| `MESSAGE_DELIVERED` is applied     | `sent`: all parts from the `outbox`, the receipt is added to part 0. The message is removed from the `outbox`                                                  |

On the device of the recipient:

| Step                          | Content is stored in                                                                                                                       |
| ----------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------ |
| The message is received       | `partialMessages`: parts 0 to 2, `partialMessageStates`: the position reached                                                              |
| `MESSAGE_RECEIVE` is recorded | `operations`: part 0 contains the `MessageProto` and the receive time, part 1 is the text, part 2 the file. The partial message is removed |
| ... and applied               | `inbox`: part 0 is the `MessageProto`, part 1 the text, part 2 the file                                                                    |

As the operation log refers to the same data blocks, deleting a message does not free the
space of its content as long as the operation exists.

## Drafts

Messages are written as drafts, and each message is sent from a draft. Drafts are part of
the replicated state, so they are available on all devices of the profile. They are never sent
to other profiles. A draft consists of the recipient, which cannot be changed, the text and the attachments.
Each attachment has its own id. Its content never changes.

A conversation shows a single draft. If several devices create one for the same person at the
same time, the one changed last is shown. The others follow once it has been sent or deleted, so
nothing is lost.

A file is copied when it is attached. The original can be changed or deleted afterwards.

**Sending.** The message gets the id of the draft, and `MESSAGE_SEND` removes the draft.
The operation contains the text as data part, but only the ids of the attached files, so
the files are transferred only once between the devices of the profile. The draft itself is
not referenced, as its text and attachments can be changed concurrently.

**Conflicts.**

- The later change of the text wins. The other text is lost.
- Attachments added concurrently are all kept.
- Changes to a draft which has been sent or deleted are ignored.
- If a draft is sent by several devices, only the first `MESSAGE_SEND` takes effect. The
  recipient keeps only the message which arrives first, as they have the same id.
- If a draft is sent on one device while it is deleted or a file is removed on another one,
  the message is sent, including the file.

**Removing files.** Because of the last rule, a removed file is only hidden. The same
applies to the files of a deleted draft, and to a file added to a draft which has been
deleted concurrently. The content is removed once every active device has acknowledged the
operation which removed the file or deleted the draft (see
[Log Truncation](core-concepts.md#log-truncation)): all `MESSAGE_SEND` operations which
refer to it have been applied by then. This happens when an acknowledgment is applied, so
all devices do it at the same position in the order of the operations. Two trees are used:

- `deletedDrafts` contains the ids of the deleted drafts and the timestamp of the operation
  which deleted them. A file added to one of them is treated as if this operation had
  removed it. Waiting for the acknowledgment of the added file would not be sufficient, as
  another device could know the file but not the deletion.
- `draftRemovals` contains the removed files and the deleted drafts, ordered by the
  operation which removed them. Those acknowledged are found without examining the others.

If a file is removed this way while the draft is being sent, sending is rejected, and the
user has to check the draft. The files of a sent draft are removed from `draftAttachments` at
once, as another `MESSAGE_SEND` of the same draft has no effect.

Each time a draft is saved, the operation log grows by the whole text. The desktop
application therefore only saves a draft when leaving the form, before sending, and every
30 seconds while there are changes.

## Operations

| Operation           | Effect                                                                                         |
| ------------------- | ---------------------------------------------------------------------------------------------- |
| `MESSAGE_SEND`      | Removes the draft and adds the message to the outbox; if to oneself, to the sent messages      |
| `MESSAGE_DELIVERED` | Moves the message from the outbox to the sent messages, together with the receipt              |
| `MESSAGE_REJECTED`  | Moves the message from the outbox to the sent messages as not delivered, together with the rejection |
| `MESSAGE_DISCARD`   | Remembers that a message of a blocked person is never accepted, and whether the sender was told |
| `MESSAGE_RECEIVE`   | Adds the message to the inbox as unread, using the receive time of the operation               |
| `MESSAGE_MARK_READ` | Marks a message of the inbox as read                                                           |
| `MESSAGE_DELETE`    | Removes a message from the inbox, or from the outbox (canceling the delivery) or sent messages |

| Operation                 | Effect                                                 |
| ------------------------- | ------------------------------------------------------ |
| `DRAFT_CREATE`            | Creates a draft with a recipient and a text            |
| `DRAFT_UPDATE`            | Changes the text                                       |
| `DRAFT_ADD_ATTACHMENT`    | Adds a file or an invitation                           |
| `DRAFT_REMOVE_ATTACHMENT` | Removes an attachment                                  |
| `DRAFT_DELETE`            | Deletes a draft together with its attachments          |

### Content of the Operations

An operation is stored in the map `operations`. Part 0 is the operation object. Texts and
files are data parts, or the operation refers to content stored by an earlier one:

| Operation                 | Operation object (part 0)                                    | Part 1                                       | Parts 2 and higher               |
| ------------------------- | ------------------------------------------------------------ | -------------------------------------------- | -------------------------------- |
| `DRAFT_CREATE`            | draft id, recipient, time                                    | text                                         |                                  |
| `DRAFT_UPDATE`            | draft id, time                                               | new text                                     |                                  |
| `DRAFT_ADD_ATTACHMENT`    | draft id, attachment id, description of the attachment, time | the file; missing for invitations            |                                  |
| `DRAFT_REMOVE_ATTACHMENT` | attachment id, time                                          |                                              |                                  |
| `DRAFT_DELETE`            | draft id                                                     |                                              |                                  |
| `MESSAGE_SEND`            | `MessageProto`, ids of the attached files                    | text                                         |                                  |
| `MESSAGE_RECEIVE`         | `MessageProto`, receive time                                 | text                                         | one file each, as in the message |
| `MESSAGE_DELIVERED`       | receipt                                                      |                                              |                                  |
| `MESSAGE_REJECTED`        | rejection                                                    |                                              |                                  |
| `MESSAGE_DISCARD`         | sender, message id, receive time, whether the sender was told |                                              |                                  |
| `MESSAGE_MARK_READ`       | sender, message id                                           |                                              |                                  |
| `MESSAGE_DELETE`          | box (inbox or outgoing), sender, message id                  |                                              |                                  |

An attachment is thus stored in different ways:

| Operation              | File                                                                                                           | Invitation                         |
| ---------------------- | -------------------------------------------------------------------------------------------------------------- | ---------------------------------- |
| `DRAFT_ADD_ATTACHMENT` | name, media type and size in the operation object, data in part 1                                              | completely in the operation object |
| `MESSAGE_SEND`         | name, media type and size in the attachment list of the `MessageProto`, reference to the data by attachment id | completely in the attachment list  |
| `MESSAGE_RECEIVE`      | name, media type and size in the attachment list of the `MessageProto`, data in part 2 and higher              | completely in the attachment list  |

**References in `MESSAGE_SEND`.** The operation contains one attachment id for each file in
the attachment list, in the same order. Attachments without data parts have no id there. The data is
taken from `draftAttachments`, where `DRAFT_ADD_ATTACHMENT` has put it. All devices of the profile
have it already, so it is not transferred again. The operation is ignored if a file is
missing, belongs to another draft, or if its name, media type or size differ from the
attachment list.

`MESSAGE_RECEIVE` contains the data itself, as the other devices of the recipient do not have
it yet.

Applying an operation copies the content by reference to the current state, see
[The Path of the Content](#the-path-of-the-content).

### Replay

Replay is deterministic: all times are taken from the operations. The first
`MESSAGE_RECEIVE` of a message wins. Operations which are malformed, contain a receipt
with an invalid signature, do not involve the owner in the expected role, or refer to a
missing message are ignored.

If there are both a receipt and a rejection of a message, the receipt wins, whichever comes
first: one device of the recipient has accepted the message. In the same way, `MESSAGE_RECEIVE`
wins over `MESSAGE_DISCARD`.

The signature of a message is verified before the operation is created. It is not
verified again on replay. The other devices of the profile rely on the signature of the
operation, which covers the data parts too.

## Protocol

A message is only sent to a device which has proven that it hosts the recipient, see
[Profile Proofs](core-concepts.md#profile-proofs). `MessageProtocol.deliver` refuses to send a
message to a recipient not proven on the given connection.

The protocol `/p2p-sync/message/1.0.0` uses one stream per message. Requests and
responses are protobuf messages, each preceded by its length (4 bytes, big endian).

1. **Offer.** The sending device sends the id of the message, together with the sender and
   the recipient. The message id is only unique per sender, and the recipient determines
   the PROFILE sync unit. The receiving device returns one of the following:
   - the receipt or the final rejection, if the message has been received before
   - a reason for rejection, for example if the PROFILE sync unit of the recipient is not
     available. In this case nothing is transferred, and the message is tried again later.
   - the position (part number, offset) to start from. This is the start of part 0, the
     message object, unless a part of the message has been received before.

   The same message is only received once at a time. Another offer of it is rejected in
   the meantime.

2. **Transfer.** The sending device streams the parts from this position on, one after the
   other. All parts, including the message object, are divided into chunks of up to 64 KiB.
   The receiving device ends the transfer if a chunk is larger.
   Each chunk is a protobuf message containing the part number, the data, and whether it
   is the last chunk of the part. The receiving device checks the message object and its
   signature once part 0 is complete. If it is malformed, does not match the offer or is not
   signed by the sender, the device rejects the message without waiting for the other parts.
   The hashes of the other parts are calculated while they arrive. The message is also
   rejected as soon as the message object exceeds the limit below, or the length or hash of
   a part does not match the message object.
   If the sender is [blocked](#blocked-people) and should know, the final rejection is returned
   after checking the signature.
3. **Receipt.** The receiving device saves the message and returns the receipt.

To continue an interrupted transfer, the receiving device first reads the data of the current
part which it has received already, to continue its hash. This can take a while for a large
file, so it regularly tells the sending device that it is still preparing.

If a message is rejected during the transfer, the sending device stops sending.

If the message is rejected because of its content, for example because the signature is
not valid, the partial message is discarded and the next attempt starts from the
beginning.

The receiving device collects up to 1 MiB of data before writing it to the partial message,
as each write is a separate transaction. After an interruption, at most this data has to
be sent again. The device lock is only held while reading or writing the storage, not while
waiting for the network. If the message is deleted by the sender during the transfer, the
transfer is aborted.

Limits: 1000 attachments per message, 1 MiB for the message object, 30 seconds without
any progress. The size of the text and the attachments is not limited. A draft which
reached the maximum number of attachments does not accept more. If several devices exceed
the limit together, attachments have to be removed before the draft can be sent.

The proof does not show that the device stores the message. Only the receipt does, so a
message remains in the outbox until a valid receipt or final rejection has been received.

### Known Limitations

- The limitations of the [Profile Proofs](core-concepts.md#profile-proofs) apply: each device
  which is challenged learns which profiles the sending device has pending messages for.
- Anybody who knows the profile ID can send messages until being [blocked](#blocked-people),
  and use another profile afterwards. Messages which are discarded without informing the sender are
  still transferred, and need the space until they are complete. As the size of a message is not limited, they can fill
  the storage of a reachable device.
- An offer is not signed. Everybody who knows the sender, the recipient and the id of a
  message can thus find out whether it was received, and obtain the receipt or the rejection.
- A device delivers one message after the other. A large message, or a slow recipient,
  delays the messages to other recipients.
- Messages are encrypted in transit, but stored unencrypted on the devices.

### Blocked People

The profile contains a list of [blocked people](contacts.md#blocked-people). Their messages,
including invitations, are discarded. They are never delivered, also not after unblocking. This
includes messages which were waiting before, as soon as the next attempt is made. When blocking,
the user chooses what the sender sees, and can change it later for the messages sent from then on:

| Choice                                 | Receiving device                                                                                                | Sender                                                     |
| -------------------------------------- | --------------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------- |
| Do not inform the sender (preselected) | receives the message completely, like any other, and returns the receipt. It is discarded instead of being stored | The message looks delivered                                |
| Inform the sender                      | checks the message object and its signature, and returns a `SignedMessageRejectionProto`                          | The message is shown as not delivered, and not sent again |

- **Remembered:** in both cases, `MESSAGE_DISCARD` puts the message into the `inboxIndex`. If it is
  offered again, by any device of the sender and to any device of the recipient, the answer is the
  same.
- **Signed:** as the rejection is final, it is signed by the recipient like the receipt. A device
  which hosts the recipient is not sufficient, as for the receipt.
- **Only the sender learns it:** an offer is not signed, so the rejection is only returned once the
  signature of the message has been verified.
- **Partial messages** of the person are removed when blocking. A message being received at the
  moment is discarded at the end. If the transfer of a message is interrupted while the person is
  blocked and only continues after unblocking, the message is delivered.
- **Devices which do not know it yet:** blocking is only checked when receiving a message, not when
  applying an operation. A message accepted by a device which has not received the list yet
  remains, and appears on all devices of the profile, as the sender already has the receipt.
- **Same device:** messages between two profiles of a device are treated the same way.
- Blocking somebody does not concern shared folders and albums: other members continue to have
  access, see [Shared Folders](shared-folder-storage.md).

**The sender** learns of the blocking only when trying to deliver a message, and is not told when
they are unblocked. They can still write. `MESSAGE_REJECTED` moves the message to the sent messages,
so no device of the sender tries it again, and all show it as not delivered. The message can be
deleted or [sent again](#sending-again).

The device which received the rejection tells the user once (`MessageService.messageRejected`),
unless the conversation is open: on Android with a notification, on the computer in the status line.
The other devices of the user only show it in the list of the conversations.

### Sending Again

`MessageService.sendAgain` creates a draft with the same text and attachments and sends it, so it is
a new message with its own id. The content is shared with the existing message, which remains. A
draft which is being written for the same person is not affected.

## Delivery

While the network is running (`Device.startNetwork`), the device listens for connections
and discovers other devices in the local network using mDNS. A background thread
delivers the pending messages of all profiles of the device. It runs when a message is
sent, when a device is discovered or connects, and when a retry is due. It challenges
all known devices until the recipients have been found. The pending messages are read page by
page. Only the recipients are kept in memory, together with the outcome of the last
attempt, and the reasons why the last 1000 messages failed.

If a message cannot be accepted at the moment or its transfer fails, the delivery continues with the next
message. The reason is shown until the next attempt. Only if the connection is lost, the
remaining messages for this device wait for the next attempt.

If a recipient cannot be reached, the next attempt is made after one minute, doubling
up to one hour. A newly available device triggers an attempt immediately, and so does one which
could not be reached before once synchronizing has connected to it. No network
access takes place while holding the device lock.

## Classes

The classes are in the package `message`, unless noted otherwise. The first compartment
of each class contains its responsibility, the second one the most important methods for
sending and receiving (`~` marks package-private ones). The arrows show the most important
calls, a dashed one an event.

```mermaid
%%{init: {"themeVariables": {"lineColor": "#e8710a"}, "themeCSS": ".relation { stroke: #e8710a; stroke-width: 2.5px; } .marker { stroke: #e8710a; }"}}%%
classDiagram
    direction TB

    class DraftService {
        Writes the texts and files of drafts
        +create(owner, recipient, text) FullGuid
        +update(owner, id, text)
        +text(owner, id) String
        +addFile(owner, draftId, path) FullGuid
    }
    class MessageService {
        Signs and sends drafts, saves files
        Announces messages sent
        +sendDraft(sender, draftId) SendResult
        +sendAgain(message) SendResult
        +saveContent(profile, box, key, part, target)
    }
    class MessageDeliveryAppCtrl {
        Background thread, decides when to deliver
        Remembers retries and the outcome
        +start()
        +stop()
        +peerAvailable()
        +status(message) DeliveryStatus
    }
    class MessageDeliveryService {
        Delivers the outbox
        Finds devices of the recipients
        ~pendingRecipients(progress) Set~ProfileId~
        ~deliver(recipients, progress) Set~ProfileId~
        ~forEachPendingMessage(action)
        ~retryDelay(attempts)$ Duration
    }
    class MessageProtocol {
        Transfers one message per stream
        Knows both ends of the network protocol
        +deliver(connection, message) Outcome
        +initResponder(stream, protocol)
    }
    class ProfileProofProtocol {
        Package profile
        Proves which profiles a peer hosts
        +hostedProfiles(connection, profileIds) Set~ProfileId~
        +isProven(connection, profileId) boolean
        +forgetProof(connection, profileId)
    }
    class MessageReceptionService {
        Receives messages for the profiles of the device
        Verifies them and creates the receipts
        ~receive(offer, chunks, responses)
        ~receiveLocally(message)
        ~recordResult(message, result)
    }
    class PartialMessageService {
        Copies data chunk by chunk, calculating its hash
        Takes the device lock per chunk only
        ~copy(owner, key, part, data, length, name) DataPart
        ~discard(owner, key, reason)
        +removeAbandoned(starting)
    }
    class MessageSignatures {
        Signatures of messages
        +sign(object, senderKey)$ MessageProto
        +verify(object)$
    }
    class MessageStore {
        Stores outbox, sent and inbox
        Applies the message operations
        Caller holds the device lock
        ~send(id, text, operation) SendResult
        +oldestOutbox(after, limit) List~Message~
        +markDelivered(receipt)
        ~markRejected(rejection) boolean
        ~receive(key, operation) ReceiveResult
        ~discard(key, time, informSender) ReceiveResult
        ~knownResult(key) ReceiveResult
        +readContent(box, key, part, offset, length) byte[]
    }
    class ProfileSyncUnit {
        Package profile
        Contains the stores of a profile
        Records the operations
        +MessageStore messages
        +ContactStore contacts
        +recordWithParts(data, source, sourceKey)
        ~dataParts(data) List~DataPart~
        +apply(timestamp, operation)
    }
    class PartialMessageStore {
        Stores incomplete data chunk by chunk
        Local to the device
        ~write(key, part, offset, data, expectedLength)
        ~read(key, part, offset, length) byte[]
        ~record(operation, key)
        ~remove(key)
        ~removeAbandoned(lastReceivedBefore, includeLocal)
    }
    class ConversationStore {
        Lists messages and drafts by person
        ~messages(person, before, limit) List
        ~sentName(person) String
    }
    class DraftStore {
        Stores drafts and their attachments
        Changes drafts, applies the draft operations
        ~get(id) Draft
        ~record(operation, content)
        ~readFile(attachmentId, offset, length) byte[]
        ~findFiles(message, attachmentIds) List~ShortGuid~
        ~copyFile(attachmentId, target, key, part)
        ~removeSent(draftId, files)
    }
    class OperationList {
        Package sync
        Stores the signed operations
        +append(timestamp, data, authorKey, source, sourceKey, parts)
    }
    class DataPartsVerifier {
        Package sync
        Compares received data with its description
        +resume(part, offset, reader)
        +add(part, data)
    }

    MessageService ..> MessageDeliveryAppCtrl : event messageSent
    MessageDeliveryAppCtrl --> MessageDeliveryService : deliver
    MessageDeliveryService --> ProfileProofProtocol : hostedProfiles
    MessageDeliveryService --> MessageProtocol : deliver
    MessageDeliveryService --> MessageReceptionService : receiveLocally, recordResult
    MessageDeliveryService --> MessageStore : oldestOutbox
    MessageReceptionService --> MessageStore : markDelivered, markRejected
    MessageProtocol --> ProfileProofProtocol : isProven
    MessageProtocol --> MessageReceptionService : receive
    MessageProtocol --> MessageStore : readContent
    MessageService --> MessageSignatures : sign
    MessageService --> MessageReceptionService : receiveLocally
    MessageService --> PartialMessageService : nextKey
    MessageService --> MessageStore : send
    MessageReceptionService --> MessageSignatures : verify
    MessageReceptionService --> DataPartsVerifier : add
    MessageReceptionService --> PartialMessageService : discard
    MessageReceptionService --> MessageStore : receive
    DraftService --> PartialMessageService : copy
    DraftService --> DraftStore : record
    PartialMessageService --> PartialMessageStore : write, read
    MessageStore *-- ConversationStore
    MessageStore *-- DraftStore
    MessageStore *-- PartialMessageStore
    DraftStore --> PartialMessageStore : record
    ProfileSyncUnit *-- MessageStore
    MessageStore --> ProfileSyncUnit : record
    PartialMessageStore --> ProfileSyncUnit : record
    ProfileSyncUnit *-- OperationList
```

- **Writing:** `DraftService` copies the text or a file into a partial message, and records
  the operation changing the draft.
- **Sending:** `MessageService.sendDraft` signs the message → `MessageStore.send` puts it
  into the outbox → `MessageDeliveryAppCtrl` is notified by an event and calls
  `MessageDeliveryService.deliver`, which looks for a device of the recipient →
  `MessageProtocol.deliver` transfers it → `MessageStore.markDelivered` moves it to the
  sent messages.
- **Receiving:** `MessageProtocol.initResponder` → `MessageReceptionService.receive` stores
  the chunks in a partial message and verifies the signature and the hashes → `MessageStore.receive`
  puts it into the inbox and returns the receipt, which is sent back.
- **Recipient on the same device:** `MessageService.sendDraft` calls
  `MessageReceptionService.receiveLocally`, which receives the message and marks it as
  delivered in the same transaction, without `MessageProtocol`.

A draft which cannot be sent and a message which is rejected are expected outcomes, not
errors. They are returned as `SendResult.Rejected` and `ReceiveResult.Rejected` with the
reason, without changing anything. `ReceiveResult.FinallyRejected` is the one of a blocked sender.

`MessageStore` contains the other stores. It tells the `ConversationStore` about each change of a
message or a draft. It contains the two others as sending a message removes its draft and
takes over the data of a partial message. `DraftStore` and `PartialMessageStore` do not know
`MessageStore`.

### Data Classes

These immutable classes carry data between the storage, the network and the UI. Most of them
represent [protobuf messages](#protobuf-messages) which are stored or transferred:

```mermaid
%%{init: {"themeVariables": {"lineColor": "#e8710a"}, "themeCSS": ".relation { stroke: #e8710a; stroke-width: 2.5px; } .marker { stroke: #e8710a; }"}}%%
classDiagram
    direction LR

    class Message {
        Metadata of a message, without the content
        +MessageKey key
        +ProfileId recipient
        +long sentAtMillis
        +DataPart text
        +String textPreview
        +List~Attachment~ attachments
        +files() List~FileAttachment~
        +lastPart() int
        +dataParts() List~DataPart~
        +toOneself() boolean
        +fromProto(object, textPreview)$ Message
        +toProto() MessageProto
    }
    class MessageKey {
        Identifies a message
        +ProfileId sender
        +FullGuid messageId
    }
    class Attachment {
        <<sealed interface>>
        Any kind of attachment
        +fromProto(proto, part)$ Attachment
        +parts() List~DataPart~
        +toProto() MessageAttachmentProto
    }
    class FileAttachment {
        Describes a file, without its data
        +String name
        +String mediaType
        +DataPart content
        +int part
        +safeName() String
    }
    class InviteAttachment {
        Invitation to a shared folder
        +SharedUnitInvitation invite
    }
    class UnreadableAttachment {
        Requires an update of the app, or is damaged
        +MessageAttachmentProto proto
        +List~DataPart~ parts
        +int part
        +boolean outdated
    }
    class MessageReceipt {
        Proof of the delivery, signed by the recipient
        +MessageKey key
        +ProfileId recipient
        +long receivedAtMillis
        +SignedMessageReceiptProto signed
        +create(key, receivedAt, recipientKey)$ MessageReceipt
        +verify(signed)$ MessageReceipt
        +confirms(message) boolean
    }
    class Draft {
        Message being written
        +FullGuid id
        +ProfileId recipient
        +long changedAtMillis
        +DataPart text
        +String textPreview
        +List~DraftAttachment~ attachments
    }
    class DraftAttachment {
        Attachment which can be removed individually
        +FullGuid id
        +Attachment content
    }
    class InboxMessage {
        Message as seen by the recipient
        +Message message
        +long receivedAtMillis
        +boolean read
    }
    class SentMessage {
        Delivered message as seen by the sender
        +Message message
        +long deliveredAtMillis
    }
    class DeliveryStatus {
        Last attempt for a pending message, in memory only
        +Instant lastAttempt
        +Instant nextAttempt
        +String lastError
    }

    InboxMessage --> Message
    SentMessage --> Message
    Message --> MessageKey
    MessageReceipt --> MessageKey
    Message --> "*" Attachment
    Draft --> "*" DraftAttachment
    DraftAttachment --> Attachment
    Attachment <|.. FileAttachment
    Attachment <|.. InviteAttachment
    Attachment <|.. UnreadableAttachment
```

| Class              | Used for                                                                                                                                     | Protobuf message                                                                                |
| ------------------ | -------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------- |
| `Message`          | Listing and showing messages, and as input for sending and delivering them. The text and the files are read separately, as they can be large | `MessageProto`; the text preview is read from part 1                                            |
| `MessageKey`       | Referring to a message everywhere, as the message id is only unique per sender. Key of `inboxIndex` and `partialMessages`                    | none; the fields `sender` and `id` or `messageId` of several messages                           |
| `Attachment`       | Handling all kinds of attachments the same way, in messages and drafts                                                                       | `MessageAttachmentProto`                                                                        |
| `FileAttachment`   | Showing and saving a file. `part` tells where its data is stored, `safeName` suggests a file name                                            | `FileAttachmentProto`; `part` is not stored, but derived from the position in the list          |
| `InviteAttachment` | Showing the invitation and accepting it, see `SharedUnitInvitation`                                                                            | `SharedUnitInvitationProto`                                                                       |
| `UnreadableAttachment` | Telling the user why the attachment cannot be shown, and passing it on unchanged                                                         | `MessageAttachmentProto`                                                                        |
| `Draft`            | Listing and editing drafts. `MessageService.sendDraft` turns it into a `Message` with the same id                                            | `DraftProto`; the text preview is read from part 1                                              |
| `DraftAttachment`  | Removing a single attachment, and referring to its file when the draft is sent                                                               | `DraftAttachmentProto`                                                                          |
| `InboxMessage`     | Showing the inbox, ordered by receive time, with unread messages highlighted                                                                 | `MessageProto`, and the state in `InboxIndexEntryProto`                                         |
| `SentMessage`      | Showing the sent messages with the time of the delivery                                                                                      | `MessageProto`; the time is taken from its receipt, or is the send time for messages to oneself |
| `MessageReceipt`   | Proving the delivery to the sender. `confirms` checks that it belongs to the message and its recipient                                       | `SignedMessageReceiptProto` containing a `MessageReceiptProto`                                  |
| `MessageRejection` | Telling the sender that a message of a [blocked person](#blocked-people) is never accepted. Checked like the receipt | `SignedMessageRejectionProto` containing a `MessageRejectionProto` |
| `DeliveryStatus`   | Showing in the outbox why a message has not been delivered yet                                                                               | none; not stored and lost when the network is stopped                                           |

### Protobuf Messages

The messages belonging to the data classes are defined in
[message.proto](../core/src/main/proto/message.proto) and
[draft.proto](../core/src/main/proto/draft.proto):

```mermaid
%%{init: {"themeVariables": {"lineColor": "#e8710a"}, "themeCSS": ".relation { stroke: #e8710a; stroke-width: 2.5px; } .marker { stroke: #e8710a; }"}}%%
classDiagram
    direction LR

    class MessageProto {
        Message object, part 0 of a message
        +GuidProto id
        +ProfileIdProto sender
        +ProfileIdProto recipient
        +int64 sentAtMillis
        +repeated MessageAttachmentProto attachments
        +DataPartProto text
        +ProfilePublicKeyProto senderPublicKey
        +SignatureProto signature
        +optional SignedMessageReceiptProto receipt
        +optional int64 receivedAtMillis
    }
    class MessageAttachmentProto {
        Entry of an attachment list
        +MessageAttachmentKindProto kind
        +uint32 version
        +bytes content
        +repeated DataPartProto parts
    }
    class FileAttachmentProto {
        Describes a file, the data is in its own part
        +string name
        +string mediaType
    }
    class SharedUnitInvitationProto {
        Complete content of an invitation
        +GuidProto folderId
        +string label
        +SharedUnitRoleProto role
        +repeated ProfileIdProto members
    }
    class SignedMessageReceiptProto {
        Receipt with the signature of the recipient
        +bytes receipt
        +ProfilePublicKeyProto recipientPublicKey
        +SignatureProto signature
    }
    class MessageReceiptProto {
        States when a message was received
        +ProfileIdProto sender
        +GuidProto messageId
        +ProfileIdProto recipient
        +int64 receivedAtMillis
    }
    class DraftProto {
        Part 0 of a draft
        +optional ProfileIdProto recipient
        +int64 changedAtMillis
        +repeated GuidProto attachmentIds
        +DataPartProto text
    }
    class DraftAttachmentProto {
        Part 0 of an attachment of a draft
        +GuidProto draftId
        +MessageAttachmentProto attachment
        +bool removed
    }
    class InboxIndexEntryProto {
        Locates a received message by its key
        +int64 receivedAtMillis
        +InboxStateProto state
    }

    MessageProto --> "*" MessageAttachmentProto
    MessageProto --> "0..1" SignedMessageReceiptProto
    MessageAttachmentProto --> FileAttachmentProto : serialized in content
    MessageAttachmentProto --> SharedUnitInvitationProto : serialized in content
    SignedMessageReceiptProto --> MessageReceiptProto : serialized in receipt
    DraftProto --> "*" DraftAttachmentProto : by id
    DraftAttachmentProto --> MessageAttachmentProto
```

| Protobuf message            | Stored or transferred in                                                                                                                                                                        |
| --------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `MessageProto`              | `outbox`, `sent`, `inbox`, `partialMessages`, the operations `MESSAGE_SEND` and `MESSAGE_RECEIVE`, and as part 0 of the transfer to the recipient                                               |
| `MessageAttachmentProto`    | `MessageProto`, `DraftAttachmentProto` and the operation `DRAFT_ADD_ATTACHMENT`. Sending a draft takes it over unchanged                                                                        |
| `SignedMessageReceiptProto` | the response of the device of the recipient, the operation `MESSAGE_DELIVERED`, and the `MessageProto` in `sent`. The receipt is embedded in serialized form, so the signed bytes do not change |
| `SignedMessageRejectionProto` | the response of the device of the recipient, the operation `MESSAGE_REJECTED`, and the `MessageProto` in `sent`. Embedded like the receipt |
| `DraftProto`                | `drafts`; calculated from the draft operations                                                                                                                                                  |
| `DraftAttachmentProto`      | `draftAttachments`; calculated from the draft operations. `removedBy` marks files kept for a `MESSAGE_SEND` of another device                                                                   |
| `InboxIndexEntryProto`      | `inboxIndex`; kept for deleted messages to detect repeated deliveries                                                                                                                           |
