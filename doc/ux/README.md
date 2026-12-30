# User Experience

The user interface is designed for family and friends without technical knowledge. Technical information remains available, but is less prominent.

| Document                              | Contents                                                         |
| ------------------------------------- | ---------------------------------------------------------------- |
| [Users and Key Tasks](users-and-tasks.md) | for whom the app is, the principles, and what has to be possible |
| [Review December 2026](review-2026-12.md) | problems found in the desktop and Android apps, by severity      |
| [Concept](concept.md)                 | proposed terms, navigation, and sketches, including the photos   |

## Process

The steps are repeated until the key tasks can be completed without help.

| Step                      | Result                                                               | Status             |
| ------------------------- | -------------------------------------------------------------------- | ------------------ |
| 1. Define users and tasks | [Users and Key Tasks](users-and-tasks.md)                            | done               |
| 2. Expert review          | [Review](review-2026-12.md) of the running apps, following the tasks | done, with limits  |
| 3. Concept                | [Terms, navigation and sketches](concept.md)                         | main points decided |
| 4. Fix                    | the critical problems, then the main flows                           | open               |
| 5. Usability test         | observations of about five people outside of the project             | open               |
| 6. Fix and test again     | the severe problems are fixed, and tested with other people          | open               |
| 7. Small beta             | feedback from everyday use, on real phones                           | open               |

The photo features do not exist yet. They are designed in step 3, but not part of the review.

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

## Open Questions

- Without [relays](../relays.md), devices only reach each other in the same network. Is this acceptable for family and friends?
- Does the synchronization suffice as backup, or is a recycle bin needed against accidental deletion?
- What happens if a device is stolen? Removing it does not take back the data and the private key on it.
