# Android Version

**Goal:** an Android phone is a full node. It hosts users, exchanges messages, contacts and shared folders with the other nodes, and synchronizes in the background. Two phones find each other because all of them wake up at the same times. The app is available on Google Play and F-Droid.

**Not included:** iOS, a common UI for desktop and Android, push notifications by Firebase, accessing the folders by file path.

Statements about Android and the stores were checked in December 2026 where a source is linked. Points marked with _(/)_ are not confirmed yet.

## Status (30 December 2026)

Steps 1 to 7 are implemented, and tested with emulators running Android 14 and 17. This includes two sleeping phones meeting in a sync window, and synchronizing users and folders with the desktop. See [Android App](doc/android.md) for the documentation. Relays are not going to be implemented for now.

**Still open:**

- [ ] Test with real phones: how reliable and punctual the windows are over a night, the battery use over 24 hours, and different manufacturers. Emulators cannot show this.
- [ ] Use the app with TalkBack.
- [ ] Trigger a blocked node, and try restarting the app.
- [ ] The remaining items of step 9.

**Differences to the plan:**

- `JobScheduler` is used directly instead of WorkManager, which avoids a dependency.
- A Wi-Fi with limited data is not used at all, unless the user allows it, instead of only excluding the folders.
- Ed25519 and X25519 are computed by Bouncy Castle. Android 14 does not support Ed25519, and Android 17 only partially.
- Compiling for Java 17 is not sufficient, as parts of its library are missing in Android 14. The Maven build checks the core against the API of Android 14.

## Decisions

