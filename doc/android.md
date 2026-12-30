# Android App

The app is a full node. It uses the same `core` module as the desktop, with a user interface in Kotlin using Jetpack Compose. It requires Android 14.

Phones can only reach other nodes in the same network. Relays are [not implemented](relays.md).

## Building

The app is built by Gradle in the directory `android`. It requires the Android SDK, whose location is defined by the environment variable `ANDROID_HOME` or by `sdk.dir` in `android/local.properties`.

```bash
cd android
./gradlew :app:installDebug                  # build and install on a connected device
./gradlew :app:connectedDebugAndroidTest     # run the tests on all connected devices
./gradlew :app:lintDebug                     # static checks
```

In VS Code, use the tasks _Android: check device_, _Android: install_ and _Android: install and start_, or the launch configuration _p2p-sync Android_. They run `android/device.sh`, which lets you choose one of the connected phones, or a virtual one. Set `ANDROID_SERIAL` to use a device without being asked.

The debug version has another application ID, so it can be installed beside the released one.

Gradle compiles the sources of `core` directly, using `core/build.gradle.kts`. The versions of the dependencies in `android/gradle/libs.versions.toml` have to match those in `core/pom.xml`.

### What the Core Can Use

`core` is compiled for Java 17. Android 14 does not contain the whole library of Java 17, so the Maven build checks each class against the API of Android 14. The following is provided by services, see `META-INF/services`:

- `AppThreads.Factory` creates threads. The desktop uses virtual threads, Android platform threads. Therefore, less connections and streams are accepted there.
- `CurveProvider` computes Ed25519 and X25519. The desktop uses the JDK, Android uses Bouncy Castle, as Android 14 does not support Ed25519.

Run `mvn test -PplatformThreads` to run the tests of the core with platform threads.

## Structure

| Package      | Contents                                                                    |
| ------------ | --------------------------------------------------------------------------- |
| (root)       | `P2pSyncApp` opens the node, `PhoneNode` connects everything                |
| `background` | sync windows: alarms, jobs and the foreground service                       |
| `platform`   | documents provider, notifications, state of the Wi-Fi, logging, cryptography |
| `ui`         | the screens                                                                 |

There is a single `PhoneNode` per process. Screens read from it using `nodeValue`, which reads in the background and again after each change. Changes are made using `Ui.run`.

The database is created using a temporary name and renamed afterwards, as Android can kill the process at any time. It is excluded from the backup of Android: a restored copy would be a second node with the same identity.

## Network

`NetworkAppCtrl` runs the network while something has requested it: the visible app, or a sync window. It is only requested if the phone is in a Wi-Fi or Ethernet network, and if the user has allowed the access to the local network. This permission exists since Android 17.

## Sync Windows

Phones do not have their network running all the time. For two phones to meet, all of them connect at the same times. The rules are defined by `SyncWindowRules`:

- **Times:** every 30 minutes, 1, 2 or 4 hours, counted from midnight UTC. The windows of a longer interval are also windows of the shorter ones.
- **Duration:** 90 seconds, and longer as long as data is exchanged. A window ends if there was no open stream for 30 seconds, but after 10 minutes at the latest.
- **Limit:** 5 hours per day in total, as Android stops the service after 6 hours.
- **Skipped** if the battery saver is on, or if there is no suitable network.

At the end, received changes are acknowledged immediately, so the other nodes do not have to wait for the next window.

An exact alarm starts the window. The user has to allow exact alarms, and exempt the app from the battery optimization, as Android otherwise blocks the network while the phone is not used. The page _Sync_ shows what is missing, and the last windows. If exact alarms are not allowed, a periodic job is used instead. Another job opens a window while the phone is charging.

## Using a User on Several Devices

A user is transferred to another device by its key pair, as a file or as a QR code. `UserQrCode` in `core` defines the format of the code: the exported file, encoded as text with the prefix `p2psync-user:`.

