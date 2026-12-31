# Comparison of Metrics

Which metric tells best whether a reduced photo differs visibly from the original? This is the research for the [report](report.md), which contains the decision and the own checks.

Labels: **[A]** source is the metric's author; **[I]** independent; **[P]** partly independent (the author of SSIMULACRA 2, J. Sneyers, is a co-author, but the metric did not come out best); **[calc]** calculated here from published per-image scores; **[inf]** my inference. Numbers in brackets are sources at the end. "Not verified" means no opened source gave it.

## 1. Conclusion

1. **Main metric: SSIMULACRA 2.** Target for compression: **at least 85** in every tile. Good near the threshold for JPEG and AVIF, simple to port, BSD licence.
2. **Second: ColorVideoVDP (CVVDP).** Target: **at least 9.85 JOD**, display `standard_fhd`. Best overall in the two AIC-3 (SDR) evaluations, models human contrast sensitivity, and needs a viewing condition.
3. **Third: Butteraugli**, to find local errors. Weakest evidence of the three, so it is used to flag photos, not to set the target. The limits are derived in the report.

Cheap additional checks: IW-SSIM and MS-SSIM did very well in the same studies, but ignore colour.

No metric is proven for the exact task. The best near-threshold data has only 5 source images and **no WebP**, no scaling, no recompression. CID22 has WebP. The report therefore checks WebP with CID22.

## 2. Comparison

HF = distortions up to 1 JND (115 images), all = 300 images, SROCC, JPEG AIC-3 data, 5 sources, 6 codecs [1, P]. CID22 = SRCC over all 22k images [3, A]: SSIMULACRA 2 was tuned on part of it, so its value is too favourable; the others were not tuned on it as far as the paper says.

| Metric | AIC-3 HF | AIC-3 all | CID22 | Pooling | Developed with | Licence |
|---|---|---|---|---|---|---|
| SSIMULACRA 2 | 0.831 | 0.905 | 0.882 (0.885 on held-out part) | mean and 4-norm of error maps, 6 scales [4] | CID22 (201 of 250 references), TID2013, KADID-10k, KonFiG [3, 4] | BSD |
| CVVDP | 0.852 | **0.960** | not verified | p-norm over pixels, bands, channels [5] | XR-DAVID, UPIQ (contains TID2013 and LIVE) [5, 6] | MIT |
| Butteraugli 3-norm | 0.857 | 0.893 | 0.839 | local map, then max or p-norm | tuned "within a small range", about JPEG quality 90-95 [7] | Apache-2.0 (original), BSD-style (libjxl) |
| Butteraugli max | not verified | not verified | 0.774 | worst pixel | same | same |
| IW-SSIM | 0.867 | 0.944 | not verified | weighted by information | not verified | no reference code checked |
| MS-SSIM | 0.855 | 0.927 | 0.755 | mean | not verified | in libvmaf, BSD+Patent |
| HDR-VDP-3 | 0.873 | 0.929 | not verified | see [1] | not verified | not verified |
| NLPD | 0.873 | 0.917 | not verified | see [1] | not verified | not verified |
| DSSIM | not verified | not verified | 0.840 | mean absolute deviation [8] | not verified | **AGPL or commercial: not usable** |
| PSNR-HVS | 0.774 | 0.877 | 0.810 | mean, 8x8 blocks | not verified | in libvmaf |
| VMAF | 0.635 | 0.889 | 0.816 | mean, then regression | video | BSD+Patent |
| VMAF-NEG | 0.810 | 0.915 | not verified | same | same | BSD+Patent |
| VIF | 0.839 | 0.905 | not verified | global | not verified | not verified |
| FSIM / FSIMc | 0.604 / 0.633 | 0.861 / 0.875 | 0.801 | weighted mean | not verified | not verified |
| LPIPS | 0.814 | 0.867 | 0.732 | mean of network features | patches (BAPPS) | BSD |
| DISTS | **0.432** | 0.801 | not verified | global texture statistics | robust to changed texture by design [9] | MIT |

(Pooling of IW-SSIM, MS-SSIM, PSNR-HVS, VMAF, VIF, FSIM, LPIPS and DISTS is from general knowledge, not checked in a source. AIC-3 values are for full-resolution images. PSNR-HVS and PSNR-HVS-M are not the same; I found no near-threshold data for the -M variant.)

What this means:

