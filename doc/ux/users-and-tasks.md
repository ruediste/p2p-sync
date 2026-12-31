# Users and Key Tasks

This document defines for whom the user interface is designed, and what these people must be able to do without help. The UX reviews and usability tests of the desktop and Android apps are based on it.

**Status:** agreed as basis for the [review](review-2026-12.md). The descriptions of the users are assumptions, and not yet based on interviews or tests.

## Why People Use P2P Sync

- **Digital sovereignty:** the data is on their own devices, and they decide who gets it. No company can read it, block the access or discontinue the service.
- **Backup:** if a device breaks or is lost, the data is still available on the others.
- **Photos:** the photos of the phone are backed up on their own devices, and albums are shared with family and friends, without a cloud service.
- **Exchange:** they share messages and files with people they know.

Sovereignty comes with responsibility: there is no provider who keeps a copy or can restore the access. The app has to make clear what is protected and what is not, without frightening people.

## Users

### Primary: Family and Friends

The user interface is designed for them. They use P2P Sync because somebody they know suggested it.

- They use messengers, email and cloud folders every day, mostly on the phone.
- They want to exchange messages and files with people they know, and have their data on all their devices.
- They do not want to lose photos and documents if a device breaks, but rarely think about it before it happens.
- Photos are often their most valuable data. They take them with the phone, have thousands of them, and are used to a backup which runs by itself.
- They like that no company has their data, but do not accept much more effort for it.
- They do not know what a key pair or a peer-to-peer network is, and do not have to learn it.
- They expect it to work like the services they know: messages arrive at any time and from anywhere, and a lost password can be reset. **Neither is the case here**, so the app has to explain it at the right moment.
- If something does not work, they ask the person who suggested the app, or stop using it.

### Secondary: Technical Users

They choose P2P Sync for digital sovereignty, and want to be able to verify that it works without a server. Often, they also set it up for family and friends, and help them if there are problems.

- They want to know what happens: which devices are connected, what has been synchronized, and why something failed.
- They use several devices, including desktops, and mount the folders to use them in other applications.
- They have to find the cause of a problem on the device of somebody else, sometimes by phone.

## Principles

1. **If the needs differ, family and friends come first.** The main screens have to be understandable without technical knowledge.
2. **Technical information is present, but less prominent.** It is one step away, for example in a "Details" section, and is not removed.
3. **Warnings about losing data or the identity are never hidden as details.** They are written in everyday language, and say what to do.
4. **A problem is first explained by what the user can do about it.** The technical cause is in the details.
5. **It is always visible whether the data is protected.** The app says if data exists only on this device, and what to do about it.
6. **The user stays in control.** The app shows on which devices the data is and who has access to it, in everyday language.
7. **Desktop and Android use the same terms.** The layout can differ.

## Key Tasks

The tasks 1 to 11 must be possible for family and friends without help. Task 12 is for technical users.

"Done when" describes what is observed in a review or a test.

### 1. Get Started

> You have installed the app because a friend recommended it. Set it up so you can use it.

- **Starts with:** a new installation without data.
- **Done when:** the person has an identity in the app, and has decided about the requested permissions knowing what they are for.
- **Has to be understood:** there is no account on a server. The data is on their own devices and those of the people they share it with.

### 2. Add a Second Device

> You use the app on your phone. You would like to have the same messages and files on your computer.

- **Starts with:** one device in use, and a new installation on the other. Test phone to computer, computer to phone, and phone to phone.
- **Done when:** existing messages and contacts appear on the second device.
- **Has to be understood:** use the existing identity instead of creating another one. The QR code or exported file gives full access and must not be shown to others.

### 3. Connect With Another Person

> A friend uses the app too. Make sure you can write to each other.

- **Starts with:** two people with one device each, who do not have each other as contacts. Test both sitting together and at different places.
- **Done when:** both have the other as a contact and can send messages to them.
- **Has to be understood:** what to give to the other person, and that this is harmless, unlike the QR code of task 2.

### 4. Send a Message With a File

> Send a photo to your friend. Has your friend received it?

