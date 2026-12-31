# Smaller Photos Without Visible Loss

## Real Phone

Measured on 31 December 2026 with the prototype, a target of 90 and 16 searched tiles. The raw data is in [`phone`](phone), with the results of the computer in `computer.csv`.

| Phone | |
| --- | --- |
| Model | Samsung Galaxy S21 (SM-G991U), Android 15 |
| Processor | Snapdragon 888 (SM8350), 8 cores with 1.8 to 2.8 GHz |
| Memory | 7.5 GB, of which 2.6 GB were available |
| Heap limit of an app | 256 MB |

It was a high-end phone in 2021. A current phone of the middle class was not available, so the times are only a rough guide for those.

### Summary

- **The rules give the same result on the phone and the computer** for mozjpeg and jpegli: always the same quality, and files which differ by at most 0.01% in size.
- **AVIF must not be verified with the decoder of Android.** Its rounding differs by 1 for about 5% of the values, which is invisible but reduces the score. Decoding with the included library solves this, see [below](#avif-and-the-decoder-of-android).
- **Ten seconds per photo are not realistic.** A photo of 12 megapixels takes about 26 seconds with AVIF and 14 with mozjpeg 4:2:0. If it is really reduced, it takes about 20 to 30 seconds. Most of this is needed to calculate the score.
- **48 megapixels work** with less than 1 GB of memory, in 40 to 70 seconds. **200 megapixels work too**, but need up to 3.3 GB and three minutes, which is at the limit.
- **Few photos are reduced at a target of 90**: 5 of 9 with AVIF, 3 of 9 with mozjpeg 4:2:0, and at most one with the others. Five of the nine photos were taken in low light and contain much noise, so this is not a representative selection.

### Time, Size and Memory

`avif420` uses the decoder of Android to calculate the score, `avif420lib` the one of the included library. Size and times are medians of all photos, also of those which are not reduced in the end. The size is the last one tried, compared to the original.

**12 megapixels** (9 photos of 10 to 16 megapixels: H001 to H005, F005, F021, F035, F039)

| Format | Reduced | Size | Decode | Search | Verify | Total | Longest | Maximum memory |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `avif420lib` | 5 | 75% | 0.1 s | 13 s | 11 s | 26 s | 42 s | 647 MB |
| `avif420` | 2 | 87% | 0.1 s | 23 s | 5 s | 31 s | 46 s | 602 MB |
| `mozjpeg420` | 3 | 93% | 0.1 s | 9 s | 4 s | 14 s | 25 s | 629 MB |
| `mozjpeg444` | 1 | 93% | 0.1 s | 10 s | 4 s | 16 s | 28 s | 713 MB |
| `jpegli420` | 1 | 89% | 0.1 s | 6 s | 0.3 s | 7 s | 19 s | 512 MB |
| `jpeg420` | 0 | 92% | 0.1 s | 9 s | 0.2 s | 9 s | 13 s | 479 MB |

All photos which are not reduced are `NOT_WORTH_IT`: less than 20% would be saved. This is decided before the score of the whole photo is calculated, so formats which rarely save enough look faster than they are.

**48 megapixels** (F001)

| Format | Outcome | Size | Decode | Search | Verify | Total | Maximum memory |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `avif420lib` | reduced | 74% | 0.3 s | 23 s | 46 s | 70 s | 875 MB |
| `avif420` | not worth it | 85% | 0.4 s | 19 s | 17 s | 36 s | 711 MB |
| `mozjpeg420` | reduced | 71% | 0.5 s | 8 s | 41 s | 49 s | 847 MB |
| `mozjpeg444` | reduced | 69% | 0.4 s | 13 s | 44 s | 57 s | 996 MB |
| `jpegli420` | reduced | 78% | 0.5 s | 6 s | 32 s | 38 s | 795 MB |
| `jpeg420` | not worth it | 83% | 0.4 s | 9 s | 1 s | 10 s | 708 MB |

**192 megapixels** (F001 put together four times, so the size says nothing about real photos)

| Format | Outcome | Decode | Search | Verify | Total | Maximum memory |
| --- | --- | --- | --- | --- | --- | --- |
| `avif420` | not worth it | 1.7 s | 20 s | 66 s | 88 s | 1451 MB |
| `mozjpeg420` | reduced | 1.7 s | 11 s | 159 s | 172 s | 2644 MB |
| `mozjpeg444` | not worth it | 1.8 s | 13 s | 51 s | 66 s | 3268 MB |
| `jpegli420` | not worth it | 1.7 s | 7 s | 4 s | 13 s | 1100 MB |
| `jpeg420` | not worth it | 1.7 s | 10 s | 3 s | 15 s | 1518 MB |

`avif420lib` was not tried with this size.

### AVIF and the Decoder of Android

With the decoder of Android, the search selected a quality up to 7 steps higher than on the computer, and files up to 35% larger. Four of ten photos were therefore not reduced on the phone, but on the computer.

The same AVIF files were decoded on both, and the pixels compared. Android enlarges the colors with the simple filter "nearest", and about 5% of the values differ by 1 from the same calculation of libavif. This has a surprisingly large influence:

| Worst tile, quality 91 | H002 | H005 |
| --- | --- | --- |
| libavif, as in the prototype | 90.3 | 90.3 |
| libavif with the filter "nearest" | 90.2 | 90.0 |
| Android | 89.0 | 87.2 |

So the filter hardly matters, but the rounding does. At a target of 80, the difference was only about 0.3. The median of all tiles drops by less than 0.6, only a few tiles are affected strongly.

`avif420lib` therefore decodes with the included library. The results of all ten photos have the same quality and score as those of the computer, and the size of the files differs by at most 28 bytes. Decoding a photo by an app which uses the decoder of Android still adds these rounding differences, as it does for every AVIF file.

**Open:** a metric which reacts this strongly to differences of 1 is stricter than necessary in some tiles near 90. This should be considered when the target is chosen.

### Differences to the Computer

| Format | Quality | Size of the file |
| --- | --- | --- |
| `mozjpeg420`, `mozjpeg444`, `jpegli420` | the same for all photos | up to 0.01% |
| `avif420lib` | the same for all photos | less than 0.01% |
| `avif420` | 2 lower to 7 higher | 9% smaller to 35% larger |
| `jpeg420` | the same for all photos | 0.6 to 8% smaller on the phone, as the encoder of Android differs from the one of the JDK |

### What Takes the Time

Calculating the score takes most of it, about 0.5 seconds per tile and thread. A photo of 12 megapixels has 48 tiles, one of 48 megapixels 192. Encoding the whole photo once takes 3 to 5 seconds with mozjpeg, and 3 to 8 with AVIF.

| Threads | `avif420lib` | `mozjpeg420` | Maximum memory |
| --- | --- | --- | --- |
| 1 | 48 s | 48 s | 505 MB |
| 2 | 25 s | 25 s | 579 MB |
| 3 (default on this phone) | 20 s | 21 s | 600 MB |
| 4 | 17 s | 17 s | 619 MB |

Measured with H005. **Recommendation: keep the limit of half of the heap, which results in 3 threads.** The fourth only saves another 15%, and leaves less of the heap for the files of large photos. To get close to ten seconds, the metric has to become faster, for example by native code, or fewer tiles have to be verified.

With the screen off and the state "unplugged", the times are about the same: 4 to 8% longer for all formats except `avif420` with 17%. The phone was still connected by USB, only its state was set by `dumpsys battery unplug`. The temperature of the battery rose from 29 to 37 °C during about 50 minutes, with the thermal status "light".

### Large Photos

The largest photo which can be reduced on this phone is one of 200 megapixels, at the limit. The prototype only checks for three times the size of the decoded photo, 2.3 GB in this case, while `mozjpeg444` needed 3.3 GB. Also, a file of 42 MB was larger than the free part of the heap at one point, which was logged as a lack of memory. The run continued nevertheless.

Recommendation: only reduce photos of up to about 50 megapixels, and keep larger ones, unless the check is made stricter and depends on the format.

### Special Cases

| Photo | Result |
| --- | --- |
| Rotated, with a location | time, location and orientation are the same in the results, checked by `exiftool`. In AVIF, the gallery database of the phone also shows the rotation |
| With the marker of a gain map | not reduced (`HDR`). The marker was added to a normal photo, a real HDR photo was not tested |
| Truncated file | **was reduced.** Android decodes it without an error and fills the rest with gray. Fixed: it is now `INCOMPLETE`. The run continued with the next photo in both cases |
| HEIC | not tested |

No crash occurred, and Android did not end the app.

### Checked by a Person

| Check | Result |
| --- | --- |
| AVIF of 12 and 48 megapixels in the Samsung gallery | all three files open and look normal, the rotated one with the right orientation |
| AVIF sent by WhatsApp | opens and looks right. Whether WhatsApp converts the file was not examined |
| Results compared with the original on the page | no difference visible |
| Using the test page | works: choosing formats, adding photos, starting and stopping. Added photos cannot be removed on the page |
