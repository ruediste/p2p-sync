# Photos

The photos and videos of the phone are backed up on the devices of the user, and selected ones are shared in albums. The behavior and the sketches are part of the [UX concept](ux/concept.md#photos), the tasks to be supported are [6 to 8](ux/users-and-tasks.md#6-back-up-the-photos-of-the-phone). This document describes how to implement them.

**Status:** the main points are [decided](#decisions). [All steps except for 1](#steps) are implemented: the library, the transfer of the full files, the backup of the phone, removing the originals, the recycle bin, all formats on the computer, reducing the size of photos, the albums, and the directory for other applications. What remains to be decided is in [Open Questions](#open-questions). Sizes and durations marked with _about_ are estimates, not measurements.

In this document, _photo_ also means video, unless stated otherwise.

## Principles

1. **A photo is backed up if two devices of the user store it.** The device which has imported it counts too.
2. **Only the own database counts.** The app never relies on a file outside of the `device.db`, neither for deciding whether a photo is stored or backed up, nor for showing it. The gallery belongs to the user and to other apps, which can change or delete its files at any time. Importing a photo therefore always copies it into the `device.db`.
3. **There are two ways to back up**, chosen for each device which imports photos. They are described for the phone, but [apply to computers](#what-a-device-keeps) too:

| | [Pass on to other devices](#passing-on-to-other-devices) | [Keep on this phone](#keeping-on-this-phone) |
| --- | --- | --- |
| Purpose | the phone only needs little additional space | the phone keeps its photos in the app |
| Import | in batches of at most 100 MB | everything, as far as there is space |
| Removed from the `device.db` of the phone | as soon as two other devices keep the photo, or [one](#one-other-device) if the user chooses so | never |
| Originals can be removed from the gallery | once two devices store the photo, or the [one other device](#one-other-device) keeps it | as soon as the photo is copied into the `device.db` |

Removing the originals is optional in both cases, see [Removing the Originals](#removing-the-originals).

## Overview

- **Library:** each profile has one photo library, a sync unit with the devices of this profile only. It is the backup.
- **Album:** a sync unit with the same content and operations, but with members like a [shared folder](shared-folder-storage.md#members-and-roles).
- **Entry:** describes a photo: the metadata, a thumbnail, and the hash of the full file. All devices of the unit have all entries.
- **Original:** the file in the gallery of the phone, or the file imported on the computer. It is only read when importing, and never changed.
- **Full file:** the file which is backed up and shared. It is identical to the original, unless this has been [converted](#converting-other-formats) or [reduced](#reducing-the-size). It is **not** part of the replicated state. Each device decides which full files it stores, and retrieves others when needed.
- **Keeping:** a device keeps a full file if it stores it permanently. This is a setting of each device: all photos of the library, those it has imported, or none, see [What a Device Keeps](#what-a-device-keeps).
- **Passing on:** a device which does not keep a full file stores it temporarily, until two other devices keep it, or [one](#one-other-device) if the user chooses so.
- **Holding:** the replicated information that a device stores a certain full file, and whether it keeps it.

```mermaid
flowchart LR
    gallery[Gallery of the phone] -->|import| phone[device.db of the phone]
    phone <-->|entries, thumbnails, holdings| computer[Computer, keeps all]
    phone -->|full files| computer
    phone -->|full files| second[Second computer, keeps all]
    computer <-->|full files| second
    computer -->|full files on demand| phone
    phone <-->|album entries| other[Phone of a contact]
```

### Why Not a Shared Folder

The obvious solution is a shared folder with a directory per month. It does not fulfill the requirements:

| Requirement                                      | Shared folder                                                               |
| ------------------------------------------------ | --------------------------------------------------------------------------- |
| the phone only stores a photo until others have it | each device stores all files of the folder                                 |
| free up space, but still see all photos          | a device has all files of a folder or none                                    |
| show which photos are backed up                  | acknowledgments show that operations have arrived, but not for a single file |
| previews on a phone which does not have the photos | there are none                                                            |

Downloading only a part of a folder would solve some of this. But a folder has to support changing files at any position, which photos do not need: a full file never changes. Separating the full files from the state is much simpler with this restriction.

What does not depend on the files is reused: `OperationBasedSyncUnit`, the members and roles, invitations, joining and leaving.

## State of a Unit

There are two new `SyncUnitType`s, `PHOTO_LIBRARY` and `PHOTO_ALBUM`, both implemented by `PhotoSyncUnit`. They have the same operations and state, and only differ in who may access them: the library only its owner, whose ID is contained in the ID of the unit, and an album its members. In addition to the participants, the state contains:

| Data     | Key                                         | Value                                                                    |
| -------- | ------------------------------------------- | ------------------------------------------------------------------------ |
| entries  | SHA-256 of the original                       | metadata, the hash and format of the full file, and if it is in the recycle bin the timestamp of the `delete`. Also when it was added. The thumbnail is a second part |
| contents | SHA-256 of a full file, SHA-256 of the original | empty. Finds the entries of a file, also for full files of `add` operations which had no effect |
| timeline | time taken, SHA-256 of the original           | empty. Lists the entries which are not in the recycle bin, the latest first |
| bin      | time of the deletion, SHA-256 of the original | empty. Lists the entries in the recycle bin. The time is the one of the clock, contained in the `delete` |
| holdings | SHA-256 of the full file, short participant ID | whether the device keeps the full file, or only passes it on. The entry exists if the device stores the full file |
| purged   | SHA-256 of an original or a full file          | timestamp of the `purge`. These photos are not added by the backup again |
| removals | timestamp of a `purge`                        | the full files concerned. Used to remove them once the `purge` is [final](#never-losing-a-photo), like for [drafts](messages.md#drafts) |
| settings |                                             | whether photos are [reduced](#reducing-the-size)                         |
| devices    | short participant ID                        | what the device [keeps](#what-a-device-keeps), and whether it has no space left. Without a value, it keeps none. If it keeps all photos, also since when |
| members  | profile ID                                     | role, only for albums                                                    |

The metadata are the file name, the time taken with its UTC offset if known, the width and height, the duration of a video, and who added the photo.

**One full file per entry:** two devices can add the same photo before they have synchronized, and convert it to different files. The `add` with the smaller timestamp counts, the other one has no effect. As operations are applied in the order of their timestamps, all devices get the same result. There is one exception: if no active participant has a holding for the full file of the entry anymore, a later `add` replaces it. This also works in the recycle bin, where the photo then remains. Otherwise, a photo whose full file was lost could not be backed up again from the gallery.

A device which has stored the other file treats it as described in [Never Losing a Photo](#never-losing-a-photo).

**The hash of the original identifies a photo**, whether the full file is identical to it or not. If the same file is added on two phones, or again after installing the app anew, there is a single entry. An edited photo has another hash and is a new one, so the backup also keeps the previous version.

### Operations

Defined in a new `photo.proto`. As in the other units, they are signed with the access key, and applied in the same order by all devices.

| Operation     | Effect                                                                  | Data parts                |
| ------------- | ----------------------------------------------------------------------- | ------------------------- |
| `add`         | adds up to 50 photos. If the entry exists already, it has no effect, except if its full file [was lost](#state-of-a-unit). In any case, records the holdings of the author, if it stores the full files | one thumbnail per photo   |
| `delete`      | moves entries to the recycle bin. Contains the time of the clock        |                           |
| `restore`     | restores them from the recycle bin                                      |                           |
| `purge`       | removes entries from the recycle bin for good. Contains the timestamp of the `delete` it refers to, and has no effect if the photo has been restored or deleted again since. Also removes the holdings of its full files, unless another entry uses them |  |
| `hold`        | the author stores these full files, and keeps them or passes them on. Replaces its previous holding. Has no effect for files no entry uses |                |
| `lost`        | the author does not store these full files anymore. Always has an effect |                           |
| `settings`    | changes the settings                                                    |                           |
| `device`        | the author changes what it keeps, or has no space left                  |                           |
| `memberSet`, `memberRemove` | as in shared folders, only for albums                     |                           |

An `add` tells whether it was made by the backup or by the user. The one of the backup is ignored for photos which are in the recycle bin or have been purged. The one of the user restores the photo, or adds it again. In an album, only the user who added a photo can replace a lost full file, so nobody can replace the photos of others. If somebody else adds a photo which is in the recycle bin of the album, it belongs to the new one from then on, with the full file of the latter.

If a purged photo is added again, there are no holdings at first. A device which still has the full file records a new `hold` after receiving the `add`. Thus nobody relies on files which are already being removed.

Several photos are combined in an operation, as [the number of operations matters more than the amount of data](shared-folder-storage.md#performance). For the same reason, `hold` is recorded for several full files at once: after a minute, 500 files or 50 MB. As a phone which passes photos on waits for it, it is also recorded as soon as nothing more is available to be retrieved.

A `hold` or `lost` only affects the holdings of its author. A holding **only counts if the author is an active participant** of the unit. This is checked when reading it, and not by removing the holdings, as operations of a device being removed are still applied.

In the `PROFILE` sync unit, there are new operations to set and remove albums. The library needs none, see [below](#creating-the-library).

### Creating the Library

The library is created together with the profile, in the same transaction as the [`PROFILE` sync unit](core-concepts.md#profile-sync-units). It is empty until photos are added. Its ID is derived in the same way: the `ProfileId` takes the place of the `ParticipantId`, and the counter is 1 instead of 0.

- Every device of the profile knows the ID without any operation, and there can never be two libraries.
- A device which imports a profile never creates the library, but joins the existing one, like the `PROFILE` sync unit. Until this is completed, no photos can be added on this device.
- All devices of the user take part in the library, whether the backup is switched on or not. Switching it on is a local setting of each phone.
- Profiles created before this exists have no library. As the project is in early development, they have to be created again.

The albums of a profile are in a list like the [folders](shared-folder-storage.md#folders-of-a-profile), with a label only seen by this profile.

## Formats

Full files are only stored in a few common formats:

| Kind   | Formats                                    |
| ------ | ------------------------------------------ |
| Photos | JPEG, HEIC, PNG, and WebP and AVIF without animation |
| Videos | MP4 with H.264, H.265, VP9 or AV1          |

Files in these formats are not converted when they are added. In particular, a JPEG is never converted to AVIF, although this would save space: it would lose quality, and take long for thousands of photos. A JPEG is only changed if the user has chosen to [reduce the size](#reducing-the-size), and remains a JPEG.

Some computers and older devices cannot open HEIC or AVIF, or play H.265, VP9 or AV1. They show the [display preview](#display-previews) instead if another device can supply it, and the full file can still be saved.

The format is determined by the content of the file, not by its name or the media type reported by the gallery. Every device checks the format named in an `add` operation, and ignores entries with others.

### Converting Other Formats

Files in other formats are converted when they are added. The device which adds the photo does this once, so all others only have to deal with the formats above.

| Original                                             | Full file                                                             |
| -------------------------------------------------- | -------------------------------------------------------------------- |
| GIF and BMP without animation                      | PNG, without loss                                                    |
| photo with transparency, in any other format       | PNG                                                                  |
| animated GIF, WebP or AVIF                         | MP4 with H.264, without sound                                        |
| RAW (DNG)                                          | JPEG with a quality of 95 and all pixels                             |
| video with a supported codec in another container, such as WebM or MKV | MP4. The video is copied without compressing it again |
| video with another codec, such as VP8 or MPEG-2    | MP4 with H.264, in the same resolution                               |

- **Metadata** are copied, including the time taken and the location. If the time is not known, that of the gallery is used, and never the one of the conversion.
- **What gets lost:** a conversion to JPEG or H.264 loses some quality, although hardly visible. The possibilities to develop a RAW photo are lost completely.
- **The original** in the gallery is not changed. After [removing it](#removing-the-originals), **only the converted version remains**. The app says so before removing it.
- **Sound:** AAC and Opus are copied, everything else is converted to AAC. Not every player supports Opus in MP4. The `MediaMuxer` of Android can write neither VP9 nor Opus to MP4, so the app uses the one of [Media3](https://developer.android.com/media/media3/transformer).
- **Videos** which have to be compressed again are only converted while charging or while the app is open, as this takes long.
- **RAW and JPEG:** if a camera stores both, only the JPEG is added. The RAW file is treated like one which cannot be converted. The same applies if Android can only read the smaller preview contained in a RAW file, as pixels would be lost.

### Files Which Cannot Be Converted

Neither Android nor the libraries on the computer can decode every format, and files can be damaged. These are **not backed up**. As nobody should believe otherwise:

- The page _Photos_ tells how many files are concerned: "3 files could not be backed up, and are only on this phone". They can be listed, with the reason.
- They never count as backed up, and their originals are never removed.
- They can still be stored in a [shared folder](shared-folder-storage.md), or sent as a message.
- The failure is remembered with the hash. The file is only tried again after an update of the app or of Android. If there is only a temporary reason, such as missing space, it is tried again by the next scan.

## Reducing the Size

The user can choose to back up smaller files, with a loss of quality. This is a setting of the library, so it is the same on all devices of the user, including the computer. It is asked when switching on the backup, with _Best quality_ preselected. On a further phone, the current setting is preselected:

- **Best quality:** the full file is identical to the original, or [converted](#converting-other-formats) with as little loss as possible.
- **No visible difference:** photos are compressed more, with the [target](#choosing-the-compression) 85. About 45% of the space is saved.
- **No visible difference unless enlarged:** the target is 75, and about 68% of the space is saved. In a blind comparison by one person, no difference was seen at the original size, but in most photos at 400%.
- **Own target:** a number from 50 to 95. At 90, only about 12% of the space is saved. Below 75, differences become easier to see.

Except for _Best quality_, the resolution remains, and only the compression changes. The savings are those of the 89 photos of the [report](../spikes/photo-reduction/report.md#target-and-size), the one for 75 is interpolated. They are much lower for photos sent by a messenger. The choices can be [compared](#comparing-with-own-photos) using own photos.

| Original                                          | Full file                                                              |
| ----------------------------------------------- | --------------------------------------------------------------------- |
| JPEG                                            | reduced                                                               |
| formats which are converted to JPEG             | converted with a very high quality, and then reduced. The target is relative to the converted photo |
| PNG, HEIC, WebP, AVIF                           | unchanged. HEIC, WebP and AVIF are compressed well already. PNGs are mostly screenshots, for which JPEG hardly saves anything |
| motion photos, panoramas and 360° photos   | unchanged, as the video or the information for showing them would be lost |
| videos                                          | not reduced, see [Decisions](#decisions)                              |

- If the reduced photo is not at least 20% smaller than the original, the full file is identical to the original. This is also the case for a JPEG with less than 1 bit per pixel, which is not even tried, and for incomplete files.
- **A photo is only reduced once.** Each repetition would lose more quality, as only the previous file is known. Reduced photos are therefore marked by a comment in the file.
- The metadata are copied, including the color profile. A photo whose HDR information or colors, such as CMYK, cannot be preserved remains unchanged.
- The files in the gallery are never changed. After [removing them](#removing-the-originals), only the reduced version remains, as for converted ones.
- Changing the setting only affects photos added afterwards. Those which are reduced already remain so.
- An album uses the full file of the library. If the photo is not in the library, the setting is applied when adding it to the album.
- If a photo cannot be reduced, for example because the memory is not sufficient, it is added unchanged.
- The setting stores the [target](#choosing-the-compression) as a number, 0 for _Best quality_. Those offered by name are in `PhotoQuality.CHOICES`. All others are own targets, which every device applies and shows with the number.
- Files imported on the computer are reduced in the same way. The files on the disk are not changed.

### Choosing the Compression

The values are the result of measurements with 99 public photos, see the [report](../spikes/photo-reduction/report.md) for [ruediste/p2p-sync#14](https://github.com/ruediste/p2p-sync/issues/14). `PhotoReducer` in `core` searches the compression, using the metric in `Ssimulacra2`. The encoder is in the directory [native](../native/README.md).

Fixed values do not suit all photos: the same JPEG quality leaves visible errors in a smooth sky, and wastes space for a meadow. Therefore, the quality is determined for each photo, by comparing the result with the original using a metric which imitates human vision.

- **Metric:** [SSIMULACRA 2](https://github.com/cloudinary/ssimulacra2). It was developed for judging compressed photos, and returns a value of up to 100, which means identical. According to its authors, an average person does not notice a difference in full size and at normal distance from 80 on when comparing side by side, from 85 on when the images are swapped in place, and from 90 on even when flickering between them.
- **Target:** 85 is the one without a visible difference. At 90, only 12% of the space would be saved instead of 45%. According to other metrics, differences can be visible at 85 if a photo is enlarged to twice its size. In a [blind comparison](../spikes/photo-reduction/report.md#limits-of-the-target) of 12 photos by one person, none was seen, also when enlarged.
- **Format:** JPEG created by [mozjpeg](https://github.com/mozilla/mozjpeg) with a chroma subsampling of 4:2:0, on the phone and the computer. It makes the app about 0.3 MB larger. AVIF would save 52% instead of 45%, but takes about twice as long on a phone, and not every program can open it.
- **Resolution:** always the one of the original. With fewer pixels, most photos cannot reach the target. The others need a higher quality, and their files get larger instead of smaller.
- **Quality:** the lowest one reaching the target is searched between 50 and 98, starting at 91. If the target cannot be reached, the full file is identical to the original.
- **Worst part counts:** the metric is calculated for tiles of 512 x 512 pixels, and the worst one has to reach the target. Otherwise, a large sharp background could hide errors in a face. This also limits the memory needed.
- **Speed:** the search only uses 16 tiles, including the smoothest and the most detailed ones, and after the first step only the worst 8 of them. The result is then verified with all tiles, and the quality increased if necessary. A photo of 12 megapixels took about 14 seconds on a phone. The search has become faster since, which has not been measured on a phone yet. 10000 photos thus take a day or more. On a phone, if more than 50 photos are waiting, they are therefore only reduced while charging or while the app is open. On the computer, importing takes about 10 seconds for each photo.
- **Very large photos:** on a phone, photos with more than about 50 megapixels remain unchanged, as they need too much memory and time. The limit is lower if less memory is available. On the computer, it is 100 megapixels.
- **Memory:** a decoded photo needs 4 bytes per pixel. Encoding it needs another 8, and so do the decoded result and its decoder. Showing a part of a result at the same time needs 3, as the whole file is a progressive JPEG. Android ends an app without an exception if there is not enough, so 15 bytes per pixel and a reserve of 150 MB have to be available. This is checked again for each quality. Only one photo is reduced at a time, also if the backup runs while comparing photos. The metric uses at most half of the heap, which limits the number of threads, and the Android app asks for a large heap.
- **Errors only concern a single photo.** If there is not enough memory for reducing it, it is added unchanged. If there is not even enough for reading it, the others are added, and it is tried again by the next scan.
- **Cancelling:** the search and the comparison end after the current tiles. Encoding the whole photo cannot be interrupted, and takes about 4 seconds for 12 megapixels and 16 seconds for 48 on a computer. The user interface does not wait for this, and the result is discarded.
- **Computers without encoder:** it is only included for Linux on x86_64. Others add photos unchanged.

The metric and the search are implemented in Java as part of `core`, so the phone and the computer use the same rules. The metric can be tested without a phone, and needs no additional library.

### Comparing with Own Photos

Before choosing the quality, the user can compare it using own photos: in the photo settings of both apps, and on the phone also when switching on the backup. `PhotoComparisonAppCtrl` reduces the chosen photos with the targets 85 and 75, and with an own target if there is one.

- **Exactly what would be stored:** the same code is used as for the backup (`JpegReduction`). A photo which has to be converted is compared with the converted one, as the target is relative to it. If a photo is not reduced, the reason is shown.
- **Nothing is added to the library.** The files are in a temporary directory, which is deleted when leaving the comparison.
- **One photo after the other:** it is decoded once for all targets, and the results appear as they become available. Changing the own target does not repeat the others. After cancelling, the results so far remain.
- **Progress:** the bar includes the progress within a photo (`PhotoReducer.Observer`). The number of steps of the search is not known in advance, so it is an estimate: the search counts as the first half, and comparing all tiles as the second one. The name of the photo is shown too. The same applies to adding photos on the computer, and to the backup on the page _Photos_ of the phone.
- **Pixels:** at 100%, one pixel of the photo is one pixel of the screen. 200% and 400% enlarge the pixels without smoothing. The view starts at the part with the lowest score (`PhotoReducer.Result.worst`), and keeps its position when switching between the targets.
- **Memory:** only the visible part is decoded, with a margin for moving it (`PhotoPosition`). Both versions are replaced at the same time.
- **Blind test:** the user has to find the original, without knowing the target. The order of the photos and of the two versions is random (`BlindTest`). The summary shows the answers for each target and enlargement, and is not stored.
- **Not available** if there is no encoder, which is the case on computers other than Linux on x86_64.

## Previews

There are two previews:

| Preview       | Size                            | Created                                        | Stored                                                |
| ------------- | ------------------------------- | ---------------------------------------------- | ----------------------------------------------------- |
| **Thumbnail** | 320 pixels, about 15 KB         | by the device which adds the photo               | in the entry, thus on all devices                       |
| **Display**   | 2048 pixels, about 400 KB       | when needed, by any device with the full file    | in the [cache](#display-previews), or downloaded in advance |

- They are created for all formats, on the phone by Android, and on the computer using [libraries](#libraries-on-the-computer).
- Both are JPEG files, so every device can show them. Videos have a still image only.
- With 10000 photos, the thumbnails use about 150 MB on each device.
- Previews contain no metadata, in particular no location. The orientation is applied to the image.

### Display Previews

No device has to have the display previews of the library or of an album. If one is needed:

1. It is taken from the cache.
2. If the device has the full file, it shows this one, or creates the preview from it.
3. Otherwise, it requests the preview from another device, which takes it from its cache or creates it. The own devices are asked first.
4. If this is not possible, for example without connection, the enlarged thumbnail is shown, with the hint "Connect to _Computer at home_ to see this photo in full quality".

**Cache:** previews which have been created, retrieved or viewed are stored in the cache of the [content store](#storing-full-files-and-display-previews), if no unit holds them. Its size is 500 MB, thus about 1200 photos, and can be changed in the settings. If it is full, the contents which have not been used for the longest time are removed. Full files of other devices which have been viewed are part of the same cache.

**Passed on photos:** when the full file is removed from the phone, its preview is added to the cache, so recent photos can be viewed without connection. The time the photo was taken is used as time of the last use. A large import of old photos thus does not displace what the user has viewed recently.

**Downloading in advance:** the user can choose to have the previews available before viewing them, and without connection. These are settings of each device:

| | Choices | Default |
| --- | --- | --- |
| Library | off, photos of the last 12 months, all (about 4 GB for 10000 photos) | off |
| Each album | off, on (about 80 MB for 200 photos) | off |

These previews are held by the unit, so they do not count towards the size of the cache, and are not removed when it is full. When switching this off, they are not held anymore and become part of the cache. Devices with the full file do not download the preview, but create it when needed.

**Not part of the state:** the hash of a display preview is not known in advance, as different devices create different files. Previews are therefore neither replicated nor count as holding, and can be created again at any time. The receiving device only checks that it is a JPEG file of at most 2048 pixels and 2 MB. In an album, another member could therefore supply a wrong preview. The full file is always verified.

## Storing Full Files and Display Previews

`PhotoContentStore` stores full files and display previews in the `device.db`. There is one per device, shared by the library and all albums. It is local: neither part of the operations nor of the snapshots, and not transferred when joining.

A _content_ is identified by the SHA-256 of the full file and the kind, full file or display preview. Each one is stored once, regardless of how many units use it. The store consists of:

| Data       | Structure                                                   | Key                                 | Value                                                                            |
| ---------- | ----------------------------------------------------------- | ----------------------------------- | -------------------------------------------------------------------------------- |
| contents   | [`TypedBlobPartMap`](data-storage.md#blob-parts)              | SHA-256, kind                       | part 0: holding counter, size, and time of the last use. Part 1: the data        |
| cache      | B-tree                                                      | time of the last use, SHA-256, kind | size. Contains exactly the contents with a counter of 0, the least recently used first |
| held       | B-tree                                                      | unit, SHA-256, kind                 | empty. Which contents each unit holds. The counter is the number of these entries |
| incoming   | `TypedBlobPartMap`                                            | temporary number                    | part 0: unit, kind, and expected SHA-256 and size if known. Part 1: the data received so far |
| cache size | single value                                                |                                     | total size of the contents in the cache                                          |

**Holding counter:** the number of units on this device which hold the content.

- A unit starts holding a content as soon as it is complete, and records the `hold` for the others afterwards. It stops because of a `lost`, a [final](#never-losing-a-photo) `purge` or leaving. The counter is changed in the same transaction as this. It does not change when operations are applied again while merging, or when a holding changes from passing on to keeping.
- A display preview which is [downloaded in advance](#display-previews) is held in the same way by the unit, but without an operation, as this is a local setting.
- **Above 0:** the content is not part of the cache, and never removed by the store.
- **At 0:** the content becomes part of the cache. The unit can also request to remove it at once if no other unit holds it. This is used after a `purge`, and for the full files which have been passed on.

The store thus manages the cache by itself: when something is added to it and the limit is exceeded, it removes the least recently used contents. It does not have to know anything about the units, and these do not have to know about the cache. When to hold a content is decided by the units, see [Never Losing a Photo](#never-losing-a-photo).

The usual layout of blobs applies: data blocks of 4 KiB, from 512 KiB on combined in external extent blocks of 2 MiB. Content is written and read in ranges, so a large video never has to fit into memory.

**Incoming content** is separate until it is complete, whether it is retrieved from another device, copied from the gallery, or created by converting. The hash is often only known at the end, and a large file is written in many transactions.

1. The data is written in steps of at most 1 MiB per transaction, so the device is not blocked. The number of bytes received is the offset to continue at.
2. When it is complete, its hash is compared with the expected one.
3. In a single transaction, it is moved to the contents without copying the data, and held by the unit. When importing, the `add` is authored in the same transaction.

Incoming content is never supplied, shown, or recorded as a holding. At the start, unfinished imports are removed, and unfinished transfers if no entry needs them anymore.

**Reserve:** new content is only accepted if 1 GB, or 5% of the storage if this is more, remain free afterwards. This applies to all devices and all kinds of content, and is checked before starting, using the size of the file. A full disk would block the entire device, including messages. As the `device.db` never gets smaller, its unused blocks count as free. If a device does not accept content for this reason, it records this with a `device` operation, so the other devices can show it.

### What a Device Keeps

Each device has its own setting, with the same choices on phones, tablets and computers. It is part of the [state](#state-of-a-unit) of the library, as the other devices have to know where photos can be passed on to. A computer records _all photos_ once it has created or joined the library:

| Keeps                      | Typical use                                      | Full files in the content store                                          |
| -------------------------- | ------------------------------------------------ | ------------------------------------------------------------------------ |
| **all photos**             | default on computers. Also for a tablet or phone with enough space | all photos of the library, retrieved from other devices      |
| **those imported here**    | _keep on this phone_, or a laptop used for importing | photos imported on this device, permanently                                |
| **none**                   | _pass on to other devices_, a phone without backup, or a computer with little space | photos imported on this device, until two other devices keep them, or [one](#one-other-device) |

In addition, viewed photos are in the [cache](#display-previews). It is never recorded as a holding, as its content can be removed at any time.

The settings also apply to the [albums](#albums): only devices which keep all photos store the full files of other members.

**Backed up** means that two active devices of the user have a holding for the photo, also if it is converted or reduced. This device counts too, and it does not matter whether the devices keep it or pass it on: a device passing it on normally only removes it when two others keep it. If the user has chosen that [one other device](#one-other-device) is enough, the photo is not backed up anymore after this. Devices of other members of an album never count. This is derived from the state, so it also works offline. If a device is removed, the photos of which only one copy remains are shown as not backed up again.

**Where to choose:** _all photos_ is only offered in the [photo settings](ux/concept.md#photo-settings), which exist on every device, also without backup. When switching on the backup of a phone, only the other two are offered.

**On a computer**, _all photos_ is preselected. If it keeps none, imported files are passed on with the same [limit](#passing-on-to-other-devices) as on a phone, and the rest of the import waits. The files on the disk are not removed in any case.

**At least one device should keep all photos.** Otherwise, photos passed on have no destination, and remain on the device which has imported them. If the user changes the setting of the last such device, the app says so, and how many photos would not be backed up anymore.

**Imported here:** each device remembers locally which photos it has imported (`PhotoSourceStore`), also after it has passed them on. When changing from _all photos_ to _those imported here_, it thus knows which ones to keep.

**Changing the setting:** when a device keeps less than before, it records this for the photos concerned, and then removes them like any others it passes on. If it keeps more, nothing already stored is removed anymore, and with _all photos_ the missing ones are retrieved.

### Transferring Full Files

The new protocol `/p2p-sync/photo-content/1.0.0` retrieves content from another device. It is separate from the [Sync Protocol](core-concepts.md#sync-protocol), as full files are not part of the operations.

1. **Request.** Contains the unit and a list of up to 500 items, each with the hash, the kind of content, and the offset to continue at after an interruption.
2. **Check.** The responding device requires a [proof](core-concepts.md#profile-proofs) of a profile which may access the unit: the owner for the library, and a member with any [role](#albums) for an album. The content has to belong to an entry of this unit.
3. **Response.** A single stream with the items in the order of the request. Each one starts with a status, followed by the content in chunks of up to 64 KiB:
   - _content:_ with the size
   - _not available:_ the device does not have it, or cannot create the preview. The next device is asked.
   - _not now:_ the device has it, but its [limit for this window](#large-backups-and-sync-windows) is reached. All remaining items are answered in this way. Added with these limits, in step 3.
4. **Verification.** The receiving device compares the size and the hash of a full file. Only then it becomes available, see [Incoming content](#storing-full-files-and-display-previews).

The receiving device can end the stream at any time, for example if the user looks at another photo. It asks again after new entries or holdings have been received, at the start of each window, and otherwise with the same increasing delays as the sync protocol after an error.

The receiving device decides what it retrieves, in this order: what the user is looking at, then full files, and finally the display previews to be [downloaded in advance](#display-previews). The full files of devices which pass them on come first, as these wait for it, then the latest. A device keeping all photos retrieves everything it is missing, from any device which has it. The second computer can thus get the photos from the first one, and the phone only has to send them once. Operations are not delayed by this, as they are transferred at the same time by another stream.

These two conditions are sufficient. It does not matter for which unit the content was stored, or whether it is only in the cache. A member could add an entry with the hash of a photo which is only in the library of another member, and then retrieve it. But a hash cannot be guessed, and whoever knows it has had access to the photo or its entry before. What remains is that a member who has a file can find out in this way whether another member has it too. This is accepted.

### Never Losing a Photo

1. **A device never removes a full file it keeps**, neither to free space nor because others have it. Apart from a full file which has been replaced (see 3), there are only two reasons: the photo has been purged, or the user removes the library or the album from the device.
2. **A device passing on a full file only removes it once two other devices of the user keep it**, or one if the user has chosen that [one other device](#one-other-device) is enough. The [holdings](#state-of-a-unit) in the state decide this. An active participant is considered present, whether it can be reached or not, and is not asked again. Holdings of devices which only pass the photo on are not sufficient, so two of them never rely on each other. The removal and the `lost` operation are a single transaction.
3. **A full file which is not the one of the entry** remains if another device has [added the same photo earlier](#state-of-a-unit). It is only removed once this device has the full file of the entry, or as many others keep that one as required when passing on. A device keeping the photo retrieves it. If nobody has a holding for the full file of the entry anymore, the device adds its own one again, which then replaces it. It only does this if the operation has an effect. If not, because the photo was purged or added to an album by another user, it releases its file.
4. **A purge has to be final.** The content is only removed once all active devices have [acknowledged](core-concepts.md#log-truncation) the `purge`, no entry uses the file, and nothing is being merged. This is checked after merging, and never while applying operations. Before, a `restore` of a device which was offline could still arrive. Until then, the photo is not shown, but its content remains. This also applies to a photo which was imported while another device has purged it, so its `add` has no effect: the content is removed once the `purge` is final.
5. **The content store is compared with the state** after merging operations, and at the start. Only complete content which an entry uses is considered:
   - The unit holds a full file, but there is no holding of this device: a `hold` is recorded.
   - There is a holding of this device, but the full file is missing or damaged: `lost` is recorded, so this copy does not count anymore, and it is retrieved again if it is to be kept.

**An old copy of the `device.db`** is not supported, as for the [other units](core-concepts.md#log-truncation). The device has forgotten its latest operations, so its `lost` might not reach the others. It has to be removed from the devices and added again.

**Leaving is permanent.** If a device has left the library or an album, this unit does not hold any content anymore. What no other unit holds becomes part of the cache, and is removed when its limit is exceeded. If it joins again later, it starts without holdings and retrieves what it needs. Photos which were only on this device are lost, which the user is told [before removing it](#removing-the-library-from-a-device).

**Removed by others:** a device which returns after its participant has been removed normally [joins again](core-concepts.md#returning-devices) and replaces its data. This can also happen without anybody removing it, if the device which has added it was removed before the others knew the new one. Photos which are only on this device would be lost. Therefore, the library and albums are treated like [shared folders](core-concepts.md#excluded-devices), and not like the data of a profile:

1. The unit is _excluded_. The device keeps all data and full files, and the photos can still be viewed. Nothing is imported, passed on or removed, including originals.
2. If all changes have been received by others, and each full file on this device is held by another active device according to its own state, it joins again without asking. Devices which are removed according to the [rejection](core-concepts.md#conflicting-removals) do not count, such as a lost laptop this device still considers active.
3. Otherwise, the user has to agree: "This phone was removed from your devices. 120 photos are only here." They can be saved to the gallery, or to a directory on a computer, before continuing.
4. After joining again, photos which are still in the gallery are imported by the next scan. Those exported on a computer can be imported again.

**Not covered:** if the user removes photos or devices, or changes what they keep, on several devices before these have synchronized, each device decides with the state it knows. The last copies can be lost in this way. This is accepted, as it requires several actions of the user, and preventing it would require the other devices to be reachable. The same applies to a device which is broken or lost, but not removed yet: it still counts.

#### Removing the Library From a Device

Happens when the user removes the profile from a device. Using the holdings, the app determines how many photos would then only remain on one device, and how many would be lost. If there are any, the user can cancel, wait, or continue after a separate confirmation. The device then leaves the library and the albums no other profile of this device takes part in, and removes the content. With the participant, its holdings do not count anymore. The profile itself is only removed after another device has received this, as for folders: without the key, the device could not leave anymore, and its holdings would count forever.

**Uninstalling the app** or deleting its data removes the `device.db` without the app being able to prevent it. Photos which are only stored there are lost. The page _Photos_ therefore shows how many are not backed up, and Android is told to offer keeping the data when uninstalling (`hasFragileUserData`).

If a lost device is removed by another one, the dialog tells how many photos are only on the lost device. The user only removes it from the profile. As the participants of the library have other ids, each device records its participant of the `PROFILE` unit in the library (`profileParticipantId`). The next device which changes the library then removes the lost one from there too, so its holdings do not count anymore.

When leaving an album, the user is asked whether to save the photos to the library.

## Backup on the Phone

The user chooses the albums of the gallery, one of the two ways, the [quality](#reducing-the-size), and whether the originals are removed.

### Passing On to Other Devices

The phone only stores the photos until two other devices keep them:

1. A batch of photos is imported: copied into the `device.db`, with their thumbnails, and added to the library.
2. The other devices retrieve them, directly or from each other, and record a `hold`.
3. As soon as the phone receives the `hold` of two of them, or [one](#one-other-device) if chosen, the full file of the photo is removed from the `device.db`. The thumbnail remains, and the display preview is added to the [cache](#display-previews).
4. The space is used for the next photos.

- **Limit:** at most 100 MB are waiting on the phone. This is a rolling limit: the next photo is imported as soon as there is space for it, and not only after the entire batch. A single file larger than this, such as a long video, is imported when nothing else is waiting. The limit only applies to the backup and to importing on a computer, and not to photos the user adds to an album.
- **Two other devices are required** which keep all photos. If there are fewer, or one of them is not reachable for a long time, the import stops after the first 100 MB. With a single one, the app offers that [one other device](#one-other-device) is enough. Without any, passing on is not possible. If one is removed later, or has not been reached for a week, the page _Photos_ tells that the backup is waiting for it.
- **Photos not imported yet** only exist in the gallery. While traveling, these can be all but the first 100 MB.

#### One Other Device

Many users only have a phone and a computer. They can choose that a single other device is enough, so the phone gets free space nevertheless.

- **No backup:** after the phone has removed its copy, the photo is only on the computer. This does not change the definition of [backed up](#what-a-device-keeps): these photos are never shown as backed up. While the original is still in the gallery, there is a second copy in fact, but the app does not rely on it.
- **Warning:** the choice is never preselected, and needs a separate confirmation: "Your photos are then only on _Computer at home_. If it breaks, they are lost." If the originals are removed too, the confirmation says so.
- **Permanently visible:** the page _Photos_ shows "2,276 photos only on _Computer at home_", with the hint to add another device. They are counted separately from those which still wait for a transfer.
- **Adding another device later:** if it keeps all photos, it retrieves them from the computer. They are then backed up without doing anything on the phone. The app offers to require two devices from now on.
- It is a local setting of the phone. Changing it back only affects photos the phone still stores, and those whose original is still in the gallery: these are imported again, until two devices keep them.

### Keeping on This Phone

The photos are imported and remain in the `device.db`. This also works with a single other device, or without any at first.

- **Space:** as long as the originals are in the gallery, the photos use the space twice. If they are removed, the app contains the only version on the phone, and other apps do not see it anymore. "Save to gallery" copies it back.
- **Little space:** the import stops when the [reserve](#storing-full-files-and-display-previews) is reached. The page _Photos_ says so.
- **Backed up** are the photos once one other device has them, as the phone itself is the second one.

### Permissions

| Permission                                  | Needed for                                            | If missing                                                    |
| ------------------------------------------- | ----------------------------------------------------- | ------------------------------------------------------------- |
| `READ_MEDIA_IMAGES`, `READ_MEDIA_VIDEO`     | reading the gallery, and noticing new photos          | no backup                                                     |
| `ACCESS_MEDIA_LOCATION`                     | reading the unchanged file                            | no backup, see below                                          |
| `READ_MEDIA_VISUAL_USER_SELECTED`           | keeping the access if only selected photos are allowed | the access is only temporary                                 |

- **Location:** without this permission, Android removes the location from the photos an app reads. The backup would be incomplete without anybody noticing, and removing the photo from the phone would lose the location for good. The files are therefore read using [`setRequireOriginal`](https://developer.android.com/training/data-storage/shared/media#media-location-permission), which fails without it.
- **Selected photos only:** Android lets users allow the access to individual photos. New photos are not included, so this is not a backup which runs by itself. The page _Photos_ says so, and offers to change it. The selected photos are backed up nevertheless.
- **Deleting:** needs no permission, as Android asks the user each time. See [Removing the Originals](#removing-the-originals).

**Google Play** only allows the first two permissions if the core functionality of the app requires broad access to photos. The [policy](https://support.google.com/googleplay/android-developer/answer/14115180) mentions gallery apps, but not backups. A declaration has to explain why the photo picker does not suffice: it neither shows new photos nor lets the backup run by itself. Whether this is accepted is only known after submitting it, so this should be tried early. The app uses these permissions from the start, and not the photo picker: the picker removes the location by default, so the same photo would have another hash and be added twice. F-Droid has no such rule.

If it is refused, the version for Google Play can only offer adding photos by the photo picker, or by sharing them from the gallery. This suffices for albums, but not for the backup.

### Finding New Photos

`MediaStore` lists the photos of the gallery with their albums. The user chooses which of these are backed up. The camera is preselected.

1. A scan starts when the app is opened, at the start of each [sync window](android.md#sync-windows), and when Android reports a change while the app is open.
2. It only considers files changed since the last scan, using [`getGeneration`](https://developer.android.com/training/data-storage/shared/media#detect-updates-media-files). If `getVersion` has changed, all files are examined.
3. New files are hashed. Files which are still being written (`IS_PENDING`) are skipped. If the hash is the one of an original or a full file which is known already, the file belongs to this entry. If the photo is in the recycle bin or has been purged, nothing is imported. Otherwise, it is only imported again if this phone does not store it, and fewer other devices keep it than required: two, or [one](#one-other-device) if chosen. If the file is the full file of the entry, it is stored unchanged, and neither converted nor reduced again.
4. The others are imported, starting with the latest: the file is copied into the `device.db`, while calculating the hash of what is copied. Changes of the file afterwards do not matter. The thumbnail is created, and the full file is [converted](#converting-other-formats) or reduced if needed. In this case, only the result is stored, and not the original.
5. The entries are added in groups of up to 50, in the same transaction as their content, so the first ones are visible on the computer while the import continues.

The generation, and the hash of each file, are stored locally in the `device.db` (`PhotoSourceStore`). They are not replicated. They are only used for finding what has to be imported and which originals can be removed, and never for deciding whether a photo is stored or backed up.

**Comparing everything:** only looking at new files is not sufficient, as older ones could then silently never be backed up. All files of the selected albums of the gallery are compared with the entries when the selection has changed, when the device has joined the library again, and once a day. The generation is only saved after the entries of the files have been added.

**Counting:** the page _Photos_ shows two numbers: the files of the gallery which are not imported yet, and the imported photos which are not backed up yet. If [one other device](#one-other-device) is enough, the photos which are only there are shown as a third number. The first one has to look at the gallery, as the app does not know anything else about these files. They are not part of the timeline.

A photo missing in the gallery has been deleted by the user, or its original was removed by the app. In both cases nothing changes in the library, as decided.

### Large Backups and Sync Windows

If the user has agreed to synchronize in the background, a [window](android.md#sync-windows) lasts at most 10 minutes, or 2 hours while charging, and all of them together 5 hours per day. At about 10 MB/s, 10 minutes are enough for about 6 GB. New photos therefore fit easily, and a first backup of 50 GB takes about one and a half hours while charging, which fits into a single window. When passing photos on, both other devices have to be reachable during this time, and it takes longer, as the import waits for the holdings after every 100 MB. How much longer has to be measured. To not drain the battery:

- **App open, or charging:** no limit for the amount of data. While charging, a window can last up to 2 hours, unless it was opened by a job of Android.
- **Importing keeps the window open**, also while a photo is hashed or converted and nothing is transferred. Without this, it would end after 30 seconds.
- **Otherwise:** at most 200 MB of full files per window. Entries and thumbnails are always exchanged.

The transfer continues where it was interrupted, also within a video. The page _Photos_ shows how many are missing and what the backup is waiting for: "Continues at home", "Continues while charging, or while the app is open".

As without [relays](relays.md) devices only reach each other in the same network, there is no backup while traveling.

## Removing Photos

### Removing the Originals

Removes the files from the gallery. The photos remain in the library. This is an option of the backup, which is off by default. Without it, the user can do the same once on the page "Free up space".

**When an original can be removed:**

| Way | Condition | Copies at this moment |
| --- | --- | --- |
| pass on to other devices | the photo is [backed up](#what-a-device-keeps): two devices store it, one of which can be this phone | at least two |
| pass on, [one other device](#one-other-device) is enough | the other device keeps the photo | **only one**, after the phone has removed its copy |
| keep on this phone | the full file is in the `device.db` of this phone | possibly **only one**, until another device has it |

In the last case, a photo can be lost if the phone breaks or the app is uninstalled before another device has it. It is the same for a photo in the gallery without backup, except for uninstalling. The app says so when switching this on.

The user chooses what to **keep in the gallery** nevertheless. Both are local settings of the phone, and are remembered:

- **Recent photos:** those taken or added to the gallery during the last 30 days by default. The choices are nothing, 30 days, 6 months and a year. Other apps only find photos in the gallery, and recent ones are used most. As the time of adding counts too, a photo which was just saved back to the gallery is not removed again.
- **Albums** of the gallery, none by default. Photos marked as favorite in the gallery (`IS_FAVORITE`) are offered like an album.

**How it is done:**

1. If the photo is on this phone, the full file is read from the `device.db` and its hash compared, after it has been written to the storage. Otherwise, the holdings of the other devices suffice. No device has to be reachable for removing an original.
2. The file in the gallery is hashed again. If it has changed, it is not removed, but imported as a new photo.
3. The page shows how many photos only remain as converted or reduced version, and how many are then only on one device.
4. The files are deleted by `MediaStore.createDeleteRequest`, in parts of 2000, which is the limit of Android. The trash of the gallery is not used, as it would not free the space until it is emptied.

**Confirmation by Android:** Android shows a dialog for each part, which requires the app to be open. The originals which can be removed are therefore collected, and the page _Photos_ offers to remove them: "Remove 120 originals". The special access [`MANAGE_MEDIA`](https://developer.android.com/reference/android/Manifest.permission#MANAGE_MEDIA) would avoid the dialog, but is not requested: it only saves a single confirmation per 2000 files.

**Effect on the space:** when passing photos on, the phone finally only has the thumbnails and the cache. When keeping them, removing the originals only avoids the second copy. The file of the `device.db` never gets smaller: after changing from keeping to passing on, the space can be used for new photos and other data of the app, but not by other apps. The app must not promise anything else.

**Getting a photo back:** opening it shows the full file or the display preview from the `device.db`, or retrieves it from another device. "Save to gallery" puts the full file back into the gallery. The scan recognizes it by its hash, also if it has been converted or reduced, so it is not added again.

### Deleting Everywhere

After a confirmation, a `delete` moves the photo to the recycle bin of the library. It is not shown anymore, but can be restored for 30 days. A device only counts these from when it has received the `delete`, if this is later than the time in the operation, so a wrong clock cannot purge everything at once. Then one of the devices of the user records a `purge`, and the devices remove the full file and the previews once it is [final](#never-losing-a-photo), also those which are only in the cache. The user can also remove it from the recycle bin immediately. Neither happens while the unit is [paused](core-concepts.md#pausing), as another device could have restored the photo.

The [albums](#albums) use the same operations and rules. The following only applies to the library:

- **Gallery:** the original is deleted from the gallery of this phone too, as the full file is stored in the `device.db` or on other devices until the `purge`. Full files in the recycle bin are retrieved, kept and passed on like all others. On other phones of the user, Android requires a confirmation there. Until then, the page _Photos_ shows "3 deleted photos are still on this phone".
- **No return:** the hashes of the original and the full files remain in the state, so the backup does not add the photo again. Adding it explicitly does.
- **Albums** are not affected. The confirmation lists the albums which contain the photo, and offers to delete it there too.

## Albums

An album is created from selected photos. The entries and thumbnails are copied. The full files are in the [content store](#storing-full-files-and-display-previews) and thus not stored twice. The backup of all other photos remains private, as the library is another unit.

| Role in the app            | Role    | View and save | Add photos | Delete and restore photos | Change members |
| -------------------------- | ------- | ------------- | ---------- | ------------------------- | -------------- |
| can view                   | Viewer  | yes           |            |                           |                |
| can add                    | Editor  | yes           | yes        | the own ones              |                |
| can add and invite         | Manager | yes           | yes        | all                       | yes            |

- **Inviting** works as for [folders](shared-folder-storage.md#inviting). The attachment additionally contains the type of the unit, so the conversation shows "Join album".
- **Little space:** all devices of the members only retrieve the thumbnails, about 3 MB for 200 photos. The [display previews](#display-previews) follow when viewing a photo, or in advance if this is switched on for the album. The full file is only retrieved when saving the photo, or by devices which keep all photos.
- **Not available:** if no device with the full file or the preview can be reached, the enlarged thumbnail is shown, with the hint that the photo follows once Ben's device can be reached.
- **Removing a member:** the devices of this member do not supply their photos anymore. If only they have the full file of some photos, and these are not in the own library, the user is told how many, and can save them to the own photos first, remove the member without saving, or cancel. If some cannot be saved, for example because the device is not connected, the app says so and asks again before removing the member. Photos in the recycle bin are not considered. The entry and the thumbnail remain in the album.
- **A member leaves:** nobody can be asked before, so the full files which only the devices of this member have are not available anymore. The others notice it when they view or save such a photo.
- **Not available anymore:** if a photo cannot be retrieved, the user does not share the album anymore with the member who added it, and no other device has recorded that it stores the full file, the app says that the photo is not available anymore, instead of suggesting to try again. All connected devices are still asked before, as somebody can have saved the photo. Removing the album remains possible.
- **Passing on:** a photo which is only in an album is passed on or kept like those in the library. Only the own devices of the user who added it count.
- **Own backup:** photos of others are not added to the library automatically. "Save to my photos" does this without copying the data on the device. The hash of the received full file is used as the one of the original, as the latter cannot be verified: a wrong one could prevent the backup of another photo.
- **Shared as it is:** the full file of the library is shared without further changes. It includes all metadata, such as the location where the photo was taken. Nothing is removed.
- **Recycle bin:** deleting works as in the [library](#deleting-everywhere), with 30 days to restore a photo. Each member sees the photos in the recycle bin which they may restore. The `purge` is recorded by a device of a manager, or of the member who added the photo. If the same photo is also in the library, it is not affected.
- **What others have received** cannot be taken back. Deleted photos disappear from the album, but not from the devices where they have been saved.
- **Sharing from the gallery** offers "Send as message" and "Add to album". These are two entries in the list of Android, the second one only for photos and videos. The files are only added to the album, and not to the library.
- **Not permitted operations:** the operations of an album are checked when they are applied, using the role at this time. An operation of somebody who may not make it has no effect on any device, so a manipulated app cannot change more than the role allows.
- **What a device keeps** is recorded in the album too. It follows the setting of the library, so there is nothing to be chosen. If several profiles of a device take part, the one keeping the most counts. Devices which keep all photos leave an additional 10 % of the disk free when retrieving the photos of albums, so there is space for the library first.
- **Views:** on phones and computers, _My photos_ contains the library, and _Albums_ the list of the albums, see the [UX concept](ux/concept.md#backup-and-photos). Selected photos of the library can be added to an album, and files be imported into it directly.
- **Open invitations** are shown above the albums. They are read from the received messages. `AnsweredInvitationStore` in the `PROFILE` unit contains up to when the invitations to an album have been answered, so they disappear on all devices. This is recorded when joining, when removing the album, and when choosing "Not now".

## Photos on the Computer

- **Page _Photos_:** the same timeline and albums as on the phone, with headers for the months. `PhotoList` remains a list of Swing with its selection and its access for screen readers, only the arrangement and painting of the cells (`PhotoListUI`, `PhotoGrid`) are own ones. Photos can be exported as they are stored, and files be imported. Importing copies the files into the `device.db`, and never removes the originals. All formats are supported, and converted or reduced by the same rules as on the phone.
- **FUSE:** a read-only directory `<mount>/<profile>/Photos/2026/12/`, so other applications can open the photos. Files with the same name get a number, as in folders. The earliest one keeps its name, so photos taken later do not rename the others. The month is the one at the place where the photo was taken. Enabled together with the folders, see [Shared Folders](shared-folder-storage.md#access-via-fuse).
  - Only the photos of the library this computer stores permanently are shown. Otherwise, an application creating thumbnails would download all of them.
  - Changes are visible after about a second.

Photos of all formats are shown in full resolution. Videos are not played by the app: the display preview is shown, and "Open" exports the full file to a temporary file and starts the application of the system.

### Libraries on the Computer

The JDK only handles a part of the formats. For the others, established libraries are used:

| Format                      | Library                                                     | Used for                                               |
| --------------------------- | ----------------------------------------------------------- | ------------------------------------------------------ |
| JPEG, PNG, GIF, BMP         | JDK (`ImageIO`)                                             | reading and writing                                    |
| HEIC, AVIF                  | [libheif](https://github.com/strukturag/libheif)            | reading                                                |
| WebP                        | [libwebp](https://developers.google.com/speed/webp)         | reading                                                |
| RAW                         | [LibRaw](https://www.libraw.org)                            | reading in full resolution                             |
| videos, animated images     | [FFmpeg](https://ffmpeg.org), the programs `ffmpeg` and `ffprobe` | still images, copying to MP4, converting to H.264 |

- **Installed by the system:** the libraries are not shipped with the app, but installed by the package manager, like `libfuse3`. This keeps their licenses separate, and they get security updates. Some distributions leave out the support for HEIC, H.264 and H.265 because of patents, and offer it in an additional package.
- **Missing library:** nothing is checked in advance. The app just uses the library when it needs it, and reacts if it cannot be loaded, the program is not found, or it reports that the codec is not supported:
  - _Importing:_ these files are not imported, and the page names the package to be installed. The others are imported.
  - _Viewing:_ the [display preview](#display-previews) of another device is shown instead, or the thumbnail if there is none. The page names the package to be installed. If the computer is asked for a preview it cannot create, it answers so, and the next device is asked.

  The result is not remembered, so it works as soon as the package is installed, without restarting the app. A damaged file is reported as such, and not as a missing library.
- **Access:** the libraries for photos are called by the foreign function API of Java, like FUSE. FFmpeg is started as a program, as its programming interface changes between versions.
- **Separate process:** photos of others in an album are not trusted, and errors in decoders are a common way to attack an application. The libraries therefore run in a helper process, with limits for memory and time, and without access to the `device.db` or the keys. If it crashes, only this photo cannot be shown.
- **Platform:** only Linux at first, as for FUSE. On other systems, only the formats of the JDK are available until the libraries have been tested there. GIF and BMP files are also converted by the helper process, so they cannot be imported there.

### Helper Process

`PhotoHelper` starts a Java process (`DecoderMain`) when it is needed, and ends it after 30 seconds without requests. Requests and results are exchanged by its standard input and output. There are two of them, one for viewing and one for converting, so photos can be viewed while a long video is being converted.

- **Files:** the process gets a directory of its own in `$XDG_CACHE_HOME/p2p-sync`, usually `~/.cache/p2p-sync`. The current file is copied there, and the result read from there. The directory is deleted when the process ends, and the one of a crashed application at the next start.
- **Sandbox:** `SandboxMain` restricts itself, and is then replaced by the actual process, which inherits the restrictions, as do the programs of FFmpeg.
  - [Landlock](https://docs.kernel.org/userspace-api/landlock.html) allows writing only to the own directory. Only the programs and libraries of the system, `/etc`, `/proc` and the classes of the application can be read, but not the home directory.
  - Seccomp prevents creating sockets. Otherwise, the process could ask other programs to do something, such as the ones for the desktop.
  - Each process can use at most 4 GB of memory.
- **No sandbox, no libraries:** Landlock requires Linux 5.13, and has to be enabled by the distribution. If it is not available, this is reported like a missing library.
- **Time:** decoding a photo can take a minute, and converting a video 6 hours. Then the process is ended, and the file reported as not readable. Cancelling an import also ends it.
- **Results are not trusted:** `core` recognizes the format of a converted file itself, and previews are JPEG files decoded by Java. "Open" always uses the extension of the format, so a file of another device cannot be started as a program.
- **Large photos:** viewing in the actual size is limited to 50 million pixels. Larger ones are reduced by a whole number.

## Classes

A new slice `photo`, following the [Design Blueprint](design-blueprint.md).

| Class                    | Kind                   | Responsibility                                                             |
| ------------------------ | ---------------------- | -------------------------------------------------------------------------- |
| `PhotoSyncUnit`          | domain model           | data of a library or an album                                              |
| `PhotoStore`             | domain model           | entries, timeline and recycle bin                                          |
| `PhotoHoldingStore`      | domain model           | which devices store and keep which full files, whether a photo is backed up  |
| `PhotoContentStore`      | domain model           | full files and display previews on this device, holding counters, and the cache. Not replicated |
| `PhotoSourceStore`       | domain model           | files of the gallery with their hashes, not replicated. Only for importing and removing originals |
| `PhotoSettings`          | domain model           | the settings of this device for a library, not replicated                  |
| `PhotoQuality`           | value                  | whether the photos of a library are reduced, and how much                  |
| `PhotoCollection`        | value                  | the library or an album, as seen by a profile                              |
| `PhotoTimeline`          | value                  | the photos as they are shown, grouped by month. Entries are only read for photos close to the end of a month, where the time zone matters |
| `PhotoService`           | service                | reading, adding and deleting the photos of a library or album, the settings |
| `PhotoAlbumService`      | service                | creating, sharing and leaving albums, copying photos between them and the library |
| `PhotoImportService`     | service                | imports files in batches: copies, converts, reduces and adds them          |
| `PhotoOriginalsService`  | service                | which files of the gallery can be removed, and comparing them just before  |
| `PhotoOverviewService`   | service                | what is backed up, what the backup waits for, and the consequences of removing a device |
| `PhotoContentService`    | service                | compares the content with the state, determines what to retrieve and what can be removed, the reserve |
| `PhotoTransferService`   | service                | retrieves content from another device, answers requests                    |
| `PhotoComparisonAppCtrl` | application controller | reduces photos for [comparing](#comparing-with-own-photos) the quality, without adding them |
| `BlindTest`              | helper                 | the questions and the result of a blind test                               |
| `PhotoPosition`, `PhotoOrientation` | helper      | which part of a photo is visible, and where it is stored                   |
| `PhotoBackupAppCtrl`     | application controller | when to scan and import, the limit when passing on, and the progress       |
| `PhotoContentAppCtrl`    | application controller | when to retrieve content and from which device, limits of a window           |
| `PhotoFileSystem`        | helper                 | the read-only directory for other applications, added to the one of the folders |
| `PhotoWindowLimit`       | helper                 | the amount of data per window, if there is a limit                         |
| `PhotoContentProtocol`   | network protocol       | transfer of content                                                        |

`core` defines the interface `PhotoSource` for reading the metadata of photos, creating previews, converting other formats and reducing photos. Android implements it with its own decoders (`AndroidPhotoSource`, `PhotoConverter`, `PhotoReductionPlatform`). The interface `PhotoGallery` lists the photos of the phone, which Android implements with `MediaStore` (`Gallery`). The desktop implements it in the package `photo` of the module `desktop`. `DesktopPhotoSource` decodes JPEG and PNG itself (`ImageIoPhotoSource`), and uses the [helper process](#helper-process) for everything else. Recognizing the formats does not depend on the platform and is part of `core` (`PhotoFormats`, a helper class), as is deciding which photos are reduced and how much (`JpegReduction`, `PhotoReducer`).

Members and invitations are the same for folders and albums, and are in the package `sharing`. `SharedSyncUnit` is the common base of `SharedFolderSyncUnit` and `PhotoSyncUnit`, and `SharedUnitService` the one of `SharedFolderService` and `PhotoAlbumService`. As for the other units, new `StateCheck`s verify what a joining device receives: each entry has a supported format and a valid thumbnail part, and is contained in the contents, and in either the timeline or the bin.

## Privacy

- The library is only exchanged with devices which prove to host the profile. Full files are only transferred over encrypted connections between devices.
- Members of an album can read the location of its photos from the full files, see [Albums](#albums). The previews do not contain it.
- Like all data, photos are not encrypted in the `device.db`. Whoever has the unlocked computer can see them.
- Before the release, the privacy policy, the store texts and the [answers for Google Play](android-release.md#answers-for-google-play) have to mention the access to photos and their location.

## Steps

Each step can be used and tested on its own.

1. **Check the permission:** clarify with Google Play whether the declaration is accepted.
2. **Library** (implemented):
   - the unit with all operations and the entire state, creating it with the profile, joining, being excluded, and removing the profile
   - the content store including incoming content, the cache and the reserve, and the protocol
   - the setting of what a device keeps, without a page: _all photos_ on computers, _those imported here_ on phones, so nothing is removed yet
   - adding some photos of the supported formats on the phone, with the full permission, and showing thumbnails and display previews on both devices
3. **Backup** (implemented):
   - permissions, scan, albums of the gallery, converting other formats, limits of the windows
   - both ways, removing passed on photos from the `device.db`, and one other device
   - the page _Photos_ with the state of each photo, and the photo settings with downloading in advance
   - the warnings when removing the profile or another device, as photos can already be on a single device
   - Completes [task 6](ux/users-and-tasks.md#6-back-up-the-photos-of-the-phone). **Before the release**, the format of the `device.db` has to be stable, see [ruediste/p2p-sync#12](https://github.com/ruediste/p2p-sync/issues/12): the user can delete photos in the gallery at any time, so it can contain the only copy.
4. **Free up space** (implemented): removing the originals, getting photos back, deleting everywhere with the recycle bin. Completes [task 8](ux/users-and-tasks.md#8-free-up-space-on-the-phone).
5. **All formats on the computer** (implemented): importing, the libraries with their helper process, converting, and showing all formats in full resolution.
6. **Reducing the size** (implemented). The time and the memory needed still have to be [measured on a phone](https://github.com/ruediste/p2p-sync/issues/18).
7. **Albums** (implemented): members, invitations, sharing from the gallery. Completes [task 7](ux/users-and-tasks.md#7-share-photos).
8. **FUSE directory** (implemented).

### Tests

- Random operations on several devices, comparing the states, as for the other units.
- Random operations including joining, leaving, removing devices and losing content, with synchronizing before each removal, which also model the files of each device. After each step: if a photo counts as backed up in the state of all devices, two active devices of the user have a full file of it. No photo is lost which was not purged.
- Two devices add the same photo with different full files, and the earlier operation arrives last: all devices use the full file of the earlier one, and the other one is only removed once the former is stored.
- The same, but the device with the earlier operation is removed before anybody has retrieved its full file: the one of the other device is used.
- All devices storing a converted photo are lost, and the original is still in the gallery: it is imported again and backed up.
- A `restore` arrives after the `purge` has been applied: the photo is back with its full file.
- A computer is removed and returns, while others have all its photos: it joins again without asking, and retrieves the full files again.
- A laptop adds a phone and is removed before the other computer knows the phone. The phone has photos nobody else has: it is excluded, keeps them, and asks before joining again.
- Purge a photo and add it again, before and after the others have removed its full file: the phone only removes its copy once two others really have it.
- Purge a photo while another device records a `hold` for it: no holding remains.
- Crash during a transfer, an import, and between completing and the `hold`: nothing incomplete is held, and the transfer continues.
- A lost full file of a photo in the recycle bin is replaced: it remains in the recycle bin, and nothing is repeated.
- The photo of the gallery has been purged: scanning again does not import it.
- The disk is almost full: content is refused, and messages are still received.
- Remove a profile: the others receive that the library has been left before the key is removed.
- A photo is in the library and in an album: it is stored once with a counter of 2. After removing it from one of them it is still held, after removing it from both it is not.
- Full files are missing or damaged on a computer: it records `lost` and retrieves them again, and the photos do not count as backed up meanwhile.
- Remove the library from a device: the number of photos which would be lost, or only remain on one device, is correct.
- Pass on 1 GB of photos to two computers: the phone never stores more than the limit, and finally none of them. With one computer only, it stops at the limit and removes nothing.
- Pass on photos with one other device being enough: they are removed from the phone, never shown as backed up, and not imported again by the next scan. After adding a second computer, they are backed up.
- Remove passed on photos and originals while no other device is reachable: this works as soon as the holdings are known.
- View a photo without the full file: the preview is retrieved, and shown again without connection. Without connection at the first time, the thumbnail is shown.
- View more previews than fit into the cache: the ones not used for the longest time are removed. Those downloaded in advance remain.
- Pass on many old photos: the previews viewed recently remain in the cache.
- Random operations on the content store: contents with a counter above 0 are never removed, the cache contains exactly the others, and its size is correct and within the limit.
- Pass on a video larger than the limit: it is imported alone, and removed afterwards.
- Two phones pass on the same photo while only one computer keeps it: both still have it.
- A computer is changed from keeping all photos to none: its photos are only removed once two others keep them. If there are no others, all remain.
- Import more than the limit on a computer which keeps none: the import continues as the photos are passed on.
- Two devices keeping a photo change the setting one after the other, with synchronizing in between: at least two copies remain.
- Delete all files of the gallery after importing: all photos are still shown, and their state does not change.
- Remove the originals when keeping on this phone, without another device: all photos are in the `device.db`, and shown as not backed up.
- Change a file in the gallery just before removing the original: it is not removed.
- Change what a device keeps: all other devices know it, and a phone only offers passing on if there are enough devices keeping all photos.
- Change a computer from _all photos_ to _those imported here_: it keeps exactly the photos imported on it, and passes on the others.
- A photo is imported on one device while another one purges it: finally, no device has its content.
- Merge operations which cause others to be applied again: the holding counters do not change.
- Create a profile, import it on two other devices and add photos on all of them: there is a single library.
- One of two devices storing a photo is removed: it is not backed up anymore.
- Interrupt the transfer of a video, and continue it with another device.
- Content with a wrong hash is neither stored nor recorded as holding.
- A photo is changed, or deleted, between the scan and the import, and while it is copied.
- An editor deletes, restores or purges the photo of another member: the operation has no effect. A manager can do all of it.
- A device without access to the unit, or asking for a hash which is not part of it, gets no content.
- Copy videos with each supported codec from WebM and MKV to MP4: the video data is unchanged, and picture and sound are in sync.
- Convert a file of each format in the table: the result can be opened, and has the same orientation, time and location.
- Files with a wrong extension are recognized. Those which are damaged or cannot be converted are not added, and their originals never removed.
- Reduce photos of several phones, in all orientations: the metadata, the orientation and HDR are preserved, and photos with 200 megapixels remain unchanged on a phone, without exceeding the memory.
- Import the same photo on the phone and on the computer: both results reach the target, and there is a single entry.
- On the computer, import a file of each format. Do the same with a library missing: importing is refused with a hint, and for photos of the phone the preview of another device or the thumbnail is shown.
- Damaged and manipulated files in the helper process: neither a crash nor a timeout affects the app.
- Compare the metric with the reference implementation, for photos compressed with different qualities.
- Reduce a photo twice: the second time it remains unchanged.
- Reduce a photo with a smooth sky and one with many details: both reach the target, with different JPEG qualities.
- Remove the originals while keeping recent photos and an album: these remain, also a photo taken years ago which was just saved to the gallery.
- Remove the original of a converted and a reduced photo and save the photo to the gallery again: there is still a single entry.
- Remove a member with the only copies of some photos: exactly these are offered to be saved before. Those not saved are then reported as not available anymore, also if the member has left on their own.
- Measure with 50000 entries: joining, showing the timeline, and the first scan on a real phone.

## Decisions

Decided on 2026-12-30 and 2026-12-31, in addition to those of the [UX process](ux/README.md#decisions):

| Topic | Decision |
| --- | --- |
| Backed up | Two devices of the user store the photo. |
| External files | Never relied upon. Every photo is copied into the `device.db`, although this temporarily or permanently needs more space on the phone. |
| Ways to back up | [Pass on to other devices](#passing-on-to-other-devices) in batches of about 100 MB, or [keep on this phone](#keeping-on-this-phone). |
| Devices which cannot be reached | Count as long as they are not removed. The state decides what can be removed, and no device is asked before. Removing photos or devices concurrently is the responsibility of the user. |
| What a device keeps | [Configurable](#what-a-device-keeps) on every device: all photos, those imported there, or none. Computers keep all by default. |
| Display previews | Created when needed and cached. Not required on any device, but can be [downloaded in advance](#display-previews) for the library and for each album. |
| Removed by others | The device keeps its photos and asks the user before joining again, if photos would be lost, like for shared folders. |
| One other device | The user can choose that [one other device](#one-other-device) is enough for passing on, after a warning. These photos do not count as backed up. |
| Full files | They are kept outside of the replicated state, in a new type of unit. Everything else in this document builds upon it. |
| Formats | [JPEG, HEIC, PNG, WebP, AVIF, and MP4](#formats) with H.264, H.265, VP9 or AV1. Not every device can show HEIC, AVIF and the last three, but compressing them again takes long, loses quality, and creates larger files if JPEG or H.264 is used. |
| Computer | Supports all formats, using a [library](#libraries-on-the-computer) for each of them. |
| RAW | Converted, if there is no JPEG of the same photo. Who works with RAW needs a shared folder in addition. |
| Videos | Not reduced at first. They need most of the space, but converting them takes long and uses much energy. Could be done later while charging, to 1080p. |
| Reducing photos | On the phone and on the computer. The compression is [chosen for each photo](#choosing-the-compression) using a visual metric instead of fixed values. |
| Default quality | _Best quality_, as reducing cannot be undone once the photo is removed from the phone. |
| Recycle bin | Deleted photos can be restored for 30 days, in the library and in albums. For all other data it is an [open question](ux/README.md#open-questions). |
| Library | Created together with the profile, so there is exactly one. |
| Removing originals | Optional. When passing on, once two devices store the photo, or the one other device if this is enough. When keeping on this phone, as soon as it is copied, even if no other device has it yet. Photos of the last 30 days remain in the gallery by default, and albums can be excluded. |
| Removing full files | A device which keeps photos never removes them on its own, one which passes them on only once two others keep them, or one if the user chooses so. Computers only import photos, and do not remove originals. |
| Permission | The full permission for photos is used from the start, not the photo picker. |
| Format of the `device.db` | Has to be stable before the backup is released, see [ruediste/p2p-sync#12](https://github.com/ruediste/p2p-sync/issues/12). |
| Limit without charging | 200 MB of full files per window, to be adjusted after measuring the battery usage. |
| Computer is full | It stops retrieving full files, and both devices show it. Entries are still exchanged. |

## Open Questions

- Does Google Play accept the [permissions](#permissions) for the photos? This can only be found out by submitting the declaration.

Known gaps, to be closed before the step concerned:

| Step | Gap |
| --- | --- |
| 2 to 4 | The functions of Android for reading, converting, listing, saving and deleting photos, and the screens of the app, have only been compiled. `PhotoTest` has to be run on a phone, and the backup has to be tried with a real gallery |
| 3 | Animated PNG, WebP and AVIF files are not converted, but listed as not supported. Android has no function to read their single images, so another library is needed |
| 3 | Determining what is backed up reads all entries: about 1.1 s for 20000 photos on a computer. It has to be measured on a phone. If it is too slow there, the numbers have to be updated with each change instead |
| 3 | The `device.db` never gets smaller. Releasing unused space at its end, or compacting it, could be added later |
| 4 | Whether `hasFragileUserData` works as described on common phones has to be tested |
| 5 | The helper process has only been tested on Ubuntu 24.04 with x86-64. On other distributions, the libraries can have other names or be in other directories |
| 5 | Developing RAW files has only been tested with a small artificial DNG file, not with files of cameras |
| 6 | The time of the faster search has to be measured on a phone, see [ruediste/p2p-sync#18](https://github.com/ruediste/p2p-sync/issues/18) |
| 7 | A member can fill the disk of a computer with large videos. The library has to take precedence |
| 8 | A computer which does not keep all photos has to retrieve a file when it is opened in the directory, or must not show it |

**Not included:** face or content recognition, editing photos, comments and reactions, importing from cloud services, public links, a backup without reaching the devices at home.
