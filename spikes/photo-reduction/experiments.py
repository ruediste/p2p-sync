"""Smaller measurements for single questions, using a crop of 1024 x 1024 pixels of some photos. Writes work/experiments/*.json

repeated:   reducing a photo again and again
enlarged:   the scores when both the original and the result are shown with twice the size
noise:      how much space added noise costs, and what the metric says about removing it
zoom:       photos enlarged by the camera, simulated by enlarging a crop
encoder:    size and scores of all encoders at the target
speed:      size and time for the speeds of libaom
screenshot: lossless and lossy formats for work/photos/S*.png (screenshots.py)
"""
import io
import json
import os
import sys
import time
import zlib
from concurrent.futures import ProcessPoolExecutor

import numpy as np
from PIL import Image, ImageFilter

import encoders
import measure
import scaling
import tiles
from download import path_of, photos
from encoders import CODECS, WORK
from measure import TARGET, load, lowest_quality
from metrics import butteraugli_map, cvvdp, norm3, ssimulacra2

COUNT = 15
SPEEDS = (3, 4, 5, 6, 7, 8, 9)


def worst(a, b):
    return min(ssimulacra2(tiles.cut(a, t), tiles.cut(b, t)) for t in tiles.all_tiles(a))


def at_target(codec, reference, target=TARGET, encode=None, restore=lambda image: image, source=None):
    """The result with the lowest quality reaching the target, and the size interpolated for exactly the target"""
    source = reference if source is None else source
    tried = {}

    def score(quality):
        data = encode(source, quality) if encode else encoders.encode(codec, source, quality)
        image = restore(encoders.decode(data))
        tried[quality] = (worst(reference, image), len(data), image)
        return tried[quality][0] + TARGET - target
    quality = lowest_quality(codec, score)
    value, size, image = tried[quality]
    exact = size
    if quality - 1 in tried and tried[quality - 1][0] < target <= value:
        low, low_size, _ = tried[quality - 1]
        exact = float(np.exp(np.interp(target, (low, value), np.log((low_size, size)))))
    return dict(quality=quality, score=round(value, 2), bytes=size, exact=round(exact)), image


def others(a, b):
    a, b = tiles.cut(a, (256, 256)), tiles.cut(b, (256, 256))
    return dict(ssimulacra2=round(ssimulacra2(a, b), 2), cvvdp=round(cvvdp(a, b), 4), butteraugli3=round(norm3(butteraugli_map(a, b)), 3))


def repeated(crop):
    result = {}
    for codec in ('jpeg420', 'jpegli420', 'mozjpeg420', 'avif420'):
        generations, current = [], crop
        for _ in range(4):
            step, image = at_target(codec, current)
            generations.append(step | dict(original=round(worst(crop, image), 2)) | {'others': others(crop, image)})
            current = image
        result[codec] = generations
    return result


def enlarged(crop):
    result = {}
    double = lambda image: scaling.enlarge(tiles.cut(image, (256, 256)), 1024, 1024, 'bicubic')
    for codec in ('jpegli420', 'mozjpeg420', 'avif420'):
        for target in (85, 90):
            _, image = at_target(codec, crop, target)
            result[f'{codec} {target}'] = dict(normal=others(crop, image), enlarged=others(double(crop), double(image)),
                                               cvvdp=round(cvvdp(double(crop), double(image)), 4))
    return result


def noise(crop):
    result = {}
    rng = np.random.default_rng(1)
    pattern = rng.standard_normal(crop.shape)
    for sigma in (0, 2, 4, 8):
        noisy = np.clip(np.round(crop + pattern * sigma), 0, 255).astype(np.uint8)
        result[f'added {sigma}'] = {codec: at_target(codec, noisy)[0]['exact'] for codec in ('mozjpeg420', 'avif420')}
    for radius in (.4, .6, 1):
        blurred = np.asarray(Image.fromarray(crop).filter(ImageFilter.GaussianBlur(radius)))
        result[f'removed {radius}'] = worst(crop, blurred)
    result['activity'] = tiles.activity(crop)
    return result


