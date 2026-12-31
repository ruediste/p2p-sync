# Smaller Photos Without Visible Loss

**Target: 85.** At first, 90 was used, also for the measurements on the phone. But it saves only half as much space with AVIF, and about a quarter with mozjpeg, see [Target and Size](#target-and-size). At 85, neither CVVDP nor Butteraugli rate a difference as clearly visible in any of the 99 photos. At 77 they do for about 30% of them. Nobody has compared photos reduced with 85 by eye yet.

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

## Measurements on the Computer

**Preliminary**, as of 31 December 2026. The search is complete for the targets 90 (247 photos), 85, 60 and 45 (the first 99 of these photos), and partly for 77. The grid, the experiments and the comparison of the metrics with the ratings of people are missing. The raw data is in `results.tar.gz`.

### Target and Size

The same 89 photos for all targets, without camera RAW. The columns for 77 are from the first 40 of them, so they are not exactly comparable.

Space saved in all files together, if photos saving less than 20% are kept. In brackets the part of the photos which are reduced:

| Format | 45 | 60 | 77 (40 photos) | 85 | 90 |
| --- | --- | --- | --- | --- | --- |
| AVIF 4:2:0 | 90% (100%) | 85% (100%) | 67% (100%) | 52% (91%) | 24% (65%) |
| mozjpeg 4:2:0 | 86% (100%) | 81% (100%) | 64% (95%) | 45% (88%) | 12% (38%) |
| mozjpeg 4:4:4 | 85% (100%) | 79% (100%) | 61% (90%) | 42% (85%) | 11% (29%) |
| jpegli 4:2:0 | 85% (100%) | 80% (100%) | 60% (95%) | 37% (84%) | 9% (26%) |
| libjpeg-turbo 4:2:0 | 81% (100%) | 76% (97%) | 57% (85%) | 27% (63%) | 3% (11%) |
| WebP | 85% (100%) | 79% (100%) | 57% (90%) | 26% (62%) | 2% (3%) |

Size of the reduced photo compared to the original, median of the photos reaching all targets:

| Format | 45 | 60 | 77 (40 photos) | 85 | 90 |
| --- | --- | --- | --- | --- | --- |
| AVIF 4:2:0 | 10% | 15% | 30% | 49% | 74% |
| mozjpeg 4:2:0 | 14% | 20% | 34% | 54% | 85% |
| jpegli 4:2:0 | 16% | 20% | 39% | 62% | 88% |
| libjpeg-turbo 4:2:0 | 20% | 25% | 40% | 74% | 92% |

- **The target matters more than the format.** From 90 to 85, the space saved doubles with AVIF, and almost quadruples with mozjpeg 4:2:0.
- **At 90, AVIF is clearly better than mozjpeg.** At 85 and below, it only saves 3 to 7 percentage points more.
- 45 and 60 are below what is considered invisible, see [Comparison of Metrics](metrics.md#3-which-score-is-not-noticeable). 77 is slightly below the 80 which the authors of the metric state for a comparison side by side. Nobody has looked at results of these targets yet.

### Target 90, All Photos

212 photos without camera RAW: AVIF saves 21% in total and reduces 58% of the photos, mozjpeg 4:2:0 12% (37%), jpegli 4:2:0 7% (22%), and WebP 1% (2%). WebP reaches the target for only 19% of the photos.

| Kind | Photos | mozjpeg 4:2:0 | AVIF 4:2:0 |
| --- | --- | --- | --- |
| Phone | 66 | 16% (50%) | 27% (82%) |
| Phone, 48 megapixels or more | 2 | 32% (100%) | 26% (100%) |
| Phone, low light | 74 | 6% (28%) | 14% (58%) |
| Older phone | 26 | 22% (69%) | 31% (81%) |
| Phone, HEIC | 12 | 0% (0%) | 0% (0%) |
| Sent by a messenger | 32 | 2% (16%) | 3% (12%) |

HEIC and photos sent by a messenger are hardly worth trying at this target.

### AVIF Has to Be Decoded by the Included Library

The first measurements decoded AVIF with Pillow. Like the decoder of Android, it rounds differently from the included library: 11 to 21% of the values differ, mostly by 1. Near 90, this lowers the score by up to 3.5 points, below 60 by at most 0.2. At a target of 90, the files of AVIF were too large by a median of 5%, and it seemed to save 13% instead of 24%. AVIF was therefore measured again, using the included library.

### Faster Reduction

`PhotoReducer` was improved after the measurements on the phone, so the times there are those of the version before.

1. **The metric takes half of the time**: 34 instead of 71 ms per tile and thread on a computer, with the same score to four decimals. It ignores color components with a weight close to zero. These are two of three components in full resolution, where most of the time was spent. It also uses half of the memory, so twice the number of threads fit into the heap of a phone.
2. **Only the 8 worst of the 16 tiles are compared after the first step**, and their originals are prepared once. If the quality changes by 8 or more since they were chosen, all 16 are compared again, as other tiles can be the worst then. The montage always contains all 16: AVIF distributes the quality depending on the other tiles, and with a montage of only 8, it found another quality for 3 of 9 photos.
3. **Give up early.** If a quality misses the target, and the montage suggests that the file gets too large already, the whole photo is encoded to confirm this. So no photo is given up wrongly because of the estimate.
4. **The first quality depends on the target.** It is the typical one for 85, and higher or lower for another target.
5. **The tiles likely to be the worst are verified first**, the others only if those reach the target.

**Comparison** with the version before, using the 9 photos of 12 megapixels measured on the phone, with `avif420` and `mozjpeg420` on the computer: the outcome is the same for all, and also quality, score and size of all reduced photos.

On a computer with four cores this saves only about 5 to 15% of the total time, because encoding takes most of it there. On the phone, the metric took most of the time, about 0.5 seconds per tile and thread. **Estimate, not measured yet:** about 15 instead of 26 seconds for AVIF and 12 megapixels.
