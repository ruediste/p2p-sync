# Smaller Photos Without Visible Loss

The result of the spike for [issue 14](https://github.com/ruediste/p2p-sync/issues/14). How to repeat the measurements is described in the [README](README.md).

## Recommendation

Reducing photos works, and saves about half of the space for photos of phones.

| Parameter | Value |
| --- | --- |
| Format and encoder | JPEG by mozjpeg, chroma subsampling 4:2:0, the same library on the phone and the computer |
| Metric | SSIMULACRA 2, the Java version in `core` |
| Target | 85 in the worst tile, see [Limits](#limits-of-the-target) |
| Resolution | always the original one. So no filters for scaling are needed |
| Range of qualities | 50 to 98, starting at 91 |
| Tiles | 512 x 512 pixels. 16 for the search, then only the worst 8 of them. The result is verified with all tiles |
| Kept as it is | saving less than 20%, HDR, transparency, incomplete files, more than about 50 megapixels on a phone, HEIC, AVIF, and JPEG with less than 1 bit per pixel |
| Repeated reduction | must be prevented: mark reduced photos |

**Why JPEG and not AVIF?** AVIF saves a bit more: 52% instead of 45% of all files together. But every device and program can open a JPEG, and the reduced file is the only one left. mozjpeg also needs about half of the time of AVIF on the phone, and makes the app 0.3 MB larger, all three encoders together 4.4 MB. AVIF is a good choice if the space matters more. It would then need a grid of cells, 4:2:0, and its own decoder for the score.

## Limits of the Target

At first the target was 90, also for the measurements on the phone. It was changed to 85, because 90 saves only 24% with AVIF and 12% with mozjpeg, see [Target and Size](#target-and-size).

- **At the original size, 85 is well supported.** Neither CVVDP nor Butteraugli rate a difference as clearly visible in any of the 97 photos reaching the target. In published ratings, JPEG images with this score are rated only slightly lower than those with 90 (median 84.8 instead of 87.2), see [metrics.md](metrics.md).
- **Enlarged to twice the size, differences can be visible.** CVVDP rates 8 of 15 crops as clearly visible for mozjpeg, and 9 of 15 for AVIF. At 90, there are none. The crops contain many photos taken in low light and camera RAW, so they are more difficult than usual.
- **No difference was seen by eye.** One person compared 12 photos reduced with mozjpeg at 85 on a screen on 31 December 2026, without knowing which one was the original. The part with the lowest score was shown, and the images were swapped in place, the strictest way to compare. The answer was "can't tell" in all 17 comparisons: 2 at the original size, 11 enlarged to twice and 4 to four times the size. This is a small test: other people, screens and photos could give a different result.

## Answers

1. **Format.** Size at the target compared to jpegli, median: AVIF 80%, mozjpeg 91%, libjpeg-turbo (`Bitmap.compress`) 112%, WebP 116%. A choice per photo is not worth it, as AVIF is the smallest for 97% of the photos. Screenshots are different: JPEG hardly helps (97% of the PNG with jpegli), while lossless WebP needs 25% without any loss. So use that for PNG, or keep it. This was only tried with 8 generated screenshots, and is not part of the prototype.
2. **Metric.** SSIMULACRA 2 agrees best with the ratings of CID22 (rank correlation 0.68 for the best images, CVVDP 0.66, Butteraugli 0.58), and well with those of JPEG AIC-4 up to one just noticeable difference (0.94, CVVDP 0.93, Butteraugli 0.85). CVVDP and Butteraugli are used to check it. The comparison with sources is in [metrics.md](metrics.md).
3. **Targets.** 85 for the compression. No target is needed for the resolution, as it is not reduced. For enlarged photos see above.
4. **Tiles.** With 16 tiles only, 27% of the photos (mozjpeg) and 33% (AVIF) would miss the target in another tile. Therefore all are verified. Allowing a tenth of the tiles to miss the target saves another 12% with mozjpeg and 6% with AVIF, but the worst tile then has a score down to 82.5. As this could be a face, it is not recommended.
5. **Resolution.** Does not help. At 84% of the width and height, only a third of the photos can reach the target at all, and their files are 21% larger with mozjpeg, because the quality has to be higher. This is also the case for photos enlarged digitally.
6. **Noise.** Costs space: weak noise (standard deviation 2 of 255) makes the files 14% larger, strong noise (8) 150%. It is treated as detail, which is safe. Removing it before is not an option: even a blur of 0.6 pixels lowers the score to 82. Photos taken in low light still save 39%.
7. **Scaling.** Not needed. If it was: enlarging with Lanczos instead of bilinear raises the score by about 7 points, so the simple filter of viewers has to be used for the score.
8. **Encoder.** mozjpeg 4:2:0. 4:4:4 needs 5% more, also with jpegli. `Bitmap.compress` needs 23% more than mozjpeg, but no library. For AVIF, libaom with speed 6: 5 is seven times slower and saves 5%, 8 needs 3% more. Android only guarantees to open AVIF with 4:2:0 and up to 8.9 megapixels per coded image, therefore the grid of cells.
9. **Repeated compression.** Every repetition loses 5 to 7 points, as only the previous file is known: 85, 80, 75, 70 with mozjpeg. The second result is still acceptable (CVVDP at least 9.62), the third is not (9.38). Photos below 1 bit per pixel were never reduced, and none of the 3 HEIC photos. Photos sent by a messenger save 10%.
10. **Savings and time.** See the diagram and the tables below. On the phone, 12 megapixels took 14 seconds with mozjpeg before the search became [faster](#faster-reduction). Ten seconds seem possible, but this has not been measured yet.

![Size of the result for each format](diagrams/savings.png)

![File size and score for each format](diagrams/size-score.png)

**Savings at the target 85** for all files together, and in brackets the part of the photos which are reduced:

| Kind | Photos | libjpeg-turbo 4:2:0 | jpegli 4:2:0 | mozjpeg 4:2:0 | WebP | AVIF 4:2:0 |
| --- | --- | --- | --- | --- | --- | --- |
| Phone | 34 | 39% (100%) | 41% (94%) | 48% (100%) | 32% (71%) | 56% (100%) |
| Phone, 48 megapixels or more | 1 | 41% (100%) | 42% (100%) | 55% (100%) | 37% (100%) | 59% (100%) |
| Phone, low light | 25 | 7% (28%) | 30% (92%) | 39% (100%) | 14% (48%) | 47% (96%) |
| Older phone | 13 | 41% (100%) | 45% (100%) | 55% (100%) | 41% (85%) | 58% (100%) |
| Phone, HEIC | 3 | 0% (0%) | 0% (0%) | 0% (0%) | 0% (0%) | 0% (0%) |
| Sent by a messenger | 13 | 1% (8%) | 11% (46%) | 10% (38%) | 14% (54%) | 24% (69%) |
| All | 89 | 27% (63%) | 37% (84%) | 45% (88%) | 26% (62%) | 52% (91%) |

**The worst cases** at 85, according to the other metrics. CVVDP below 9.6 or Butteraugli above 1.4 is considered as clearly visible:

| Photo | Kind | Format | Score | CVVDP | Butteraugli |
| --- | --- | --- | --- | --- | --- |
| V018 | messenger | mozjpeg 4:2:0 | 85.9 | 9.73 | 0.74 |
| V020 | messenger | mozjpeg 4:2:0 | 86.0 | 9.75 | 0.79 |
| F004 | phone | mozjpeg 4:2:0 | 86.8 | 9.91 | 0.84 |
| K007 | camera RAW | AVIF 4:2:0 | 85.3 | 9.72 | 0.75 |
| V020 | messenger | AVIF 4:2:0 | 85.3 | 9.72 | 0.82 |

Two of the 99 photos, both made from camera RAW with much noise, do not reach the target with 4:2:0 at any quality. They are kept.

## What Is Missing

- The time of the faster version on a phone, and photos compared on its screen: [issue 18](https://github.com/ruediste/p2p-sync/issues/18).
- Some kinds of photos: only one with 48 megapixels at 85 (two at 90), three HEIC, no JPEG of good cameras, and no real screenshots or transparent photos. Wikimedia Commons, which has them, limits the downloads.
- Smooth gradients such as a sky are a known weakness of all these metrics, see [metrics.md](metrics.md#4-known-weaknesses). They were not checked separately.
- In the prototype, metadata is only preserved from JPEG to JPEG or AVIF.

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

The search was done for the targets 90 (247 photos), 85, 77, 60 and 45 (the first 99 of these photos). The grid uses crops of 60 photos, and the experiments those of 15. The raw data is in `results.tar.gz`.

### Target and Size

The same 89 photos for all targets, without camera RAW.

Space saved in all files together, if photos saving less than 20% are kept. In brackets the part of the photos which are reduced:

| Format | 45 | 60 | 77 | 85 | 90 |
| --- | --- | --- | --- | --- | --- |
| AVIF 4:2:0 | 90% (100%) | 85% (100%) | 69% (100%) | 52% (91%) | 24% (65%) |
| mozjpeg 4:2:0 | 86% (100%) | 81% (100%) | 65% (97%) | 45% (88%) | 12% (38%) |
| mozjpeg 4:4:4 | 85% (100%) | 79% (100%) | 63% (94%) | 42% (85%) | 11% (29%) |
| jpegli 4:2:0 | 85% (100%) | 80% (100%) | 62% (97%) | 37% (84%) | 9% (26%) |
| libjpeg-turbo 4:2:0 | 81% (100%) | 76% (97%) | 59% (90%) | 27% (63%) | 3% (11%) |
| WebP | 85% (100%) | 79% (100%) | 59% (94%) | 26% (62%) | 2% (3%) |

Size of the reduced photo compared to the original, median of the photos reaching all targets:

| Format | 45 | 60 | 77 | 85 | 90 |
| --- | --- | --- | --- | --- | --- |
| AVIF 4:2:0 | 10% | 15% | 30% | 49% | 74% |
| mozjpeg 4:2:0 | 14% | 20% | 34% | 54% | 85% |
| jpegli 4:2:0 | 16% | 20% | 37% | 62% | 88% |
| libjpeg-turbo 4:2:0 | 20% | 25% | 40% | 74% | 92% |

- **The target matters more than the format.** From 90 to 85, the space saved doubles with AVIF, and almost quadruples with mozjpeg 4:2:0.
- **At 90, AVIF is clearly better than mozjpeg.** At 85 and below, it only saves 3 to 7 percentage points more.
- **77 and below are visible** according to CVVDP or Butteraugli: at 77 for 23% of the photos with mozjpeg and 30% with AVIF, at 60 and 45 for all of them.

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
