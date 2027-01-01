"""Calculates sizes and scores for all photos.

usage: measure.py grid | search [id...]

grid:   encodes a crop of 1024 x 1024 pixels of 60 photos with a grid of formats, qualities and resolutions
search: searches the parameters for the whole photo, as the application would do it: 16 tiles are used for the
        search, and all tiles to verify the result

The result of each photo is a file in work/grid or work/search. Existing ones are not calculated again,
only formats added to SEARCH_CODECS.
"""
import io
import json
import os
import sys
import time
import zlib
from multiprocessing import get_context

import numpy as np
from PIL import Image, ImageCms
from pillow_heif import register_heif_opener

import encoders
import scaling
import tiles
from download import path_of, selected
from encoders import CODECS, WORK
from metrics import butteraugli_map, cvvdp, norm3, ssimulacra2

register_heif_opener()
QUALITIES = {'webp': (60, 75, 84, 90, 95, 99), 'avif420': (50, 62, 72, 80, 88, 95), 'avif444': (50, 62, 72, 80, 88, 95)}
JPEG_QUALITIES = (60, 75, 84, 90, 94, 96, 98)
FACTORS = (.84, .71, .59, .5)
SCALED_CODECS = ('mozjpeg420', 'webp', 'avif420')
CROP = 1024
TARGET = float(os.environ.get('TARGET') or 85)
TARGET = int(TARGET) if TARGET.is_integer() else TARGET  # 90 instead of 90.0 in names of directories
# the results for another target are kept apart
# those for 90 were measured first, so their directories have no number
SEARCH, EXPERIMENTS = ('search', 'experiments') if TARGET == 90 else (f'search-{TARGET}', f'experiments-{TARGET}')
SEARCH_CODECS = ('jpeg420', 'jpegli420', 'jpegli444', 'mozjpeg420', 'mozjpeg444', 'webp', 'avif420')
RELAXED_CODECS = ('mozjpeg420', 'avif420')
# the qualities to start with, which suit 90
START = dict(jpeg420=95, jpeg444=93, jpegli420=95, jpegli444=93, mozjpeg420=95, mozjpeg444=93, webp=97, avif420=90, avif444=89)
LARGE = 60e6
GRID_PHOTOS = 60


def load(photo):
    """The pixels as sRGB, not rotated. Returns None for transparent photos"""
    path = path_of(photo)
    if path.suffix == '.dng':
        import rawpy
        with rawpy.imread(str(path)) as raw:
            return raw.postprocess(use_camera_wb=True, user_flip=0)
    image = Image.open(path)
    if 'A' in image.getbands() or 'transparency' in image.info:
        if np.asarray(image.convert('RGBA'))[:, :, 3].min() < 255:
            return None
    profile = image.info.get('icc_profile')
    image = image.convert('RGB')
    if profile and b'sRGB' not in profile:
        try:
            image = ImageCms.profileToProfile(image, ImageCms.ImageCmsProfile(io.BytesIO(profile)), ImageCms.createProfile('sRGB'))
        except ImageCms.PyCMSError:
            pass
    return np.asarray(image)


def scores(original, result, positions):
    return [round(ssimulacra2(tiles.cut(original, t), tiles.cut(result, t)), 3) for t in positions]