1. **Shared core, separate UIs.** The domain model, services, protocols and storage are shared. Swing stays on the desktop, Android gets a UI in Kotlin with Jetpack Compose. The core stays in Java.
2. **Android 14 (API 34) is the minimum.** It [provides the Java 17 library](https://developer.android.com/build/jdks), so classes such as `HexFormat` work without desugaring. The Ed25519 key classes are available since API 33.
3. **The core is compiled with `release` 17.** The compiler then rejects every newer API, instead of the app failing on the phone. The desktop module and the tests stay on Java 25.
4. **The app targets API 37** and requests the permission for the local network from the beginning. Google Play currently [requires API 36](https://support.google.com/googleplay/android-developer/answer/11926878), but will probably raise this in 2027.
5. **Both stores get the same app**, without Google libraries. Permissions are chosen such that no separate variants are needed.
6. **The network only runs when needed:** while the app is open, and during common sync windows. The node itself can stay open in between.
7. **Phones do not download all folders by default.** The existing setting of `FolderService.setOnlySelected` is used.
8. **The app is called "P2P Sync"**, with the application ID `io.github.ruediste.p2psync`. The Java packages remain `com.github.ruediste.p2psync`.

## Step 1: Split the Modules

| Module    | Build            | Contents                                                          |
| --------- | ---------------- | ----------------------------------------------------------------- |
| `core`    | Maven and Gradle | everything shared, including the protobuf files                   |
| `desktop` | Maven            | Swing pages, `ui`, SwingDrive, `fuse`, mounting, Logback          |
| `android` | Gradle           | app, services, `DocumentsProvider`. Contains `core` as subproject |

Gradle compiles the sources of `core` directly, so F-Droid only has to run a single build. The few dependency versions are therefore declared twice.

- [x] Commit or finish the pending changes first, as this step moves most files.
- [x] Move the UI classes of the slices to `desktop`, keeping their packages: the `...Page` classes, `FolderBrowser`, `FolderMembersPanel`, `ReplaceCopyDialog`, `UserActions` and `UnitStatusPanel`. Move logic Android needs as well from them to services.
- [x] Remove `Node.folderMount`. The desktop application creates `FolderMountAppCtrl`, passes it to `FoldersPage`, and stops it before closing the node. Currently, `Node` does this when closing.
- [x] Separate `FolderFileSystem` from FUSE, as Android needs its handling of open files too. It stays in `core`, using `ByteBuffer` instead of `MemorySegment`, and an exception of its own instead of `FuseException`. An adapter in `desktop` implements `FuseFileSystem`.
- [x] Distribute the tests to the modules. Update the README, `AGENTS.md`, the launch configurations and the [Design Blueprint](doc/design-blueprint.md).

**Done when:** `mvn test` and `mvn test -Pit` pass, the desktop application works as before, and `core` references neither Swing, AWT nor `java.lang.foreign`.

## Step 2: Make the Core Run on Android

- [x] Compile `core` with `release` 17. Replace pattern matching in `switch`, unnamed variables, and `getFirst`/`getLast` of lists.
- [x] Create all threads and executors by a small factory in `util`. The desktop provides virtual threads, Android platform threads. Affected are the sync, message, node and libp2p packages.
- [x] Limit the number of threads another node can cause on Android, as each stream needs a platform thread.
- [x] ~~Make the discovery replaceable.~~ Not needed, JmDNS works on Android 14 and 17.
- [x] Test starting and stopping the network many times with the same `Node`: no threads, sockets or listeners may remain.
- [x] Run the tests of the core with platform threads as well.

**Done when:** all tests pass with both kinds of threads.

## Step 3: Android Project

- [x] Create the Gradle project with the wrapper, a version catalog and fixed versions. Disable the Gradle import in VS Code if it conflicts with Maven.
- [x] Use the application ID `io.github.ruediste.p2psync`. It cannot be changed after publishing.
- [x] Generate the protobuf classes with the full Java runtime, as on the desktop. Only consider the lite runtime if the size of the app is a problem.
- [x] Add an SLF4J provider writing to the Android log. Never log keys or contents of messages.
- [x] Open a single `Node` per process, outside of the main thread. The UI, the services and the `DocumentsProvider` share it. The database is in the private directory of the app.
- [x] Disable the backup and the device transfer of Android for the database. A restored copy would be a second node with the same identity, and old state.
- [x] Show a blocked node to the user, with the option to restart the app.
- [x] Instrumented tests on a device or emulator, for API 34 and the target API:
  - Ed25519 with existing test vectors, X25519 and ChaCha20-Poly1305. If an algorithm is missing or differs, use Bouncy Castle for it.
  - Opening, changing and reopening a database, also after the process was killed.
  - Two nodes in the same process synchronize a user.

**Done when:** the instrumented tests pass, and the app starts in a release build with R8 enabled.

## Step 4: Synchronize While the App is Open

- [x] Start the network when the app becomes visible, and stop it shortly after it is hidden, unless a transfer or a sync window is running.
- [x] Request `ACCESS_LOCAL_NETWORK` with an explanation. It is [required for mDNS as well as incoming and outgoing TCP connections](https://developer.android.com/privacy-and-security/local-network-permission) in the local network. Without it, the app works offline and shows why.
- [x] Hold a `MulticastLock` while the discovery is running.
- [x] Restart the network if the Wi-Fi changes. Only use unmetered networks for folders, unless the user allows others.
- [x] First start: create a user, or import a `.p2pkey` file by the system file picker.
- [x] Show the state of the synchronization, using `SyncAppCtrl.status`.

**Done when:** a phone joins a user of a desktop node, and changes arrive in both directions.

## Step 5: Messages and Contacts

- [x] Inbox, outbox and drafts. Load lists in pages, never completely.
- [x] Write and send messages, with attachments from the file picker or shared by other apps. Save received attachments using the file picker.
- [x] Contacts, users and their nodes, with the functions of the desktop pages.
- [x] Notifications for new messages, including the permission `POST_NOTIFICATIONS`. Do not notify about messages already read on another node.
- [x] Texts in resource files, dark theme, large fonts and TalkBack.

**Done when:** everyday use of messages does not require a desktop.

## Step 6: Common Sync Windows

All phones start their network at the same times, so they meet without having to agree on anything.

### Rules

- **Times:** every 30 minutes, at :00 and :30 UTC. Users can choose a longer interval, but only 1, 2 or 4 hours, counted from midnight UTC. Every longer interval then only uses times which the shorter ones use too.
- **Duration:** at least 90 seconds, to allow for late alarms and the discovery.
- **Extension:** the window stays open while data is sent or received, and ends after 30 seconds without any. As the other node retrieves data itself, serving its requests counts as well.
- **Limit:** 10 minutes per window, and 5 hours per day in total. Android [stops `dataSync` services after 6 hours](https://developer.android.com/develop/background-work/services/fgs/timeout) in the background within 24 hours.
- **Low battery:** skip the windows in battery saver mode.

### Implementation

- [x] `SyncWindowAppCtrl` in `core` decides when to open and close a window. Calculating the times and the budget is a separate class without state. Test both with a simulated clock.
- [x] Report activity of incoming and outgoing transfers from `NodeNetwork`.
- [x] Complete pending log maintenance before closing the window. Otherwise, acknowledgments could be delayed again and again.
- [x] Trigger the windows with `setExactAndAllowWhileIdle`. Request `SCHEDULE_EXACT_ALARM`, not `USE_EXACT_ALARM`, which is intended for alarm clocks and calendars.
- [x] Each alarm schedules the next one. Schedule again after a restart of the phone, an update of the app, a change of the clock, and when the permission is granted.
- [x] Run the window in a foreground service of the type `dataSync`. An exact alarm [is allowed to start it](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start) from the background. After a restart of the phone, only schedule the alarm, as this type must not be started then. Implement `onTimeout`.
- [x] Doze [blocks the network](https://developer.android.com/training/monitoring-device-state/doze-standby) for apps which are not exempt from the battery optimization. Explain this, and open the system settings with `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS`. This does not need the permission `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, which Google Play restricts.
- [x] Use WorkManager as fallback without exact alarms, and additionally when charging starts.
- [x] A page shows whether background synchronization works: permissions, last and next window, the nodes met, and the reason of failures.

**Done when:** two phones with the screen off and not charging exchange a message overnight in the same Wi-Fi, without a desktop node. Measure how punctual the windows are, and the battery use over 24 hours. Test at least a Pixel and a Samsung device.

## Step 7: Shared Folders

- [x] Create, select and leave folders, show the members, accept invitations.
- [x] `DocumentsProvider` with a root per downloaded folder, so other apps can access the files. The document ID consists of the IDs of the folder and the file, and thus survives renaming.
- [x] Use `StorageManager.openProxyFileDescriptor` with `FolderFileSystem` for reading and writing, so files do not have to be copied.
- [x] Record open files when the app is stopped, and notify other apps about changes from other nodes.
- [x] Respect the roles: readers get read-only documents.
- [x] Check the available space before downloading a folder.

**Done when:** a document is edited with another app, and the change arrives on the desktop. Large files and killing the app while writing are tested as well.

## Step 8: Relays (not planned at the moment)

The sync windows only help if the phones can connect directly, usually in the same Wi-Fi. Phones using mobile data need the [relays](doc/relays.md), which are not implemented yet. They affect the core and the desktop too, and get their own plan.

- [ ] Create the plan for the relays, starting with the data of users and messages.
- [ ] Use the relays in the sync windows. As they store the data, the nodes do not have to be online at the same time.

The app can be published before this step, but the description has to state the limitation.

## Step 9: Publishing

### Both Stores

- [ ] Build releases from Git tags. Increase `versionCode` with each release.
- [x] Texts and changelogs in `fastlane/metadata/android`.
- [ ] Screenshots in `fastlane/metadata/android/en-US/images/phoneScreenshots`.
- [x] Privacy policy: which data is stored, that it is sent to the nodes of the user and of contacts, and that there is no central server.
- [x] List the licenses of the dependencies in the app. The project itself uses Apache 2.0.
- [x] Document that the stores can sign with different keys. Changing the store then requires uninstalling, which deletes the node. The user has to be exported or be present on another node first.
- [ ] Keep the signing keys outside of the repository, with a backup.

### F-Droid

- [x] Only use free dependencies from [repositories accepted by F-Droid](https://f-droid.org/docs/Inclusion_Policy/), such as Maven Central and Google Maven. Check this automatically in the build, as Firebase and Play Services are forbidden.
- [ ] Clarify whether the `protoc` binary from Maven Central is accepted. The policy does not mention this case. Otherwise, use the one of Debian or build it from source.
- [x] Disable the encrypted dependency information the Android Gradle plugin adds to the APK.
- [x] Make the build reproducible, so F-Droid can publish the APK with our signature. Two builds in different directories are identical.
- [ ] Test the build with `fdroidserver`, then submit the metadata to `fdroiddata`. A draft is in `doc/fdroid.yml`.

### Google Play

- [ ] Create a personal developer account early. Those created after 13 November 2023 need a [closed test with at least 12 testers during 14 days](https://support.google.com/googleplay/android-developer/answer/14151465) before publishing.
- [ ] Publish an app bundle, signed by Google Play.
- [ ] Make the privacy policy available on a website.
- [ ] Complete the declarations (texts are in [Android App](doc/android.md#declarations-for-google-play)): foreground service with a description of the sync windows, data safety, content rating, and exact alarms if requested. _(verify)_
- [ ] Check the rules for user-generated content. Messages of other users could require functions for blocking and reporting. _(verify)_
- [ ] Check the requirements for encryption, and the verification of developers, which could also affect apps outside of Google Play. _(verify)_

**Done when:** the app can be installed from both stores, and an update keeps the node.

## Order and Dependencies

Steps 1 to 6 build on each other. Steps 7 and 8 are independent of each other. A first release is possible after step 6, with messages and contacts. Start the following parts of step 9 earlier:

- During step 3: check of the dependencies, and the question about `protoc`.
- During step 5: developer account and closed test.

## Risks

- **Background synchronization is unreliable.** Some manufacturers stop apps despite all permissions. The page of step 6 makes this visible, and the relays reduce the impact.
- **Discovery fails with the screen off.** Some devices or access points filter multicast. Alternatives are `NsdManager`, or connecting to the last known addresses. The latter needs a fixed port, as a random one is used now.
- **Google Play rejects the use of foreground services or exact alarms.** WorkManager remains, but phones then rarely meet.
- **Cryptography differs between devices.** Bouncy Castle is the alternative.
- **Problems are found late.** There is no prototype, so threads, cryptography and discovery run on a phone for the first time in steps 3 and 4, and the sync windows in step 6.
