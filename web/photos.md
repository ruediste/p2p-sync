---
title: Smaller photos
description: Compare photos with their smaller versions, as P2P Sync stores them
permalink: /photos
---
# Can you see the difference?

When backing up your photos, P2P Sync can store them in smaller files. Without a visible difference, this saved about 45% of the space in our test with 89 photos. Find the original yourself:
{: .lead}

<div id="compare" hidden>
  <div class="controls">
    <div class="choice" id="version" role="group" aria-label="Version"></div>
    <div class="choice" id="zoom" role="group" aria-label="Enlargement"></div>
    <div class="choice" id="view" role="group" aria-label="View"></div>
    <div class="choice" id="mode" role="group" aria-label="Mode"></div>
  </div>
  <div id="stage">
    <div class="pane front" tabindex="0" role="img"><img alt=""><b></b><i hidden></i></div>
    <div class="pane" tabindex="0" role="img"><img alt=""><b></b><i hidden></i></div>
  </div>
  <div class="answer">
    <p id="text" aria-live="polite"></p>
    <div class="buttons" id="answers"></div>
    <div class="buttons"><button id="previous">Previous photo</button><button id="next">Next photo</button></div>
  </div>
  <p id="score" aria-live="polite"></p>
</div>
<noscript><p class="note">The comparison requires JavaScript. It runs in your browser, and neither stores nor sends anything.</p></noscript>
<script src="{{ '/assets/compare.js' | relative_url }}" defer></script>

## How to compare

- **Drag** to move both versions together. At 100%, one pixel of the photo is one pixel of your screen. Set the zoom of the browser to 100% as well.
- **Swap in place** is the strictest way to compare: tap the photo or press the space bar, and watch what changes.
- **Guessing is right half of the time.** If you do not see a difference, choose "Can't tell".

You see the part of each photo which has the lowest score at 85, so where a difference is the most likely. The answers are not stored or sent.

## The two versions

The number is the score a smaller photo has to reach at least, everywhere in the photo. 100 would be identical to the original.

| | Space saved | In our comparison |
| --- | --- | --- |
| **No visible difference** (85) | about 45% | Not visible, even when enlarged to 400% |
| **No visible difference unless enlarged** (75) | about 68%, estimated | Not visible at 100%, but in most photos at 400% |

The app currently only offers 85, with the name _Smaller files_. A choice with 75, and entering your own score, are [planned](https://github.com/ruediste/p2p-sync/issues/22).

## How it works

- **Each photo gets its own compression.** A smooth sky needs a higher quality than a meadow. The app compresses a photo several times, compares the result with the original using a [metric for visible differences](https://github.com/cloudinary/ssimulacra2), and keeps the smallest file which is good enough everywhere in the photo.
- **The resolution remains**, and so do the date, the place and the other details of the photo.
- **The files remain normal JPEG photos**, which every application can open.
- **It is your choice.** _Best quality_ is preselected, and stores your photos unchanged. You can change the setting at any time for the photos added afterwards.

## What you should know

- **The savings depend on the photo.** The photos on this page save between 41% and 72% at 85, and between 71% and 87% at 75. If less than 20% would be saved, the photo is stored unchanged. This is often the case for photos sent by a messenger, as they are compressed already.
- **It cannot be undone.** If you remove the original from your phone, only the smaller version remains. Choose _Best quality_ if you want to edit your photos later.
- **This is not a proof.** Only one person compared 12 photos. At 85, they saw no difference in any of the 17 comparisons, enlarged up to four times. At 75, they saw none at the original size, but recognized 10 of 12 photos enlarged four times. Your eyes, your screen or your photos may give a different result. The measurements are described in the [report](https://github.com/ruediste/p2p-sync/blob/main/spikes/photo-reduction/report.md).
- HDR photos, motion photos and panoramas are not reduced, and neither are videos. On the desktop, photos are currently only reduced on Linux.

There is no released version yet, see [Download]({{ '/' | relative_url }}#download).

## Photos on this page

Public test photos, licensed under [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/). They were cropped, and compressed for the smaller versions. The results have the same license.

- Houses by the river, stone floor, bars in front of a wall: [FloreView](https://lesc.dinfo.unifi.it/FloreView/) by LESC, University of Florence (D11_L1S4C2, D46_L5S5C2, D29_L6S1C2)
- Toy cars, cutting board: [VISION](https://lesc.dinfo.unifi.it/VISION/) by LESC, University of Florence (D08_I_natWA_0114, D31_I_natWA_0002)
- Orange flower: [HDR+](https://hdrplusdata.org) by Google (6G7M_20150321_151956_104)