def grid(photo):
    rgb = load(photo)
    if rgb is None:
        return dict(transparent=True)
    size = CROP if min(rgb.shape[:2]) >= CROP else tiles.SIZE
    if min(rgb.shape[:2]) < size:
        return dict(small=True)
    rng = np.random.default_rng(zlib.crc32(photo['id'].encode()))
    y, x = (int(rng.integers(0, (length - size) // 16 + 1)) * 16 for length in rgb.shape[:2])
    crop = np.ascontiguousarray(rgb[y:y + size, x:x + size])
    del rgb
    positions = tiles.all_tiles(crop)
    results = []
    for factor in (1,) + FACTORS:
        reduced = crop if factor == 1 else scaling.reduce(crop, factor)
        if factor != 1:
            for filter in ('bilinear', 'bicubic', 'lanczos'):
                enlarged = scaling.enlarge(reduced, size, size, filter)
                results.append(dict(codec='none', factor=factor, filter=filter, tiles=scores(crop, enlarged, positions)))
        for codec in CODECS if factor == 1 else SCALED_CODECS:
            for quality in QUALITIES.get(codec, JPEG_QUALITIES)[0 if factor == 1 else 1:]:
                data = encoders.encode(codec, reduced, quality)
                decoded = scaling.enlarge(encoders.decode(data), size, size)
                row = dict(codec=codec, factor=factor, quality=quality, bytes=len(data), tiles=scores(crop, decoded, positions))
                if factor == 1:
                    diff = butteraugli_map(crop, decoded)
                    row['butteraugli3'] = [round(norm3(tiles.cut(diff, t)), 3) for t in positions]
                results.append(row)
    return dict(crop=[x, y, size], results=results)


def lowest_quality(codec, worst_score):
    """The lowest quality reaching the target. Interpolates between the scores, which requires about half of the
    steps of a binary search"""
    low, high = CODECS[codec][1:]
    low_score = high_score = None  # low is known to miss the target and high to reach it, if the score is known
    quality = START[codec]
    while True:
        score = worst_score(quality)
        if score >= TARGET:
            high, high_score = quality, score
        else:
            low, low_score = quality, score
        if high_score is None and low == high or low_score is None and high == low:
            return high
        if low_score is not None and high_score is not None:
            if high - low <= 1:
                return high
            quality = low + round((TARGET - low_score) / (high_score - low_score) * (high - low))
            quality = min(max(quality, low + 1), high - 1)
        elif low_score is None:
            quality = max(low, min(high - 1, high - round((high_score - TARGET) / 1.2)))
        else:
            quality = min(high, max(low + 1, low + round((TARGET - low_score) / 1.2)))


def missing(photo):
    """The formats which are not in the result yet"""
    path = WORK / SEARCH / f"{photo['id']}.json"
    if not path.exists():
        return list(SEARCH_CODECS)
    codecs = json.loads(path.read_text()).get('codecs')
    return [c for c in SEARCH_CODECS if codecs is not None and c not in codecs]


def search(photo):
    rgb = load(photo)
    if rgb is None:
        return dict(transparent=True)
    if min(rgb.shape[:2]) < 64:
        return dict(small=True)
    rgb = np.ascontiguousarray(rgb)
    positions = tiles.all_tiles(rgb)
    selected = tiles.select(rgb, positions)
    montage, places = tiles.montage(rgb, selected)
    original_size = path_of(photo).stat().st_size
    result = dict(bytes=original_size, width=rgb.shape[1], height=rgb.shape[0], tile_count=len(positions),
                  activity=[round(tiles.activity(tiles.cut(rgb, t)), 2) for t in positions], codecs={})
    path = WORK / SEARCH / f"{photo['id']}.json"
    if path.exists():
        result['codecs'] = json.loads(path.read_text())['codecs']
    for codec in missing(photo):
        if codec == 'avif420' and (rgb.shape[0] % 2 or rgb.shape[1] % 2):
            continue  # not possible for a grid
        times = dict(search=0., verify=0.)

        def worst(quality):
            decoded = encoders.decode(encoders.encode(codec, montage, quality))
            return min(ssimulacra2(montage[place], decoded[place]) for place in places)

        start = time.process_time()
        quality = searched = lowest_quality(codec, worst)
        times['search'] = time.process_time() - start
        steps = []
        start = time.process_time()
        while True:
            data = encoders.encode(codec, rgb, quality)
            decoded = encoders.decode(data)
            values = scores(rgb, decoded, positions)
            steps.append(dict(quality=quality, bytes=len(data), tiles=values))
            if min(values) >= TARGET or quality >= CODECS[codec][2]:
                break
            quality += 1 if min(values) > TARGET - 1.5 else 2
            quality = min(quality, CODECS[codec][2])
        times['verify'] = time.process_time() - start
        relaxed = None
        if codec in RELAXED_CODECS and len(positions) >= 10:
            # what would be saved if a tenth of the tiles was allowed to miss the target
            low = max(CODECS[codec][1], quality - max(1, round((np.percentile(values, 10) - TARGET) / .7)))
            relaxed_data = encoders.encode(codec, rgb, low)
            relaxed = dict(quality=low, bytes=len(relaxed_data), tiles=scores(rgb, encoders.decode(relaxed_data), positions))
        # the other metrics, for the worst tiles and some others
        order = np.argsort(values)
        checked = sorted({int(i) for i in list(order[:2]) + list(order[len(order) // 2:][:1])})
        others = []
        for i in checked:
            a, b = tiles.cut(rgb, positions[i]), tiles.cut(decoded, positions[i])
            diff = butteraugli_map(a, b)
            others.append(dict(tile=i, ssimulacra2=values[i], butteraugli3=round(norm3(diff), 3), butteraugli_max=round(float(diff.max()), 3),
                               cvvdp=round(cvvdp(a, b), 4)))
        result['codecs'][codec] = dict(searched=searched, reached=min(values) >= TARGET, steps=steps, relaxed=relaxed, others=others, times=times)
    return result


def run(arguments):
    action, photo = arguments
    path = WORK / (SEARCH if action == 'search' else action) / f"{photo['id']}.json"
    try:
        path.parent.mkdir(exist_ok=True)
        result = globals()[action](photo)
        path.with_suffix('.tmp').write_text(json.dumps(result))
        path.with_suffix('.tmp').rename(path)
        return photo['id']
    except Exception as e:
        return f"FAILED {photo['id']} {type(e).__name__}: {e}"


def processes(memory=1.3e9):
    """One per core or as many as PROCESSES, if there is enough memory in bytes for each of them"""
    available = os.sysconf('SC_AVPHYS_PAGES') * os.sysconf('SC_PAGE_SIZE')
    with open('/proc/meminfo') as file:
        available = next((int(line.split()[1]) * 1024 for line in file if line.startswith('MemAvailable')), available)
    return max(1, min(int(os.environ.get('PROCESSES') or os.cpu_count()), int(available / memory)))


def main():
    action, ids = sys.argv[1], sys.argv[2:]
    work = [p for p in selected() if (not ids or p['id'] in ids) and path_of(p).exists()
            and (missing(p) if action == 'search' else not (WORK / action / f"{p['id']}.json").exists())]
    work.sort(key=lambda p: zlib.crc32(p['id'].encode()))
    if action == 'grid' and not ids:
        # enough for the averages, and the search uses all photos
        work = work[:max(0, GRID_PHOTOS - len(list((WORK / 'grid').glob('*.json'))))]
    size = lambda p: 12e6 if path_of(p).suffix == '.dng' else np.prod(Image.open(path_of(p)).size)
    # few large photos at the same time, because of the memory
    for group, count in ((lambda p: size(p) < LARGE, processes()), (lambda p: size(p) >= LARGE, min(2, processes(4e9)))):
        part = [p for p in work if group(p)]
        # new processes from time to time, to release memory. ProcessPoolExecutor can hang when replacing them
        with get_context('spawn').Pool(count, maxtasksperchild=4) as pool:
            for i, message in enumerate(pool.imap(run, [(action, p) for p in part])):
                print(f'{i + 1}/{len(part)}', message, flush=True)


if __name__ == '__main__':
    main()
