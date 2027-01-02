# Android App

The app is a full device. It uses the same `core` module as the desktop, with a user interface in Kotlin using Jetpack Compose. It requires Android 14.

Phones can only reach other devices in the same network. Relays are [not implemented](relays.md).

## Building

The app is built by Gradle in the directory `android`. It contains a small [library in C](../native/README.md) for reducing photos, for which Gradle installs the NDK and CMake if the licenses of the SDK have been accepted. It requires the Android SDK, whose location is defined by the environment variable `ANDROID_HOME` or by `sdk.dir` in `android/local.properties`.

```bash
cd android
./gradlew :app:installDebug                  # build and install on a connected device
./gradlew :app:connectedDebugAndroidTest     # run the tests on all connected devices
./gradlew :app:lintDebug                     # static checks
```

In VS Code, use the tasks _Android: check device_, _Android: install_, _Android: install and start_ or _Android: show screen_, or the launch configuration _p2p-sync Android_. They run `android/device.sh`, which lets you choose one of the connected phones, or a virtual one. Set `ANDROID_SERIAL` to use a device without being asked. The _Android: show screen_ task requires [scrcpy](https://github.com/Genymobile/scrcpy), installed separately from the Android SDK and available on `PATH`. Set `SCRCPY` to its executable path if it is installed elsewhere.

The debug version has another application ID, so it can be installed beside the released one.

Gradle compiles the sources of `core` directly, using `core/build.gradle.kts`. The versions of the dependencies in `android/gradle/libs.versions.toml` have to match those in `core/pom.xml`.

### What the Core Can Use

`core` is compiled for Java 17. Android 14 does not contain the whole library of Java 17, so the Maven build checks each class against the API of Android 14. The following is provided by services, see `META-INF/services`:

- `AppThreads.Factory` creates threads. The desktop uses virtual threads, Android platform threads. Therefore, less connections and streams are accepted there.
- `CurveProvider` computes Ed25519 and X25519. The desktop uses the JDK, Android uses Bouncy Castle, as Android 14 does not support Ed25519.

Run `mvn test -PplatformThreads` to run the tests of the core with platform threads.

## Structure

| Package      | Contents                                                                     |
| ------------ | ---------------------------------------------------------------------------- |
| (root)       | `P2pSyncApp` opens the device, `PhoneDevice` connects everything             |
| `background` | sync windows: alarms, jobs and the foreground service                        |
| `platform`   | documents provider, notifications, state of the Wi-Fi, logging, cryptography |
| `ui`         | the screens                                                                  |

There is a single `PhoneDevice` per process. Screens read from it using `deviceValue`, which reads in the background and again after each change. Changes are made using `Ui.run`.

The database is created using a temporary name and renamed afterwards, as Android can kill the process at any time. It is excluded from the backup of Android: a restored copy would be a second device with the same identity.

## Network

`NetworkAppCtrl` runs the network while something has requested it: the visible app, or a sync window. It is only requested if the phone is in a Wi-Fi or Ethernet network, and if the user has allowed the access to the local network. This permission exists since Android 17.

## Sync Windows

Phones do not have their network running all the time. **The user decides** whether they connect in the background. Once there is a profile, the app explains it and asks (`BackgroundQuestion`). Without an agreement, nothing is scheduled, and messages only arrive while the app is open. This can be changed on the page _Access and permissions_.

For two phones to meet, all of them connect at the same times. The rules are defined by `SyncWindowRules`:

- **Times:** every 30 minutes, 1, 2 or 4 hours, counted from midnight UTC. The windows of a longer interval are also windows of the shorter ones.
- **Duration:** 90 seconds, and longer as long as data is exchanged. A window ends if there was no open stream for 30 seconds, but after 10 minutes at the latest, or 2 hours while charging. The limit changes immediately when the phone is plugged in or unplugged: after unplugging, a window which has been open for more than 10 minutes ends. It also stays open while photos are being [imported](photos.md#large-backups-and-sync-windows). Without charging, at most 200 MB of photos are transferred per window.
- **Limit:** 5 hours per day in total. This also applies while charging. Android does not require it, but it protects the battery, for example if another device sends something all the time.
- **Skipped** if the battery saver is on, or if there is no suitable network.

At the end, received changes are acknowledged immediately, so the other devices do not have to wait for the next window.

The window is a foreground service of the type `connectedDevice` (`SyncWindowService`). Its notification names the connected devices, using the name of the contact for those of other people, and contains a button which ends the window. The type `dataSync` is not suitable, see [Publishing the Android App](android-release.md#answers-for-google-play).

An exact alarm starts the window. The user has to allow exact alarms, and exempt the app from the battery optimization, as Android otherwise blocks the network while the phone is not used. The page _Access and permissions_ shows what is missing, and the last windows. If exact alarms are not allowed, a periodic job is used instead. Another job opens a window while the phone is charging.

Android can stop a job after 10 minutes, so the windows opened by jobs are never longer. If an alarm follows while such a window is open, the one of the service replaces it, and can be long. Otherwise, alarms and jobs have no effect during a window, except that the next ones are scheduled. The service holds a wake lock until the window ends. Android does not limit the duration of services of the type `connectedDevice` at the moment. If it stops the service nevertheless, the window ends, and transfers continue in the next one.

## Using a Profile on Several Devices

A profile is transferred to another device by its access key: over the network after entering a PIN, see [Adding a Device](add-device.md), as a file or as a QR code. `AccessKeyQrCode` in `core` defines the format of the code: the exported file, encoded as text with the prefix `p2psync-access-key:`.

- The desktop and the app show the code. The app hides it from screenshots, and closes it when the app is not visible anymore.
- Only the app can scan it. The images of the camera are processed on the phone by ZXing, without Google libraries.

The code contains the unencrypted private key, like the file. Everybody who photographs it can use the profile.

## Folders in Other Apps

Other apps can share files with this one. `MainActivity` attaches them to a message. The alias `.ui.AddToAlbum` in the manifest is offered for photos and videos in addition, and adds them to an [album](photos.md#albums).

`SharedFolderDocumentsProvider` shows the downloaded folders in the file picker. Files are read and written directly, using the same `SharedFolderFileSystem` as FUSE on the desktop. The document IDs consist of the IDs of the profile, the folder and the file, so they survive renaming.

By default, only selected folders are downloaded to a phone.

## Testing the Synchronization

Virtual phones can be started with `~/Android/Sdk/emulator/emulator -avd NAME`. To let the camera see a QR code, add `-camera-back imagefile:/path/to/code.png`. Only the left half of a landscape image is visible.

**Without hardware acceleration,** such as in a cloud container without `/dev/kvm`, an emulator has to be forced to start: `ANDROID_I_WANT_MY_TCG=yes emulator -avd NAME -accel off -no-window -no-audio -no-snapshot`. Use the small image `system-images;android-34;aosp_atd;x86_64`, which does not draw the screen. Booting takes about 6 minutes, and only one core is used, so the tests can be divided among two emulators. They pass if their time limits are multiplied by 12, together with the 20 seconds of `awaitDeviceBlocking` and the idle timeouts of Espresso. This change is not part of the repository.

Emulators find each other, as they share a virtual Wi-Fi. To connect an emulator to a device on the computer, tell it the address, using the ID and the port from the log of the desktop application. This only works with debug versions, while the app is open:

```bash
adb shell am broadcast -n io.github.ruediste.p2psync.debug/io.github.ruediste.p2psync.DebugReceiver \
  -a io.github.ruediste.p2psync.ADD_PEER --es id 12D3Koo... --es address /ip4/10.0.2.2/tcp/34735
```

To test the windows, agree to synchronize in the background, set the clock to shortly before one, and let the phone sleep:

```bash
P=io.github.ruediste.p2psync.debug
adb root
adb shell "appops set $P SCHEDULE_EXACT_ALARM allow; dumpsys deviceidle whitelist +$P"
adb shell "settings put global auto_time 0; date -u 123013592026.40"   # MMDDhhmmYYYY.ss
adb shell "input keyevent SLEEP; dumpsys battery unplug; dumpsys deviceidle enable; dumpsys deviceidle force-idle"
adb logcat -s DeviceNetwork
```

Afterwards, run `dumpsys deviceidle unforce` and `dumpsys battery reset`.

Emulators do not show how reliable the windows are on the phones of different manufacturers. This has to be tested with real devices.

## Photo Test

If the app has ended unexpectedly, `adb shell dumpsys activity exit-info io.github.ruediste.p2psync` tells whether Android ended it because of memory, and `adb logcat -b crash -d` shows an exception. For the debug version, the ID ends with `.debug`.

The debug version contains the page _Photo test_ with its own icon in the launcher. It reduces photos without a visible loss, using different formats, and compares the results with the originals. It was used for choosing the compression, see `spikes/photo-reduction`. The encoders for comparison are native libraries, which are only included after building them as described there.

## Releasing

See [Publishing the Android App](android-release.md) for the initial setup and the steps of each release.

Only free dependencies are allowed because of F-Droid. The task `checkFreeDependencies` fails if there are others.
