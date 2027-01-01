# Spike: Smaller Photos Without Visible Loss

The measurements for [issue 14](https://github.com/ruediste/p2p-sync/issues/14). The result is in the [report](report.md).

| Part | Location |
| --- | --- |
| Metric, tiles and search | `core`, package `photo`: `Ssimulacra2`, `PhotoTiles`, `PhotoReducer` |
| Encoders of the computer | `desktop`, package `photo` |
| Test page and encoders of the phone | `android/app/src/debug`, package `photo` |
| Measurements | this directory. Everything downloaded or calculated is in `work`, which is not committed |

## Measurements on the Computer

Requires Linux on x86-64, Python 3.12 or later, a C++ compiler, CMake, Ninja, nasm and about 25 GB of disk space.

```bash
./run.sh
```

It takes some hours, and continues where it was interrupted. The tables are written to `work/results-85.md`, and the diagrams to `diagrams`. `PHOTOS=100` limits the number of photos, `METRICS=0` omits the comparison of the metrics, and `TARGET=90` uses another target than 85. The number of processes depends on the cores and the free memory, and can be limited by `PROCESSES=15`. Each run replaces the diagrams, so do the one with the target 85 last.

`results.tar.gz` contains the results so far, without photos. To continue on another computer, extract it first. Completed photos are not measured again:

```bash
mkdir -p work && tar xzf results.tar.gz -C work
```

| Script | Purpose |
| --- | --- |
| `native/build.sh` | Reference implementations of the metrics, and mozjpeg |
| `native/build_encoders.sh` | mozjpeg, jpegli and libaom as used by the prototype, for the computer and for Android |
| `download.py`, `photos.csv` | The photos with their source, author and license. `select_photos.py` made the list |
| `screenshots.py` | Creates screenshots |
| `check_metrics.py` | Compares the metrics with published ratings of people |
| `measure.py search` | Reduces each photo with each format, as the prototype does it |
| `measure.py grid` | Formats, qualities and resolutions for a crop of some photos |
| `experiments.py` | Repeated compression, enlarging, noise, digital zoom, speed, screenshots |
| `evaluate.py` | Tables and diagrams |
| `compare_targets.py` | Compares the sizes of the same photos for different targets |

Wikimedia Commons refuses original files after a few of them, so its photos are only downloaded when `COMMONS=1` is set. The script waits as long as the server asks for, which can take days.

### The Java Prototype

Reduces photos by the same code as the app, and prints the time and size:

```bash
cd ../.. && mvn -q -pl core,desktop test-compile
```

```bash
java --enable-native-access=ALL-UNNAMED -cp "core/target/classes:desktop/target/classes:desktop/target/test-classes:$(find ~/.m2 -name 'slf4j-api-2*.jar' | head -1)" \
  com.github.ruediste.p2psync.photo.PhotoReductionTool avif420 spikes/photo-reduction/work/lib/libphotoencoders.so \
  spikes/photo-reduction/work/java spikes/photo-reduction/work/photos/H00*.jpg
```

The formats are `jpeg420` (encoder of the JDK), `mozjpeg420`, `mozjpeg444`, `jpegli420`, `jpegli444`, `avif420` and `avif444`. Android does not guarantee to open the last one.

## Measurements on a Phone

1. Build the encoders. This requires the NDK (`sdkmanager 'ndk;30.0.16248370'`), CMake and Ninja. Without this step, the app only offers the encoders of Android, `jpeg420` and `webp`.

   ```bash
   native/build_encoders.sh android
   ```

   For an emulator, use `native/build_encoders.sh android x86_64`.

2. Install the debug version of the app, and open _Photo test_ in the launcher once.

   ```bash
   cd ../../android && ./gradlew :app:installDebug
   ```

3. Copy photos to the phone, or choose some on the page using _Add photos_. They should include 12, 50 and 200 megapixels.

   ```bash
   python3 download.py H001 H002 F001   # 13, 12 and 48 megapixels
   adb push work/photos/{H001,H002,F001}.jpg /sdcard/Android/data/io.github.ruediste.p2psync.debug/files/photos/
   ```

4. Choose the formats on the page and start, or use the command below. The screen can be switched off. `avif420lib` calculates the score with the decoder of the library, `avif420` with the one of Android, see the [report](report.md#avif-and-the-decoder-of-android).

   ```bash
   adb shell am start -n io.github.ruediste.p2psync.debug/io.github.ruediste.p2psync.photo.PhotoTestActivity \
     --es formats mozjpeg420,mozjpeg444,avif420 --ef target 85 --ei tiles 16
   ```

5. Copy the results to the computer. There is a CSV file per run, with the time of each step in milliseconds and the maximum memory of the app in megabytes.

   ```bash
   adb pull /sdcard/Android/data/io.github.ruediste.p2psync.debug/files/results work/phone
   ```

Tap a result on the page to compare it with the original: tapping the photo switches between them, and two fingers zoom.