- **Rankings near the threshold differ from the overall ones.** VMAF, FSIM, DISTS and TOPIQ (0.017) collapse up to 1 JND. Reject them. The authors explain this for learned metrics by missing high-quality training data [1].
- Among the usable ones, HF differences are small (0.83 to 0.87). With 5 sources, do not read a ranking into them [inf]. CVVDP wins clearly only over the full range; for that a significance test exists [2, P].
- For **JPEG and AVIF only**, up to 1 JND (31 images): IW-SSIM 0.952, SSIMULACRA 2 0.939, CVVDP 0.925, MS-SSIM 0.919, VMAF-NEG 0.799 [calc from 10]. These are higher because JPEG AI is excluded.
- HDR data, 5 other sources [11, P]: SSIMULACRA 2 PLCC 0.906, Butteraugli p-norm 0.882, Butteraugli max 0.836, CVVDP 0.736. So **CVVDP is not always the best**, a reason to use both.
- A study of 33 metrics on basic vision tests [12, I with regard to SSIMULACRA 2 and Butteraugli, which it does not cover; its authors made CVVDP]: SSIM over-emphasizes fine detail; LPIPS and DISTS over-emphasize colour; VMAF models masking only for clearly visible contrast; CVVDP was the closest match for contrast matching across colours.

## 3. Which score is "not noticeable"?

### Published statements

| Source | Condition | Score |
|---|---|---|
| SSIMULACRA 2 readme [4, A] | average observer, 1:1, normal distance | 80 side by side, 85 switching in place, 90 flicker |
| CID22 paper, approximate alignment [3, A] | visually lossless / high quality | SSIMULACRA 2 90 / 65; Butteraugli 3-norm 0.5 / 1.6; DSSIM 0.001 / 0.003; MS-SSIM 0.998 / 0.992; PSNR-HVS 50 / 40; VMAF 96 / 91 |
| KonJND-1k threshold images scored in [3, A], read from figure 6 | crowd, slider and flicker, average person | SSIMULACRA 2 about 64 (+-5), Butteraugli 3-norm about 1.6, VMAF about 91 |
| Flicker test, 25 people, 10 images, JPEG, 32" 4K [13, I] | lowest quality without visible flicker, mean (range) | MS-SSIM 0.9970 (0.988-0.9998), IW-SSIM 0.9970, FSIM 0.9997, PSNR-HVS 44.7 (37.8-51.8), VMAF 94.8 (90.0-97.2). JPEG quality 65 to 100, mean 87 |
| Butteraugli source [7, A] | not stated | below "good": same image; above "bad": visible. A Rust port quotes 1.0 and 2.0 for max-norm [14]. cjxl: distance 1.0 = "visually lossless" [15, A] |
| CVVDP [5, A] | depends on the display | 10 = identical; a drop of 1 JOD = 75% notice it. **No published "visually lossless" value found** |

**Warning:** the threshold *for the average person* in KonJND-1k is only about 64, but a crowd study with a slider is lenient: the JPEG quality at the threshold in [13] varied between people from 65 to 100. A target must therefore be well above the average threshold.

### Derived from the JPEG AIC-4 example data [10, calc]

The data contains subjective JND values and scores of nine metrics for 300 images (5 sources, crops of 620x800). 1 JND: about 75% pick the better image in a direct comparison, 0.5 JND about 63%, 0.25 JND about 57%, where 50% is guessing [inf, from the Thurstone model].

Score at a given visibility, interpolated per source, median (min to max over the 5 sources):

| | 0.5 JND, JPEG | 0.5 JND, AVIF | 1 JND, JPEG | 1 JND, AVIF |
|---|---|---|---|---|
| SSIMULACRA 2 | 81.5 (77.4-83.8) | 83.7 (81.5-85.2) | 75.3 (70.9-78.1) | 78.9 (76.0-81.1) |
| CVVDP | 9.81 (9.71-9.86) | 9.79 (9.78-9.83) | 9.62 (9.61-9.72) | 9.66 (9.65-9.73) |
| IW-SSIM | 0.9960 (0.9956-0.9973) | 0.9966 (0.9960-0.9971) | 0.9928 | 0.9943 |

Worst image accepted by a target:

| Target | JPEG | AVIF | 5 codecs without JPEG AI |
|---|---|---|---|
| SSIMULACRA 2 >= 80 | 0.69 JND | 0.88 JND | 1.30 JND |
| **SSIMULACRA 2 >= 85** | **0.39** | **0.19** | 0.73 (3 of 41 above 0.5) |
| SSIMULACRA 2 >= 90 | 0.01 | 0.03 | 0.06 |
| CVVDP >= 9.8 | 0.69 | 0.54 | 0.73 (4 of 47 above 0.5) |
| **CVVDP >= 9.85** | **0.39** | **0.19** | 0.42 (0 of 36 above 0.5) |
| CVVDP >= 9.9 | 0.23 | 0.19 | 0.31 |
| VMAF-NEG >= 95 | 0.04 | 0.19 | 0.24 |

- **The same score is not the same quality in all formats.** At equal visibility, AVIF needs about 2 to 4 points more SSIMULACRA 2 than JPEG. A single target of 85 covers both.
- **85 is a well-supported compression target, 80 is not.** 90 costs more space but gives almost no visible difference in any codec but JPEG AI.
- JPEG AI reaches 1.10 JND at SSIMULACRA 2 86 and CVVDP 9.91: learned codecs fool both metrics. All these cases are source 09, where [2] reports a problem with the crops. Not a format of this project.
- HDR data [11, calc]: no image above 0.5 JND had a Butteraugli p-norm below 1.27 (max-norm 3.7).

### Proposed targets [inf]

| Use | Target |
|---|---|
| Compression, worst tile | SSIMULACRA 2 >= 85 **and** CVVDP >= 9.85 in the evaluation |
| Scaling without compression | SSIMULACRA 2 >= 90. No study found that validates metrics for scaled down and enlarged photos near the threshold |
| Photo will be enlarged on screen | Not covered by 85. Use 90, or run CVVDP with half the pixels per degree. Most tests used about 1:1; CID22 used CSS pixels of 0.0213 degrees [3]. CVVDP `standard_fhd` is about 38 pixels per degree, `standard_4k` about 75 (calculated from its display file) |
| "Clearly visible" according to another metric | CVVDP < 9.6. For Butteraugli see the report |

Brightness and distance matter: in [16, I] bright (220 cd/m2) and close (30 pixels per degree) needed the highest quality, dark (10 cd/m2) and far (60) the lowest. Tests on a bright, close screen are the safe case.

## 4. Known weaknesses

| Topic | Finding |
|---|---|
| Smooth gradients, banding | General metrics are poor: best full-reference metric on a video banding set was VMAF with SROCC 0.34, the special metric CAMBI 0.71 [17, I]. SSIMULACRA 2, Butteraugli and CVVDP were not checked there (not verified). **Largest open risk for skies**: consider a separate check of smooth tiles |
| Fine texture | DISTS tolerates replaced texture by design, so it is unsuitable. SSIMULACRA 2 has a separate map for smoothing [4]. Accuracy for texture loss alone: not verified |
| Noise | No near-threshold study found. SSIM-type metrics compare pixels, so removed noise counts as an error: too strict, not unsafe [inf] |
| Colour | PSNR-Y, SSIM, MS-SSIM, IW-SSIM, VMAF, PSNR-HVS ignore colour as used in the studies. SSIMULACRA 2, Butteraugli and CVVDP include it. Important for 4:2:0 |
| Faces | No metric gives faces more weight. CVVDP's authors name the missing model of saliency as a limitation [5]. Hence worst tile, not mean |
| Reduced resolution | Not verified for any metric near the threshold. KADID and TID2013 contain some scaling or blur, mostly at visible levels |
| Large images | Mean-based pooling hides local errors [inf]. In [1], about half of the metrics gave significantly different accuracy on crops and full images, and crops were better |
| Encoder tuned for the metric | libaom has `tune=ssimulacra2`; its header says it tunes "in ways that have been shown to not come with a corresponding positive impact on subjective quality". `tune=iq` is also guided by SSIMULACRA 2, plus subjective checks, and libavif uses it by default in some cases [18]. jpegli and libjxl control quality by Butteraugli distance [15]. **So judge AVIF from libaom also with CVVDP, and jpegli not by Butteraugli alone** |
| Repeated compression | Every new JPEG encoding adds loss, 4:2:0 blurs colour each time [19, A, blog]. No study of metrics for a second generation found. Metrics compare with the *given* file, so losses of several runs add up unnoticed: mark reduced photos and do not reduce them again [inf] |

## 5. Tiles

