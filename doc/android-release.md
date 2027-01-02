# Publishing the Android App

How to publish the app on F-Droid and Google Play: the [setup](#setup) is done once, and [releasing a version](#releasing-a-version) each time.

The rules of the stores were checked on 30 December 2026. If a page of the stores says something else, follow the page. What the pages do not answer is marked with **(check)**.

## Before the First Release

**Recommended order:** publish on F-Droid first. It only needs a key and a tag, while Google Play needs a verified account, two weeks of testing, and changes of the app.

Needed for both:

- [ ] Test the app on real phones ([#7](https://github.com/ruediste/p2p-sync/issues/7)), and with TalkBack ([#8](https://github.com/ruediste/p2p-sync/issues/8)).
- [ ] Take screenshots, see [Store Texts and Images](#store-texts-and-images).
- [ ] Remove the notes that the app is not released yet from [AGENTS.md](../AGENTS.md), [Versions](core-concepts.md#versions) and [Migration](data-storage.md#migration). From then on, the formats have to remain compatible.

Also needed for Google Play:

- [x] **Blocking users** ([#1](https://github.com/ruediste/p2p-sync/issues/1)). The [policy for user-generated content](https://support.google.com/googleplay/android-developer/answer/9876937) requires that users can be blocked in apps with direct messages, see [Blocked People](messages.md#blocked-people).
- [ ] **Terms of use** ([#4](https://github.com/ruediste/p2p-sync/issues/4)). The same policy requires that users accept terms before they can create content. The app asks for it on the first start, see [Web Page](web-page.md#rules). Consider a legal review of the [text](../web/terms.md).
- [ ] **Video of the background service** ([#6](https://github.com/ruediste/p2p-sync/issues/6)). The sync windows use the type `connectedDevice`, as Google [only allows](https://support.google.com/googleplay/android-developer/answer/13392821) `dataSync` for work started by the user. The reviewers decide whether they accept it, and require a video, see [Answers for Google Play](#answers-for-google-play).

## Setup

### 1. Signing Key

All versions have to be signed with the same key. **If it is lost, the app cannot be updated anymore, and users would have to uninstall it, which deletes their data.**

Create it outside of the repository:

```bash
keytool -genkeypair -keystore ~/p2p-sync.jks -alias p2p-sync -keyalg RSA -keysize 4096 -validity 10000
```

Create `android/keystore.properties`, which is ignored by Git:

```properties
storeFile=/home/USER/p2p-sync.jks
storePassword=...
keyAlias=p2p-sync
keyPassword=...
```

- [ ] Store the key file and the passwords in two different places, such as a password manager and an offline medium. Test that the backup can be opened: `keytool -list -keystore BACKUP`.

**Use this key for both stores.** Users can then change the store without losing their data. With different keys, Android refuses the update, and the app has to be uninstalled first.

### 2. Java 21

F-Droid builds the app with Java 21 and only publishes it with our signature if the result is identical to ours. A build with Java 25 differs. Therefore, install Java 21 and always use it for releases:

```bash
sudo apt install openjdk-21-jdk
```

### 3. F-Droid

F-Droid builds the app from the source code, using a description in the repository [fdroiddata](https://gitlab.com/fdroid/fdroiddata). [fdroid.yml](fdroid.yml) is the draft of it. See the [guide of F-Droid](https://f-droid.org/docs/Submitting_to_F-Droid_Quick_Start_Guide/) for details.

1. [Release the first version](#releasing-a-version) up to the GitHub release. F-Droid needs the tag, and compares its build with the APK.
2. Create an account on [GitLab](https://gitlab.com), and fork [fdroiddata](https://gitlab.com/fdroid/fdroiddata).
3. Clone the fork, and add the description:

   ```bash
   git clone --depth 1 https://gitlab.com/YOUR_NAME/fdroiddata.git
   cd fdroiddata
   git checkout -b io.github.ruediste.p2psync
   cp ../p2p-sync/doc/fdroid.yml metadata/io.github.ruediste.p2psync.yml
   ```

4. Replace the two placeholders in the copy:
   - `COMMIT_HASH`: the commit of the tag, `git rev-parse v0.1.0^{commit}`
   - `CERTIFICATE_SHA256`: the fingerprint of the key, see [Verify the APK](#2-build-and-verify-the-apk)
5. Optional: [test the build](#testing-the-build-of-f-droid) on this computer.
6. Commit and push the branch. GitLab then runs the checks of F-Droid.
7. Create a merge request for `fdroiddata` using the template for new apps, and answer the questions of the reviewers. The review can take several weeks. **(check)** Once it has been merged, the app appears after 24 to 48 hours.

From then on, F-Droid finds new versions by their tags. Nothing else has to be done there.

### 4. Google Play

#### Account

1. Register in the [Play Console](https://play.google.com/console/signup) as a personal account. This costs 25 US dollars once.
2. Verify the identity with an official document, and an Android phone using the Play Console app. The [documentation](https://support.google.com/googleplay/android-developer/answer/6112435) tells what is required. Google Play shows your name as developer and the email address. The [legal address](https://support.google.com/googleplay/android-developer/answer/13634081) is only shown if the app is sold or contains purchases. Check the page _Play developer profile_ in the Play Console, which shows what is public.

#### App

1. Create the app: name _P2P Sync_, language English, type app, free. Accept the declarations about the policies and the export laws of the USA, as the app encrypts its connections with standard algorithms. The application ID can never be used for another app.
2. Open the settings for [Play App Signing](https://support.google.com/googleplay/android-developer/answer/9842756) **before uploading the first version**. By default, Google creates new keys for the app. Choose to provide a copy of your own key instead, and follow the instructions. This is possible until the app is released to the open test or production, but testers would have to install the app again.

   The keys created by Google also protect against quantum computers on Android 17 and later. The page does not tell whether this is available with an own key. **(check)**
3. Fill in the store listing, see [Store Texts and Images](#store-texts-and-images).
4. Complete the page _App content_, see [Answers for Google Play](#answers-for-google-play).

#### Closed Test

New personal accounts have to run a [closed test](https://support.google.com/googleplay/android-developer/answer/14151465) before they can publish an app:

1. Create a closed test with a list of testers, and upload the bundle.
2. Find at least 12 people who opt in using the link and use the app. Ask some more, as the test only counts while there are 12.
3. All of them have to remain opted in for 14 days without interruption.
4. Apply for production access. Google asks how the test went, what the feedback was, and what was changed. The review usually takes up to 7 days.

### 5. Verification of Developers

Since September 2026, Android phones in some countries only install apps of [verified developers](https://developer.android.com/developer-verification) from the participating stores. This is going to be extended to all countries in 2027.

- Apps on Google Play are registered automatically, using the account of the Play Console.
- If F-Droid publishes the app with our signature, the same registration applies there too, [according to Google](https://developer.android.com/developer-verification/guides/open-source-app-registration). This is another reason to use the same key.
- Without Google Play, the app can be registered in the Android Developer Console. This costs 25 US dollars as well.

## Releasing a Version

### 1. Prepare

1. In `android/app/build.gradle.kts`, increase `versionCode` by one, and set `versionName`.
2. Describe the changes in `fastlane/metadata/android/en-US/changelogs/VERSION_CODE.txt`, with at most 500 characters, and in German in `de-DE`.
3. Run all tests, the ones for Android on Android 14 and on the latest version, see [Android App](android.md#building).
4. Commit the changes, and create and push the tag. It has to consist of `v` and the version name:

   ```bash
   git tag v0.1.0
   git push origin main v0.1.0
   ```

Never move a tag after pushing it. If something is wrong, release another version.

### 2. Build and Verify the APK

Build a fresh clone of the tag, so no local changes are included:

```bash
V=0.1.0
git clone --branch v$V https://github.com/ruediste/p2p-sync.git /tmp/p2p-sync-$V
cp android/keystore.properties /tmp/p2p-sync-$V/android/
cd /tmp/p2p-sync-$V/android
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 ANDROID_HOME=~/Android/Sdk
./gradlew --no-build-cache :app:assembleRelease :app:bundleRelease
cp app/build/outputs/apk/release/app-release.apk ../p2p-sync-$V.apk
```

Verify the APK. This also shows the fingerprint of the key needed for F-Droid, the _certificate SHA-256 digest_:

```bash
$ANDROID_HOME/build-tools/36.0.0/apksigner verify --print-certs ../p2p-sync-$V.apk
```

- [ ] The fingerprint is the same as for the last version.
- [ ] Install the APK over the previous version on a phone (`adb install -r`), and check that the data is still there.

### 3. GitHub and F-Droid

Publish the APK. F-Droid downloads it from there, so the name of the file has to be exactly like this:

```bash
gh release create v$V ../p2p-sync-$V.apk --title "P2P Sync $V" --notes-file ../fastlane/metadata/android/en-US/changelogs/VERSION_CODE.txt
```

F-Droid looks for new tags every day, builds the version, and publishes it after a few days. If the build differs from the APK, the version is not published. Then [test the build](#testing-the-build-of-f-droid).

### 4. Google Play

1. Upload `app/build/outputs/bundle/release/app-release.aab` in the Play Console, first to the closed test, later to production.
2. Copy the text of the changelog.
3. Publish it in stages, for example to 20 percent of the users first, and watch the crash reports.

Finally, delete the clone, as it contains the passwords of the key: `rm -r /tmp/p2p-sync-$V`.

## Testing the Build of F-Droid

This runs the same steps as F-Droid, using its container. It downloads about 1.6 GB, and takes about 10 minutes. Run it in the clone of `fdroiddata`:

```bash
git clone --depth 1 https://gitlab.com/fdroid/fdroidserver.git ../fdroidserver
docker run --rm -it --entrypoint bash -v $PWD:/build -v $PWD/../fdroidserver:/fdroidserver:ro \
  registry.gitlab.com/fdroid/fdroidserver:buildserver
```

In the container:

```bash
. /etc/profile
export PATH=/fdroidserver:$PATH PYTHONPATH=/fdroidserver
git config --global --add safe.directory '*'
cd /build
fdroid rewritemeta io.github.ruediste.p2psync    # formats the file
fdroid lint io.github.ruediste.p2psync
fdroid checkupdates --allow-dirty io.github.ruediste.p2psync
fdroid build --verbose --test --latest --scan-binary --on-server --no-tarball io.github.ruediste.p2psync
```

If our APK differs, compare the content of both. The usual cause is another version of Java. Do not sign the APK again using `apksigner`, as [some versions](https://f-droid.org/docs/Reproducible_Builds/) produce files F-Droid cannot verify. The signature created by Gradle has been tested.

## Store Texts and Images

Everything is in `fastlane/metadata/android/en-US`, and the German texts in `de-DE`. F-Droid reads it from the tag, for Google Play it has to be copied.

There is no `de-CH`, as the [languages of Google Play](https://support.google.com/googleplay/android-developer/answer/9844778) only contain `de-DE` for German. People in Switzerland see the texts in `de-DE`. Follow the [terminology](ux/terminology/de-DE.md), and change the texts of all languages together.

| File                           | Used by      | Requirements                                             |
| ------------------------------ | ------------ | -------------------------------------------------------- |
| `title.txt`                    | both         | exists                                                   |
| `short_description.txt`        | both         | exists, at most 80 characters                            |
| `full_description.txt`         | both         | exists, at most 4000 characters                          |
| `changelogs/VERSION_CODE.txt`  | both         | at most 500 characters                                   |
| `images/phoneScreenshots/1.png`, ... | both   | **missing.** 2 to 8 images, at least 1080 pixels wide    |
| `images/icon.png`              | both         | **missing.** 512 x 512 pixels                            |
| `images/featureGraphic.png`    | both         | **missing.** 1024 x 500 pixels, without transparency     |

Google Play has more [rules for the images](https://support.google.com/googleplay/android-developer/answer/9866151): the longer side of a screenshot must be at most 2.3 times the shorter one.

To take a screenshot, use a test profile with invented data, and run `adb exec-out screencap -p > 1.png`.

## Answers for Google Play

For the page _App content_ of the Play Console. Check that they are still correct before each release.

- **Privacy policy:** `https://ruediste.github.io/p2p-sync/privacy`. The name of the developer in the text has to be the one shown in the store, see [Web Page](web-page.md).
- **Ads:** none.
- **Access to the app:** everything can be used without credentials. Explain to the reviewers that messages and folders need a second device in the same Wi-Fi, but a message can be sent to _Myself_.
- **Content rating:** the app lets users exchange messages and files. There is no moderation, as there is no server.
- **Target audience:** not directed at children.
- **Data safety:** no data is collected or shared. [Collecting](https://support.google.com/googleplay/android-developer/answer/10787469) means any transmission from the phone, but there are exceptions which apply here:
  - _Collecting:_ data which is end-to-end encrypted, so only the sender and the recipient can read it. The devices are connected directly, and the developers receive nothing.
  - _Sharing:_ transfers started by the user, such as sending a message.

  The page does not mention direct connections between devices, so this is our interpretation.
- **Deleting data:** the app does not let users create an account. Accounts which are [created and used offline](https://support.google.com/googleplay/android-developer/answer/13327111) do not count. If an address is asked for nevertheless, use `https://ruediste.github.io/p2p-sync/delete`.
- **Child safety:** the [standards](https://support.google.com/googleplay/android-developer/answer/14747720) apply to the categories _Social_ and _Dating_, and to anonymous and random chats. Choose the category _Communication_, so they do not apply. The [terms of use](https://ruediste.github.io/p2p-sync/terms) prohibit the abuse nevertheless, and tell where to report it.
- **Foreground service** of the type `connectedDevice`:
  - _What it does:_ connects to the other devices of the user and of their contacts in the local network, and exchanges messages, contacts and files with them. The user has to agree first, and chooses the interval on the page _Access and permissions_. It usually takes about 90 seconds. It takes longer while data is exchanged, for example for the first backup of the photos: at most 10 minutes, or 2 hours while the phone is charging, and 5 hours per day in total. The notification names the connected devices, and contains a button to stop it.
  - _If it is deferred or interrupted:_ there is no server storing the data. Devices only receive it if they are connected at the same time, so messages would arrive much later or not at all.
  - _Video:_ required. Show the question after creating a profile and the page _Access and permissions_, then how a message is sent on one phone, and the notification with the connected device, its button and the received message on the other one.
- **Exact alarms:** the app uses `SCHEDULE_EXACT_ALARM`, which the user has to allow, and not the restricted `USE_EXACT_ALARM`. If asked: the devices only find each other if they connect at the same time.
- **Camera:** scans the QR code of the profile shown on another device. Images are neither stored nor sent.

## Changing the Store

If the stores use the same key, users can install the version of the other one over the existing app.

Otherwise, the app has to be uninstalled first, which deletes the device with all its data. Before, users have to export their access keys, and make sure that another device has all the data, including the folders.
