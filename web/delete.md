---
title: Delete profiles and data
description: How to delete profiles and their data in P2P Sync
permalink: /delete
---
# Delete profiles and data in P2P Sync

There is no account on a server. A profile you create in P2P Sync only exists on your devices, so you delete it there. The developer has none of your data, and therefore cannot delete anything for you.

## Remove a profile from a device

- **Android:** open _My devices_, then _Details and other profiles_, and select _Remove_.
- **Desktop:** open _My devices_, then _Details and other profiles_, and select _Remove profile…_

If you use the profile on several devices, repeat this on each of them. The app first passes the latest changes on to another of your devices. If none can be reached, you can wait or remove the profile immediately.

**If this is the only device with the profile, its messages and contacts are lost, and also the folders nobody else has.** They cannot be restored. An exported access key only contains the identity, not the data.
{: .note}

Delete exported access keys as well. Everybody who has such a file can act as this profile.

## Delete messages, contacts and folders

- **Message:** open it and select _Delete_.
- **Contact:** open it and select _Delete_.
- **File in a folder:** select _Delete_ for the file. It is also deleted for the other members of the folder.
- **Folder:** select _Remove_ in the list of folders, or _Remove folder…_ on the desktop. If the folder has other members, they keep it.

This also deletes the data on your other devices, once they are connected.

## Delete everything

- **Android:** uninstall the app. This deletes everything it has stored on the phone.
- **Desktop:** close the application and delete its database, the file `device.db` in the directory in which you have started it, unless you have chosen another one.

If you keep using the profile on other devices, remove it from this device first. Otherwise, the others continue to wait for it.

## What remains

- Messages and files other people have received remain on their devices.
- The data remains on your other devices with the same profile until you remove it there.
- Files you have saved as a copy or opened in other apps are not deleted.

See also the [privacy policy]({{ '/privacy' | relative_url }}).