- **512x512 is valid for SSIMULACRA 2:** all CID22 images it was tuned with are 512x512 [3]. The AIC-3 crops are 620x800 [1].
- It uses 6 scales, 1:1 to 1:32 [4], so a 512 tile is 16 pixels wide at the last one. Do not go much smaller [inf].
- CVVDP and Butteraugli: no tile study found. Use overlapping tiles or a margin, or calculate the map for the whole image and pool per tile [inf].
- Worst tile or percentile: in [16], the best percentile of a per-pixel visibility map was 86 for DPVM and 97 for HDR-VDP-3, so the single worst *pixel* is too strict. The worst *tile* already averages 262,144 pixels and corresponds to what people rated in the data sets, so it is the right level [inf].

## 6. Effort, time and memory

| Metric | Reference | Size | Port to plain Java [inf] |
|---|---|---|---|
| SSIMULACRA 2 | C++, `cloudinary/ssimulacra2` | 491 lines, plus Gaussian blur and XYB from libjxl | small: a few days including comparison with the reference |
| Butteraugli | C++, in libjxl | 2189 lines | medium |
| CVVDP | Python (PyTorch) | 1288 lines, plus display model and tables | medium to large; recommended for the evaluation on the computer only |
| LPIPS, DISTS | PyTorch | neural network | not practical |

- SSIMULACRA 2 on a Ryzen 9 7950X, Rust port: 1920x1080 in 1006 ms plain and 316 ms with SIMD; 3840x2160 in 3615 and 1317 ms. About half when the original is prepared once [20, author of the port]. About 0.44 s per megapixel plain [calc], so a full 50 MP comparison would take about 20 s: search with few tiles is needed.
- Memory: not published. Processing by tiles bounds it: a few dozen float planes of 512x512 are 1 MB each [inf].
- CVVDP and Butteraugli on a CPU: no numbers found. CVVDP's readme says CPU is much slower than GPU.

## 7. Data sets

Checked with a ranged request on 2026-12-31 (4 bytes).

| Data set | URL | Size | Licence | Result |
|---|---|---|---|---|
| CID22 validation, ratings (4292 distorted images, 49 references) | https://cloudinary-marketing-res.cloudinary.com/raw/upload/v1682016903/CID22_validation_set_annotations.zip | 104 KB | CC BY-SA 4.0 | works, opened |
| CID22 validation, images and ratings | https://cloudinary-marketing-res.cloudinary.com/raw/upload/v1682006242/CID22_validation_set.zip | 1.47 GB | CC BY-SA 4.0 | works |
| CID22 validation without distorted images | https://cloudinary-marketing-res.cloudinary.com/raw/upload/v1682006008/CID22_validation_set_without_distorted.zip | 17.7 MB | CC BY-SA 4.0 | works |
| CID22 all images | https://cloudinary-marketing-res.cloudinary.com/raw/upload/v1682032119/CID22.zip | 7.29 GB | CC BY-SA 4.0 | works; ratings are public for the validation part only |
| JPEG AIC-4 example (= AIC-3 study), images | https://aicdb.jpeg.org/JPEG_AIC-4_Sample_Dataset.zip | 1.09 GB | none stated | works |
| same, JND values | https://raw.githubusercontent.com/jpeg-aic/JPEG-AIC-4-datasets/main/JPEG_AIC_reconstructed_jnd_scores.csv | small | none stated | works |
| same, JND and metric scores | https://raw.githubusercontent.com/jpeg-aic/JPEG-AIC-4-datasets/main/JPEG-AIC_metric_scores.csv | small | none stated | works |
| AIC-HDR2025, images | https://github.com/jpeg-aic/AIC-HDR2025/releases/download/v1.0/HDR_study_images.zip | 629 MB | ratings CC BY 4.0, images mostly CC0, one Microsoft | works |
| same, ratings and metrics | https://raw.githubusercontent.com/jpeg-aic/AIC-HDR2025/main/data/metric_scores.csv | 37 KB | CC BY 4.0 | works |
| KADID-10k, mirror | https://huggingface.co/datasets/AaronCIH/IQA_dataset/resolve/main/KADID10K/kadid10k.zip | 3.07 GB | mirror: none. Official page: "freely available to the research community" | works |
| KADID-10k, official | https://datasets.vqa.mmsp-kn.de/archives/kadid10k.zip | about 3.1 GB | as above | not reachable |
| TID2013, official | http://www.ponomarenko.info/tid2013/tid2013.rar | 958 MB | none stated, asks for citation | works |
| TID2013, mirror as zip | https://huggingface.co/datasets/AaronCIH/IQA_dataset/resolve/main/tid2013.zip | 1.22 GB | none stated | works |
| JPEG AIC-3 (EPFL, 2023, 10 sources) | FTP, access data on https://www.epfl.ch/labs/mmspg/downloads/jpeg-aic3-dataset/ | about 1.5 GB | CC0 | page works, FTP not tried |
| KonJND-1k | page http://database.mmsp-kn.de/konjnd-1k-database.html, links to a SharePoint file | about 9.6 GB | "freely available to the research community" | **download returned 401; no mirror found** |

