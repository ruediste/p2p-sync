# Reducing the Size of Photos

Prototype for [ruediste/p2p-sync#14](https://github.com/ruediste/p2p-sync/issues/14): which format, metric and parameters make photos smaller without a visible loss. Work in progress.

| File | Purpose |
| --- | --- |
| `photos.csv`, `commons.csv` | the test photos, with their source and license. They are not part of the repository |
| `select_photos.py` | creates these lists. Only needed to change the selection |
| `download.py` | downloads the photos |
| `calibrate.py` | compares the scores of the metrics with published ratings by people |
| `grid.py` | compresses the center of each photo in all formats and qualities, and calculates the scores |
| `evaluate.py` | creates the tables from these results |

The metric is `PhotoSimilarity` in `core`.

## Requirements

- Python with `numpy`, `scipy` and `pillow`, and a JDK
- `cjpeg`, `jpegtran`, `cwebp` and `avifenc` (Ubuntu: `libjpeg-turbo-progs`, `webp`, `libavif-bin`)
- `ssimulacra2`, `butteraugli_main` and `cjpegli`, built from [libjxl](https://github.com/libjxl/libjxl) 0.11.1 with `-DJPEGXL_ENABLE_DEVTOOLS=ON -DJPEGXL_ENABLE_JPEGLI=ON`
- the validation set of [CID22](https://cloudinary.com/labs/cid22), for `calibrate.py`

The arguments are described at the start of each script.
