# P2P-Sync

This is a p2p file storage and synchronization project. It is based on IPFS, but does not use an existing library.

The Maven parent project is at the repository root, with the child modules `core` (shared), `desktop` (Swing and FUSE) and `i18n` (tool for the translations). The Android app lives in `android` and is built by Gradle, see [Android App](doc/android.md). The documentation is in `doc`.

`core` is also used by the Android app: it is compiled for Java 17, and must not use Swing, AWT or the foreign function API. The tests can use the current Java version.

If there is an issue with generating the protobuf java files, a `mvn clean` sometimes helps.

## Design

Follow the [Design Blueprint](doc/design-blueprint.md) when adding or moving code. It describes the vertical slices, and how responsibilities are divided within a slice between the domain model, services, application controllers (`AppCtrl`) and network protocols.

Use the [terms of the UX concept](doc/ux/concept.md#terms) in the code, the user interface and the documentation.

## Tests

When writing a test, add a short description of the test's purpose and how it verifies the expected behavior.

If possible, use a tool to run the java tests via the IDE/language server. If a tool is present, avoid running the maven tests.

Running maven Tests:

- `mvn test` runs the fast unit tests only. Integration tests (`*IT.java` and tests tagged `@Tag("integration")`, currently the slow mDNS loopback tests `MDnsDiscoveryIT` and `MDnsWireUpIT` plus any test method taking longer than one second) are excluded by default.
- `mvn test -Pit` runs only the integration tests. They require working multicast networking and take several seconds each; they skip automatically (JUnit assumptions) when multicast is unavailable. The UI tests (`DraftsUiIT`, `SwingDriveServerIT`) require a display and are skipped without one. Use `xvfb-run -a mvn test -Pit` to avoid windows appearing on the screen, see [Swing Drive](doc/swingdrive.md#ui-tests).
- When changing test wiring, verify both: `mvn test` and `mvn test -Pit`.
- After changing `core`, also compile the Android app: `cd android && ./gradlew :app:assembleDebug`. Its tests require a device or emulator: `./gradlew :app:connectedDebugAndroidTest`.

## Initial Exploration of the Code Base

When starting a new task, avoid inspecting the whole codebase. Use a focused exploration instead. Do NOT instruct a sub agent to explore all files (or all java files).
Never scan the whole local maven repository for file contents. Searching just for `.jar`s matching a certain name is ok.

Do not explore the git history unless explicitly instructed to do so. Also do not look at staged changes. The current working directory contains the relevant information. Required information is typically given. Do not explore the `/bin/` directory either, unless there is a specific reason to do so.

## Asking Questions

This is not an automated test. It is fine to ask the user questions.

## Versions

**The app is not released yet.** Until the first release, no compatibility is needed: formats, operations and protocols can be changed freely, and existing data can be wiped. Increase `DataStorage.FORMAT_VERSION` so earlier files are refused, and replace the files of `EarlierFilesTest`. The rules below apply from the first release.

The format of the `device.db`, the operations and the protocols is stable: files of earlier versions have to be opened, and devices with different versions have to work together. See [Versions](doc/core-concepts.md#versions) for the concept, and [Migration](doc/data-storage.md#migration) for the files.

- **Operations** (a new operation or field, or another result of an existing one): increase `SyncUnitType.supportedVersion`, convert the earlier operations in `convertOperation`, and only use the new function if `unitVersion()` is high enough. An additional optional field counts too, as outdated devices would ignore it.
- **State of a unit** (trees, slots, keys or values, with the same meaning): increase `SyncUnitType.stateFormat`, and add a step to `StateMigrations`. Joining devices have to convert earlier snapshots too.
- **Everything else in the file:** increase `DataStorage.FORMAT_VERSION`, and migrate earlier files when opening them.
- **Message attachments:** add a new kind, or increase the version of the kind.
- **Data parts of operations:** whether a received operation is valid must only depend on `OperationPartsProto`, never on the kind of the operation.
- **Protocols:** only add optional fields, otherwise use a new protocol ID.
- Never reuse or change the meaning of a protobuf field number or a stored id, and never change `VersionActivateOperationProto`.
- Several changes made before a release can share a single increase.
- After changing a format, add a file written by the new version to `EarlierFilesTest`. Never replace the existing ones.

## Interacting with the Running Application

By default, the development instance is started with drive port `9222` enabled. This allows UI inspection, interaction and taking screenshots, similar to the capabilities of playwright. See [Swing Drive](doc/swingdrive.md) for details. This can also be used to start a client and interact with it.
