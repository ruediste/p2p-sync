# p2p-sync app

Java implementation of the p2p-sync peer-to-peer file storage and synchronization protocol. It ports parts of jvm-libp2p from Kotlin to Java and extends it with functionality from nabu. Project documentation lives in [doc](doc).

The [web page](https://ruediste.github.io/p2p-sync/) introduces the application to users. See [Web Page](doc/web-page.md) for how it is changed and published.

## Requirements

- Java 25
- Maven

The Android app has other requirements, see [Android App](doc/android.md).

## Building

The root Maven project, `p2p-sync-parent`, builds two modules:

- `core`: everything shared between the desktop and Android
- `desktop`: the user interface using Swing, and mounting folders using FUSE

The Android app in `android` is built by Gradle, see [Android App](doc/android.md). Run the
following from the repository root:

```bash
mvn compile
```

If protobuf code generation misbehaves, a `mvn clean` usually helps.

## Desktop application

`com.github.ruediste.p2psync.ui.DesktopMain` starts the single-window desktop
application with an optional system-tray icon. It opens the device database and
shows a sidebar navigation with an overview and a profile management page. A new
device has no profile: on first start the application asks to create a new profile or to
import an existing one. On the Profiles page each profile's name can be set, and its
access key can be exported to a `.p2pkey` file and imported as an additional profile
on another device. Alternatively, a QR code can be shown and scanned by the
Android app. The exported file and the QR code contain the unencrypted private key.

```bash
mvn test-compile exec:java -Dexec.args="--drive 9222"
```

On Linux, folders can be mounted, so other applications can use the files. This requires
`libfuse3`. Java prints a warning about this unless it is started with
`--enable-native-access=ALL-UNNAMED`. When using Maven as above, set
`MAVEN_OPTS=--enable-native-access=ALL-UNNAMED`. See [Shared Folders](doc/shared-folder-storage.md#access-via-fuse).

Arguments and options:

- `DEVICE_DB` (optional) is the device database file; it defaults to `device.db` in the
  working directory and is created if missing.
- `--drive[=PORT]` / `--drive-port PORT` starts the local
  [SwingDrive](doc/swingdrive.md) development server, which inspects, drives,
  and screenshots the Swing UI over HTTP. `--drive` alone uses port 9222; port 0
  selects a random free port.
- `-h`, `--help` shows usage.

The main window remains available when the desktop environment has no system tray.

The tray uses Java AWT and requires legacy X11 tray support. On XFCE, add the
`Status Tray Plugin` (or `Notification Area` on older versions) to the panel
and ensure legacy tray icons are enabled. A StatusNotifier/AppIndicator-only
tray does not suffice.

## Running tests

### Unit tests

```bash
mvn test
```

Runs the fast unit tests (excludes integration tests).

### Integration tests

Integration tests are classes named `*IT.java` or tests tagged `integration` (currently the mDNS loopback tests `MDnsDiscoveryIT` and `MDnsWireUpIT`, plus slow tests such as part of `NoiseXXTest`). They need working networking; the mDNS tests additionally need multicast and rely on JmDNS's multi-second probe/announce state machine, so they are not part of the default test run.

Run them with the `it` profile:

```bash
mvn test -Pit
```

To run everything (unit + integration tests), run both in sequence:

```bash
mvn test
mvn test -Pit
```

Integration tests skip gracefully (via JUnit assumptions) when multicast is not available in the environment.
