# Design Blueprint

This document describes how responsibilities are divided between classes. Use it to decide
where new code belongs.

## Vertical Slices

The application is split into vertical slices. A slice contains everything needed for one
area of functionality, such as messages or contacts: domain model, services, application
controllers, network protocols, and the UI where appropriate. Not every slice needs all of
them. Each slice has its own package:

- `message`: messages and drafts
- `contact`: contact list
- `profile`: the profiles of the device, and `ProfileSyncUnit` containing the data of a profile
- `sharing`: what shared folders and albums have in common: members, invitations, and the list of
  each profile. `SharedSyncUnit` is the basis of their sync units
- `folder`: shared folders with their files, and the file system providing access to them.
  `SharedFolderSyncUnit` contains the data of a folder
- `photo`: the photo library of a profile, albums shared with others, and the transfer of the full files, which are not part of
  the replicated state. See [Photos](photos.md)
- `device`: the device itself and its network connections
- `adddevice`: transferring the access key of a profile to another device, see
  [Adding a Device](add-device.md)
- `reception`: which devices belong to a profile, and how current each of them is, see
  [Currency of the Devices](core-concepts.md#currency-of-the-devices)
- `status`: whether the data of a profile is safe and up to date on the devices of the user

The package `sync` is the common basis of the sync units, `fuse` connects a file system written in
Java to the operating system, and `ui` contains the frame of the
application showing the pages of the slices, and components they share, such as `WrappingRow` for
buttons and `WrappingText` for texts which have to fit into a narrow window.

The code is divided into the modules `core`, `desktop` and `android`. The slices are part of `core`.
Only their pages are in `desktop`, using the same packages. The user interface for Android is
separate, see [Android App](android.md). What differs between the platforms, such as creating
threads, is an interface in `core`, with the implementation registered as a service. `filesystem`
is the interface for making files available to other applications, by FUSE or the documents provider
of Android.

A sync unit can contain the data of several slices. Each slice defines a store for its part of
the data, such as `MessageStore` and `ContactStore`, and `ProfileSyncUnit` contains these stores.
It records the operations and passes them to the store concerned.

The dependency rules below only apply within a slice. Between slices:

- A service can invoke an application controller or service of another slice.
- The domain model of another slice can be read directly. For example, the messages page
  reads the contacts to show the names of the senders.
- Changes to the domain model of another slice should preferably be made through its
  services, but this is not a strict rule. Changing it directly is fine for simple cases.

## Kinds of Classes

| Kind                                               | State                            | Contains                                              | Name                           |
| -------------------------------------------------- | -------------------------------- | ----------------------------------------------------- | ------------------------------ |
| [Domain model](#domain-model)                      | the data of the application      | data and helper functions                             | the concept, such as `Message` |
| [Service](#services)                               | none                             | logic spanning multiple domain objects, orchestration | `...Service`                   |
| [Application controller](#application-controllers) | state of the running application | when something happens, no business logic             | `...AppCtrl`                   |
| [Network protocol](#network-protocols)             | that of streams and connections  | exchange with other devices, no business logic        | `...Protocol`                  |

```mermaid
flowchart TD
    ui[UI] --> ctrl[Application controllers]
    ui --> service[Services]
    ui --> domain[Domain model]
    ctrl --> service
    ctrl --> domain
    service --> domain
    ctrl <--> protocol[Network protocols]
    service <--> protocol
    protocol --> domain
```

Within a slice, dependencies only point downwards, with one exception: network protocols are
used by controllers and services, and call them as well. The domain model knows none of the
others, and services do not know the controllers of their slice. To notify the layers above,
a lower layer triggers an event, such as `Device.changed` or `MessageService.messageSent`.

## Domain Model

The domain model contains the data, both persistent and in memory, together with helper
functions working on it.

- It is generally passive: it does something when called, but does not start threads,
  access the network, or wait for anything.
- Functions which only need the data of a single object belong to that object, for example
  validation, conversion from and to protobuf, and derived values.
- An object protects its own consistency. For example, `MessageStore` updates the inbox
  and its index together.
- Values are immutable records if possible.
- Modifications validate everything before changing anything, see
  [Modifying the Device State](#modifying-the-device-state).

Examples: `Message.lastPart()`, `MessageReceipt.confirms(message)`,
`MessageStore.markRead(key)`.

### Modifying the Device State

The device state is modified using `Device.modify`, which saves it afterwards. There is no
rollback, so the following rule applies: **validate first, then update.**

- An exception thrown before the first change has no consequences and is passed on to the
  caller, for example if a draft does not exist anymore.
- If an exception is thrown after the first change, or if saving fails, the state in memory
  is incomplete. The device is halted: it stops the network and refuses every access until
  the application is restarted. The database still contains the state before the failed
  modification.

Data which is not valid is an expected outcome when it comes from another device or can
result from what the user entered. Return it as a result instead of throwing an exception,
such as `SendResult` and `ReceiveResult`. Exceptions are for incorrect use and errors.

`Device` detects changes itself, so a validation which comes too late halts the device instead
of silently saving incomplete changes. This is especially important for data received from
other devices, as they must not be able to halt the device.

A modification must not call `Device.modify` again, as this would save incomplete changes.

## Services

A service contains functionality which does not fit into a domain object, because it spans
multiple objects or orchestrates several steps.

- It is stateless. Its fields are final and only reference its collaborators. Everything
  else is passed as parameter, or read from the domain model.
- As a consequence, it can be used by multiple threads and does not need to be started or
  stopped.
- Business logic which is not part of the domain model belongs here.

Example: sending a draft reads the draft, signs the message, puts it into the outbox, and
hands it to a recipient on the same device.

## Application Controllers

An application controller, `AppCtrl` for short, holds the state of the running application
which is not part of the domain model: threads, timers, the progress of an activity, or
the current selection.

- It decides _when_ something happens, and calls services and the domain model to do it.
- It contains no business logic. If a rule could be tested without the state of the
  controller, it belongs to a service or the domain model.
- Its state is lost when the application is closed. What has to survive a restart belongs
  to the domain model.
- It has a clear lifecycle, usually `start` and `stop`, and documents which thread or lock
  protects its state.

Example: `MessageDeliveryAppCtrl` owns the delivery thread and remembers when to try the next
delivery to a recipient. `MessageDeliveryService` finds the devices hosting the recipients and hands
over the messages.

## Network Protocols

A network protocol exchanges messages with other devices. It works in both directions:

- **Outgoing:** a controller or service calls the protocol to request something from
  another device. The protocol sends the request and returns the result.
- **Incoming:** the protocol reads a request of another device, calls a service or controller
  to process it, and sends the response.

It is only responsible for the exchange itself:

- It knows the format and the order of the messages, the chunk sizes and the timeouts.
- It contains no business logic. The service or controller called decides whether a request
  is accepted, and what it does.
- Its state is limited to open streams and connections.
- A class processing incoming requests does not reference the protocol. If it has to exchange
  several messages with the other device, the protocol passes it callbacks. This avoids
  circular references.

Example: `MessageDeliveryService` calls `MessageProtocol.deliver` to hand over a message. On
the receiving device, `MessageProtocol` calls `MessageReceptionService.receive`, with callbacks
to wait for the next chunk and to send a response.

## Helper Classes

Some functions belong neither to a domain object nor to a service, for example because they
work on generated protobuf classes. They go into a class with static methods only, which can
be used by all kinds of classes.

- It is named after what it handles, such as `MessageSignatures` or `DraftOperations`. The
  plural of a domain object, such as `Messages`, does not tell what the class contains.
- It has no state and does not access the device, the network, or files.

## Where Does It Belong?

1. Is it about how messages are exchanged with another device? → network protocol
2. Does it need state which is not persisted, or a thread? → application controller, but
   only for the state and the timing
3. Does it only need the data of a single domain object? → domain model
4. Is it a calculation or conversion without access to the device? → helper class
5. Otherwise → service

## Differences in the Current Code

The following classes do not follow the blueprint yet:

| Class    | Difference                                                                                   |
| -------- | -------------------------------------------------------------------------------------------- |
| `Device` | Combines access to the domain model, the device lock, and starting and stopping the network. |
