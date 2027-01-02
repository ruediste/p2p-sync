# User Experience

The user interface is designed for family and friends without technical knowledge. Technical information remains available, but is less prominent.

| Document                              | Contents                                                         |
| ------------------------------------- | ---------------------------------------------------------------- |
| [Users and Key Tasks](users-and-tasks.md) | for whom the app is, the principles, and what has to be possible |
| [Review December 2026](review-2026-12.md) | problems found in the desktop and Android apps, by severity      |
| [Concept](concept.md)                 | proposed terms, navigation, and sketches, including the photos   |
| [Nomenclature January 2027](nomenclature-2027-01.md) | remaining inconsistent terms, and the changes made |
| Terminology: [German](terminology/de-DE.md), [German for Switzerland](terminology/de-CH.md) | the terms in each additional language, its style, and how the texts for Switzerland are generated |

## Process

The steps are repeated until the key tasks can be completed without help.

| Step                      | Result                                                               | Status             |
| ------------------------- | -------------------------------------------------------------------- | ------------------ |
| 1. Define users and tasks | [Users and Key Tasks](users-and-tasks.md)                            | done               |
| 2. Expert review          | [Review](review-2026-12.md) of the running apps, following the tasks | done, with limits  |
| 3. Concept                | [Terms, navigation and sketches](concept.md)                         | main points decided |
| 4. Fix                    | the critical problems, then the main flows                           | done               |
| 5. Usability test         | observations of about five people outside of the project             | open               |
| 6. Fix and test again     | the severe problems are fixed, and tested with other people          | open               |
| 7. Small beta             | feedback from everyday use, on real phones                           | open               |

Of the photo features, the backup of the phone, removing the originals, the recycle bin and importing on the computer exist. Photos can also be shared in albums. All of them are designed in step 3, but not part of the review.

### Expert Review

Go through each key task in the running apps, starting with empty databases. Compare each screen with the [principles](users-and-tasks.md#principles), and note where somebody without technical knowledge would stop, guess or be misled. Verify the cause in the code before writing it down.

Severity:

- **Critical:** the task fails without help, or data can be lost.
- **Major:** the task is possible, but with detours, wrong assumptions or a lot of effort.
- **Minor:** irritating, without endangering the task.

### Usability Test

- Invite about five people who match the primary users. Test the tasks 3 to 5 with two people who know each other.
- Use real phones, and once a screen reader (TalkBack).
- Read out the scenario of the task. Do not explain the app, and do not use its terms.
- Ask them to think aloud. Help only if they give up, and count this as failed.
- For each task, note: completed or not, where they hesitated, what they expected, and what they say has happened.
- Ask for permission before recording, and do not put names into this repository.

## Decisions

| Date       | Decision                                                                                                                        |
| ---------- | ------------------------------------------------------------------------------------------------------------------------------- |
| 2026-12-30 | Design for non-technical users. Technical information is present, but less prominent.                                           |
| 2026-12-30 | Backup, digital sovereignty and photos are main reasons to use the app.                                                         |
| 2026-12-30 | The backup keeps photos which are deleted on the phone. Deleting them everywhere is a separate, explicit action.                |
| 2026-12-30 | This round reviews the existing functions. The photo features are sketched alongside, and the navigation leaves room for them. |
| 2026-12-30 | The [terms and the navigation](concept.md#terms) of the concept are used in both apps, and in the code.                         |
| 2026-12-30 | The name of the sender is sent with each message, and thus visible to every recipient.                                          |
| 2026-12-30 | [Conversations](concept.md#conversations) replace inbox, drafts, outbox and sent.                                               |
| 2026-12-30 | The access key may be transferred over the network to [add a device](concept.md#add-a-device). The existing device shows a PIN, which is entered on the new one, before the key is sent. |
| 2026-12-30 | Only a few [standard formats](../photos.md#formats) of photos and videos are used in the backup. Other files, such as GIF or RAW, are converted when they are added. |
| 2026-12-30 | The user can choose to [reduce the size](../photos.md#reducing-the-size) of the photos in the backup, without a significant visible loss. |
| 2026-12-30 | Photos are shared in albums as they are, including the location.                                                                |
| 2026-12-30 | The [implementation of the photos](../photos.md#decisions) follows the proposal, including a recycle bin of 30 days for the library and the albums. |
| 2026-12-31 | A photo is backed up if two devices store it. The app never relies on the files in the gallery, but always has its own copy. |
| 2026-12-31 | The phone either [passes photos on](../photos.md#passing-on-to-other-devices) to two other devices, or [keeps them](../photos.md#keeping-on-this-phone). In both cases, the originals can be removed from the gallery. |
| 2026-12-31 | Users can choose that [one other device](../photos.md#one-other-device) is enough for passing photos on. They are warned that this is not a backup. |
| 2027-01-01 | The remaining inconsistent terms are replaced as proposed in the [nomenclature review](nomenclature-2027-01.md). |
| 2027-01-02 | The German texts address the user with "du", and use the [documented terms](terminology/de-DE.md). The version for Switzerland is generated. |

## Open Questions

- Without [relays](../relays.md), devices only reach each other in the same network. Is this acceptable for family and friends?
- Does the synchronization suffice as backup, or is a recycle bin needed against accidental deletion? Decided only for photos.
- What happens if a device is stolen? Removing it does not take back the data and the private key on it.
