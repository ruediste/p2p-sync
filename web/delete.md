---
title: Delete users and data
description: How to delete users and their data in P2P Sync
permalink: /delete
---
# Delete users and data in P2P Sync

There is no account on a server. A user you create in P2P Sync only exists on your devices, so you delete it there. The developer has none of your data, and therefore cannot delete anything for you.

## Remove a user from a device

- **Android:** open _Users_ and select _Remove_.
- **Desktop:** open _Users_ and select _Remove user…_

If you use the user on several devices, repeat this on each of them. The app first passes the latest changes on to another of your devices. If none can be reached, you can wait or remove the user immediately.

**If this is the only device with the user, its messages and contacts are lost, and also the folders nobody else has.** They cannot be restored. An exported key pair only contains the identity, not the data.
{: .note}

Delete exported key pairs as well. Everybody who has such a file can act as this user.

## Delete messages, contacts and folders

- **Message:** open it and select _Delete_.
- **Contact:** open it and select _Delete_.
- **File in a folder:** select _Delete_ for the file. It is also deleted for the other members of the folder.
- **Folder:** select _Remove_ in the list of folders, or _Remove folder…_ on the desktop. If the folder has other members, they keep it.

This also deletes the data on your other devices, once they are connected.

## Delete everything

- **Android:** uninstall the app. This deletes everything it has stored on the phone.
- **Desktop:** close the application and delete its database, the file `node.db` in the directory in which you have started it, unless you have chosen another one.

If you keep using the user on other devices, remove it from this device first. Otherwise, the others continue to wait for it.

## What remains

- Messages and files other people have received remain on their devices.
- The data remains on your other devices with the same user until you remove it there.
- Files you have exported or opened in other apps are not deleted.

See also the [privacy policy]({{ '/privacy' | relative_url }}).