def zoom(crop):
    result = {}
    zoomed = scaling.enlarge(crop[256:768, 256:768], 1024, 1024, 'bicubic')
    for name, image in (('normal', crop), ('zoomed', zoomed)):
        for factor in (1, .71, .5):
            reduced = image if factor == 1 else scaling.reduce(image, factor)
            restore = lambda x: scaling.enlarge(x, 1024, 1024)
            entry = dict(limit=round(worst(image, restore(reduced)), 2))
            for codec in ('mozjpeg420', 'avif420'):
                step, _ = at_target(codec, image, source=reduced, restore=restore)
                entry[codec] = step if step['score'] >= TARGET else None
            result[f'{name} {factor}'] = entry
    return result


def speed(crop):
    result = {}
    for value in SPEEDS:
        encode = encoders._avif(0, value)
        step, _ = at_target('avif420', crop, encode=encode)
        start = time.process_time()
        encode(crop, step['quality'])
        result[value] = step | dict(seconds=round(time.process_time() - start, 3))
    return result


def encoder(crop):
    """The scores of the other metrics, for different encoders at the same score"""
    result = {}
    for codec in ('jpeg420', 'jpeg444', 'jpegli420', 'jpegli444', 'mozjpeg420', 'mozjpeg444', 'webp', 'avif420', 'avif444'):
        step, image = at_target(codec, crop)
        result[codec] = step | {'others': others(crop, image)}
    return result


def screenshot(path):
    rgb = np.asarray(Image.open(path).convert('RGB'))
    result = dict(png=path.stat().st_size)
    for name, options in (('webp lossless', dict(format='WEBP', lossless=True, quality=80, method=4)),):
        out = io.BytesIO()
        Image.fromarray(rgb).save(out, **options)
        result[name] = len(out.getvalue())
    for codec in ('jpegli420', 'jpegli444', 'webp', 'avif420', 'avif444'):
        result[codec] = at_target(codec, rgb)[0]
    return result


EXPERIMENTS = (repeated, enlarged, noise, zoom, speed, encoder)


def run(photo):
    path = WORK / measure.EXPERIMENTS / f"{photo['id']}.json"
    result = json.loads(path.read_text()) if path.exists() else {}
    if 'screenshot' in result or all(f.__name__ in result for f in EXPERIMENTS):
        return photo['id']
    try:
        if photo['id'][0] == 'S':
            result = dict(screenshot=screenshot(path_of(photo)))
        else:
            rgb = load(photo)
            rng = np.random.default_rng(zlib.crc32(photo['id'].encode()))
            y, x = (int(rng.integers(0, length - 1024 + 1)) for length in rgb.shape[:2])
            crop = np.ascontiguousarray(rgb[y:y + 1024, x:x + 1024])
            del rgb
            for experiment in EXPERIMENTS:
                if experiment.__name__ not in result:
                    result[experiment.__name__] = experiment(crop)
                    path.write_text(json.dumps(result))
        path.write_text(json.dumps(result))
        return photo['id']
    except Exception as e:
        return f"FAILED {photo['id']} {type(e).__name__}: {e}"


def main():
    (WORK / measure.EXPERIMENTS).mkdir(exist_ok=True)
    available = [p for p in photos() if p['id'][0] in 'FHK' and path_of(p).exists()]
    available.sort(key=lambda p: zlib.crc32(('experiment' + p['id']).encode()))
    # equal numbers of each source
    chosen = [p for i in range(COUNT) for source in 'FHK' for p in [q for q in available if q['id'][0] == source][i:i + 1]][:COUNT]
    chosen += [dict(id=p.stem, url=p.name) for p in sorted((WORK / 'photos').glob('S*.png'))]
    with ProcessPoolExecutor(int(sys.argv[1]) if len(sys.argv) > 1 else measure.processes()) as pool:
        for message in pool.map(run, chosen):
            print(message, flush=True)


if __name__ == '__main__':
    main()