Use them for: CID22 validation (WebP, JPEG, AVIF; 793 of the 4292 distorted images have an opinion score of 85 or more, references 84 to 92, so differences above 85 are mostly noise [calc]) and the AIC-4 example (JND scale). KADID-10k and TID2013 only as a sanity check: few compression distortions, mostly visible, and SSIMULACRA 2 was tuned on both (CVVDP on TID2013).

Data sets without a stated licence: download by script, do not commit or redistribute.

## Sources

1. Mohammadi et al. 2025, *Evaluation of Objective Image Quality Metrics for High-Fidelity Image Compression*. https://arxiv.org/pdf/2509.13150 [P]
2. Jenadeleh et al. 2025, *Subjective Visual Quality Assessment for High-Fidelity Learning-Based Image Compression*. https://arxiv.org/pdf/2504.06301 [P]
3. Sneyers et al. 2023, CID22. https://cloudinary-marketing-res.cloudinary.com/image/upload/v1682076683/CID22.pdf, https://cloudinary.com/labs/cid22 [A]
4. SSIMULACRA 2, readme and source. https://github.com/cloudinary/ssimulacra2 [A]
5. Mantiuk et al. 2024, ColorVideoVDP. https://arxiv.org/pdf/2401.11485, https://github.com/gfxdisp/ColorVideoVDP [A]
6. Mikhailiuk et al. 2021, UPIQ. https://arxiv.org/pdf/2012.10758
7. Butteraugli, readme and header. https://github.com/google/butteraugli, https://github.com/libjxl/libjxl/blob/main/lib/jxl/butteraugli/butteraugli.h [A]
8. DSSIM readme and licence. https://github.com/kornelski/dssim [A]
9. DISTS readme. https://github.com/dingkeyan93/DISTS [A]
10. JPEG AIC-4 example data. https://aicdb.jpeg.org, https://github.com/jpeg-aic/JPEG-AIC-4-datasets [P]
11. Jenadeleh et al. 2025, AIC-HDR2025. https://arxiv.org/pdf/2506.12505, https://github.com/jpeg-aic/AIC-HDR2025 [P]
12. Hammou et al. 2025, *Evaluating quality metrics through the lenses of psychophysical measurements of low-level vision*. https://arxiv.org/pdf/2503.16264
13. Ullah et al. 2023, *Subjective Assessment of Objective Image Quality Metrics Range Guaranteeing Visually Lossless Compression*. https://www.ncbi.nlm.nih.gov/pmc/articles/PMC9918960/ [I]
14. Butteraugli Rust port. https://docs.rs/crate/butteraugli/0.9.2
15. cjxl help text and jpegli header. https://github.com/libjxl/libjxl/blob/main/tools/cjxl_main.cc, https://github.com/google/jpegli/blob/main/lib/jpegli/encode.h [A]
16. Mikhailiuk et al. 2021, *Visually lossless image compression under varying display brightness and viewing distance*. https://www.cl.cam.ac.uk/~rkm38/pdfs/mikhailiuk2021view_cond_dataset.pdf [I]
17. *Subjective and Objective Quality Assessment of Banding Artifacts on Compressed Videos*, 2025. https://arxiv.org/pdf/2508.08700 [I]
18. libaom header and libavif changelog. https://aomedia.googlesource.com/aom/+/refs/heads/main/aom/aomcx.h, https://github.com/AOMediaCodec/libavif/blob/main/CHANGELOG.md
19. Cloudinary blog, *Why JPEG is like a photocopier*. https://cloudinary.com/blog/why_jpeg_is_like_a_photocopier
20. fast-ssim2. https://docs.rs/crate/fast-ssim2/0.8.2/source/README.md
