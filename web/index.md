---
title: P2P Sync
permalink: /
---
# Your data, on your own devices

Messages, photos, contacts and folders, exchanged directly between your devices and those of your contacts. There is no server, no account, no advertisement and no tracking.
{: .lead}

<div class="screenshots">
  <figure>
    <img src="{{ '/assets/message.png' | relative_url }}" width="720" height="1000" alt="A received message with an attached file">
    <figcaption>Messages with files</figcaption>
  </figure>
  <figure>
    <img src="{{ '/assets/contacts.png' | relative_url }}" width="720" height="1000" alt="The list of contacts">
    <figcaption>Contacts</figcaption>
  </figure>
  <figure>
    <img src="{{ '/assets/folder.png' | relative_url }}" width="720" height="1000" alt="The files of a folder">
    <figcaption>Shared folders</figcaption>
  </figure>
</div>

## What it does

- **Messages** with files of any size. They are delivered as soon as a device of the recipient is found.
- **Contacts** which are the same on all your devices.
- **Photos** of your phone are backed up to your other devices, and shared with your contacts in albums. They can be stored in [smaller files](#smaller-photos).
- **Shared folders** with roles for reading, changing and managing. Other apps can open the files.
- **Works offline.** Changes are merged when the devices meet.
- **Encrypted.** All connections between the devices are encrypted and authenticated.

## Smaller photos

Your photos can take up about 45% less space, normally without a visible difference. The app chooses the compression for each photo separately, and compares the result with the original. The resolution remains, and you can also store your photos unchanged.

[Compare the photos yourself]({{ '/photos' | relative_url }}){: .button}

## What you should know

**The devices have to be in the same network**, such as the Wi-Fi at home. They do not reach each other over the internet or mobile data.
{: .note}

- **You are responsible for your data.** Nobody else has a copy. If you only use a single device and it breaks, everything is lost. Set up a second one.
- **Nobody can restore your access.** Your profile belongs to a key which only exists on your devices.

## Download

There is no released version yet. This page will contain the links once there is one.

### Android

Planned for F-Droid, Google Play and as a download from [GitHub](https://github.com/ruediste/p2p-sync/releases). It requires Android 14.

You can already [build the app](https://github.com/ruediste/p2p-sync/blob/main/doc/android.md#building) yourself.

### Desktop

The desktop application is started from the source code. It requires Git, Java 25 and Maven:

```bash
git clone https://github.com/ruediste/p2p-sync.git
cd p2p-sync
mvn test-compile exec:java
```

On Linux, the folders can also be mounted, so all applications can use the files. See the [instructions](https://github.com/ruediste/p2p-sync#desktop-application).

## Contact

Do you have a question, or does something not work? Create an [issue on GitHub](https://github.com/ruediste/p2p-sync/issues). Issues are public, so do not include personal data.

P2P Sync is developed by Ruedi Steinmann. It is free software, licensed under the [Apache License 2.0](https://github.com/ruediste/p2p-sync/blob/main/LICENSE.txt).