- **Starts with:** an existing contact. Test with the device of the recipient reachable and not reachable.
- **Done when:** the message is sent, and the person can say correctly whether it has been delivered.
- **Has to be understood:** a message can only be delivered while a device of the recipient can be reached. Currently, both have to be in the same network.

### 5. Share a Folder

> You organize a party together with your friend. Both of you should always have the current guest list and the other documents.

- **Starts with:** an existing contact and some documents.
- **Done when:** the folder is shared, the other person has accepted the invitation, and each sees the files the other has added.
- **Has to be understood:** who can see and change the files, and that deleting a file deletes it for everybody.

### 6. Back Up the Photos of the Phone

> You do not want to lose the photos on your phone. Make sure that they are also on your computer, including those you will take in the future.

- **Starts with:** a phone with many photos and videos, and a computer already set up as second device.
- **Done when:** the existing photos are on the computer, a newly taken photo arrives there without doing anything in the app, and the person finds a certain photo on the computer.
- **Has to be understood:**
  - Which photos are already backed up, and which are not yet.
  - The backup only continues while both devices can reach each other.
  - Photos deleted on the phone are kept in the backup. Deleting them everywhere is a separate action.
- **Currently:** possible, see [Photos](../photos.md). On the computer, a month can be selected. Otherwise, photos cannot be searched, they are ordered by time.

### 7. Share Photos

> Put the best photos of the last holiday into an album for your family. The others should be able to add theirs.

- **Starts with:** photos in the gallery of the phone, and two contacts.
- **Done when:** the others see the photos on their phones and have added some, and only the selected photos are shared.
- **Has to be understood:** who sees the album, that the backup of all photos remains private, and that photos others have received cannot be taken back.
- **Currently:** possible, see [Albums](../photos.md#albums). On the phone, photos can be added to an album from the gallery or from the page _Photos_.

### 8. Free Up Space on the Phone

> Your phone is almost full. Make space without losing any photos.

- **Starts with:** a phone with photos which are backed up, and some which are not.
- **Done when:** there is more free space, all photos still exist on another device, and the person can still get an old photo when needed.
- **Has to be understood:** the difference between removing a photo from this phone and deleting it everywhere. If only one copy is left, it is not a backup anymore.
- **Currently:** possible with the page "Free up space" of the photos. Of the folders, only entire ones can be removed from a phone.

### 9. Find Out Why Something Has Not Arrived

> Your friend says they sent you a file an hour ago, but you do not see it. What do you do?

- **Starts with:** a typical cause, such as different networks, a missing permission, or the other device being switched off.
- **Done when:** the person can say what is missing in their own words, and does the right thing, which can be waiting.
- **Has to be understood:** whether there is a problem at all, and on which side it is.

### 10. Protect the Data Against Loss

> Imagine your phone breaks today. What would you lose? Make sure that you would not lose anything important.

- **Starts with:** a single device in use, with messages, photos and a folder. Test also with a second device which has not downloaded all folders.
- **Done when:** the person can say correctly what would be lost, and everything important is on a second device.
- **Has to be understood:**
  - A second device protects against a broken or lost device, once it has received everything.
  - It does not protect against deleting or overwriting something by accident, as this is synchronized too.
  - The exported key pair only contains the identity, not the data.

### 11. Replace a Broken or Lost Device

> Your phone broke, and you bought a new one. Get your data back.

- **Starts with:** a new installation. Test with another device still available, and with only the exported key pair.
- **Done when:** the available data is on the new phone, and the old one is removed from the devices.
- **Has to be understood:** the data comes from another device, and nobody can reset the access. If a device was lost or stolen, whoever has it may be able to read the data on it.

### 12. Help Somebody Else

> A family member calls you, as nothing has arrived since yesterday. Find out why.

- **Starts with:** a technical user, who can only talk to the other person or look at their device.
- **Done when:** the cause is found using the information in the app.
- **Has to be understood:** where the details are, such as the state of the connection, the devices found and the last synchronization.

## Not Key Tasks

These functions remain available, but may take more steps, and do not shape the main screens:

- using several users on the same device
- choosing which folders are downloaded, except for freeing up space (task 8)
- mounting folders on the desktop
- roles of folder members beyond "can view" and "can change"
- changing the interval of the background synchronization
