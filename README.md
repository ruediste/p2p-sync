# p2p-sync app

Java implementation of the p2p-sync peer-to-peer file storage and synchronization protocol. It ports parts of jvm-libp2p from Kotlin to Java and extends it with functionality from nabu. Project documentation lives in [doc](doc).

The [web page](https://ruediste.github.io/p2p-sync/) introduces the application to users. See [Web Page](doc/web-page.md) for how it is changed and published.

## Requirements

- Java 25
- Maven

The Android app has other requirements, see [Android App](doc/android.md).

## Building

The root Maven project, `p2p-sync-parent`, builds three modules:

- `core`: everything shared between the desktop and Android
- `desktop`: the user interface using Swing, and mounting folders using FUSE
- `i18n`: generates the texts in Swiss German, see [German for Switzerland](doc/ux/terminology/de-CH.md). Not part of the apps

The Android app in `android` is built by Gradle, see [Android App](doc/android.md). Run the
following from the repository root:

```bash
mvn compile
```

If protobuf code generation misbehaves, a `mvn clean` usually helps.

## Desktop application

`com.github.ruediste.p2psync.ui.DesktopMain` starts the single-window desktop
application with an optional system-tray icon. It opens the device database and
shows the messages, contacts, folders and devices of the user. A new device has no
profile: on first start the application asks to create a new profile or to use the one of
another device. For this, the user selects "Add a device" there, and enters the PIN shown,
see [Adding a Device](doc/add-device.md). Alternatively, the access key can be exported to
a `.p2pkey` file and imported on the other device, or a QR code can be scanned by the
Android app. The exported file and the QR code contain the unencrypted private key.

```bash
mvn test-compile exec:java -Dexec.args="--drive 9222"
```

On Linux, folders and photos can be mounted, so other applications can use the files. This requires
`libfuse3`. Java prints a warning about this unless it is started with
`--enable-native-access=ALL-UNNAMED`. When using Maven as above, set
`MAVEN_OPTS=--enable-native-access=ALL-UNNAMED`. See [Shared Folders](doc/shared-folder-storage.md#access-via-fuse).

JPEG and PNG photos are always supported. The other formats and videos require libraries, which
the application names when they are missing, see [Photos](doc/photos.md#libraries-on-the-computer). On Ubuntu:

```bash
sudo apt install libheif1 libheif-plugin-libde265 libheif-plugin-aomdec libwebp7 libwebpdemux2 libraw23t64 ffmpeg
```

Arguments and options:

- `DEVICE_DB` (optional) is the device database file; it defaults to `device.db` in the
  working directory and is created if missing.
- `--drive[=PORT]` / `--drive-port PORT` starts the local
  [SwingDrive](doc/swingdrive.md) development server, which inspects, drives,
  and screenshots the Swing UI over HTTP. `--drive` alone uses port 9222; port 0
  selects a random free port.
- `-h`, `--help` shows usage.

The application keeps a log next to the device database, in `device.db.log` and `device.db.log.1`, with
about 1 MB each. It shows what happened before a crash, and is never sent to anybody. It contains neither
the names of files and people nor messages: `LogFile` only writes the parameters of log messages which are
known to be harmless, such as numbers and identifiers. Texts and paths are replaced by their type, and
the messages of exceptions are omitted, as they often contain paths. Therefore, pass an exception as
`LoggedError` if it is not logged with its stack trace, and do not pass fixed texts as parameters. The
console shows everything.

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