- The desktop and the app show the code. The app hides it from screenshots, and closes it when the app is not visible anymore.
- Only the app can scan it. The images of the camera are processed on the phone by ZXing, without Google libraries.

The code contains the unencrypted private key, like the file. Everybody who photographs it can use the user.

## Folders in Other Apps

`FolderDocumentsProvider` shows the downloaded folders in the file picker. Files are read and written directly, using the same `FolderFileSystem` as FUSE on the desktop. The document IDs consist of the IDs of the user, the folder and the file, so they survive renaming.

By default, only selected folders are downloaded to a phone.

## Testing the Synchronization

Virtual phones can be started with `~/Android/Sdk/emulator/emulator -avd NAME`. To let the camera see a QR code, add `-camera-back imagefile:/path/to/code.png`. Only the left half of a landscape image is visible.

Emulators find each other, as they share a virtual Wi-Fi. To connect an emulator to a node on the computer, tell it the address, using the ID and the port from the log of the desktop application. This only works with debug versions, while the app is open:

```bash
adb shell am broadcast -n io.github.ruediste.p2psync.debug/io.github.ruediste.p2psync.DebugReceiver \
  -a io.github.ruediste.p2psync.ADD_PEER --es id 12D3Koo... --es address /ip4/10.0.2.2/tcp/34735
```

To test the windows, set the clock to shortly before one, and let the phone sleep:

```bash
P=io.github.ruediste.p2psync.debug
adb root
adb shell "appops set $P SCHEDULE_EXACT_ALARM allow; dumpsys deviceidle whitelist +$P"
adb shell "settings put global auto_time 0; date -u 123013592026.40"   # MMDDhhmmYYYY.ss
adb shell "input keyevent SLEEP; dumpsys battery unplug; dumpsys deviceidle enable; dumpsys deviceidle force-idle"
adb logcat -s NodeNetwork
```

Afterwards, run `dumpsys deviceidle unforce` and `dumpsys battery reset`.

Emulators do not show how reliable the windows are on the phones of different manufacturers. This has to be tested with real devices.

## Releasing

1. Increase `versionCode` and `versionName` in `android/app/build.gradle.kts`, and add a changelog named after the version code in `fastlane/metadata/android/en-US/changelogs`.
2. Run the tests on Android 14 and the latest version.
3. Create a Git tag, such as `v0.1.0`. F-Droid builds the tag, see `doc/fdroid.yml`.
4. Run `./gradlew :app:bundleRelease` and upload the bundle to Google Play.

The release is signed if `android/keystore.properties` exists. It is not part of the repository, and neither is the key. **Keep a backup of both:** without the key, no updates can be published.

```properties
storeFile=/path/to/p2p-sync.jks
storePassword=...
keyAlias=p2p-sync
keyPassword=...
```

Create the key with `keytool -genkeypair -keystore p2p-sync.jks -alias p2p-sync -keyalg RSA -keysize 4096 -validity 10000`.

Only free dependencies are allowed because of F-Droid. The task `checkFreeDependencies` fails if there are others.

### Installing From Another Store

F-Droid and Google Play can sign the app with different keys. Android then does not allow replacing one with the other. The app has to be uninstalled first, which deletes the node with all its data. Before doing so, users have to export their key pairs, and make sure that another node has all the data.

### Declarations for Google Play

- **Foreground service `dataSync`:** synchronizes messages, contacts and files with the other devices of the user in the local network. It runs for about 90 seconds at times chosen by the user, and cannot be delayed, as all devices have to be connected at the same time.
- **Exact alarms:** the devices only find each other if they connect at the same time.
- **Data safety:** no data is collected by the developers. Messages and files are sent to the people chosen by the user, encrypted in transit.
- **Camera:** scans the QR code of a user of another device. Images are neither stored nor sent.
- **Privacy policy:** see `android/app/src/main/assets/privacy.txt`. Google Play requires it to be available on a website.
