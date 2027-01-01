"""Compares the metrics with the ratings of CID22: how well do they agree, and which score separates visible from
not visible differences? CVVDP is slow, so it is only calculated for the formats of interest in high quality.

usage: check_metrics.py download | scores | evaluate | jnd

jnd uses the example data of JPEG AIC-4: how visible a difference is, in units of the just noticeable difference (JND).
With 1 JND, about 75% of the people choose the better image, with 0 JND the result is random (50%).
"""
import csv
import os
import sys
from concurrent.futures import ProcessPoolExecutor

import numpy as np

from encoders import WORK
from measure import processes

CID22 = WORK / 'data' / 'cid22' / 'CID22_validation_set'
AIC4 = WORK / 'data' / 'aic4' / 'JPEG_AIC-4_Sample_Dataset'
SCORES = WORK / 'cid22-scores.csv'
MIN_RATING_CVVDP = 60


def format_of(row):
    return {'JPEG': 'JPEG', 'WebP': 'WebP'}.get(row['encoder'], 'AVIF' if row['encoder'].startswith('AVIF_aom') else 'other')


def score(rows):
    from PIL import Image
    from metrics import butteraugli_map, cvvdp, norm3, ssimulacra2
    original = np.asarray(Image.open(CID22 / rows[0]['reference_img']).convert('RGB'))
    result = []
    for row in rows:
        image = np.asarray(Image.open(CID22 / row['distorted_img']).convert('RGB'))
        diff = butteraugli_map(original, image)
        wanted = format_of(row) != 'other' and float(row['MCOS']) >= MIN_RATING_CVVDP
        result.append(dict(reference=row['reference_img'], file=row['distorted_img'], format=format_of(row), encoder=row['encoder'],
                           rating=float(row['MCOS']), ssimulacra2=ssimulacra2(original, image),
                           ssimulacra2_reference=ssimulacra2(original, image, reference=True), butteraugli3=norm3(diff),
                           butteraugli_max=float(diff.max()), cvvdp=cvvdp(original, image) if wanted else ''))
    return result


def scores():
    groups = {}
    for row in csv.DictReader(open(CID22 / 'CID22_validation_set.csv')):
        if row['encoder'] != 'Reference':
            groups.setdefault(row['reference_img'], []).append(row)
    with ProcessPoolExecutor(processes()) as pool, open(SCORES, 'w', newline='') as file:
        writer = None
        for result in pool.map(score, groups.values()):
            writer = writer or csv.DictWriter(file, result[0].keys())
            if not file.tell():
                writer.writeheader()
            writer.writerows(result)




def evaluate():
    from scipy.stats import spearmanr
    rows = list(csv.DictReader(open(SCORES)))
    metrics = dict(ssimulacra2=1, cvvdp=1, butteraugli3=-1, butteraugli_max=-1)
    print('Rank correlation with the ratings of CID22 (JPEG, WebP, AVIF of libaom)')
    for low in (0, 60, 70, 75):
        part = [r for r in rows if r['format'] != 'other' and float(r['rating']) >= low]
        line = [f'rating >= {low:2}, {len(part):4} images']
        for name, sign in metrics.items():
            valid = [r for r in part if r[name]]
            line.append(f'{name} {sign * spearmanr([float(r[name]) for r in valid], [float(r["rating"]) for r in valid])[0]:.3f}'
                        if len(valid) == len(part) else f'{name} -')
        print('  ' + ', '.join(line))
    print('Rating of the images with a score near the value, per format: number, median, 5th percentile')
    for name, values in dict(ssimulacra2=(70, 75, 80, 85, 90), cvvdp=(9.6, 9.7, 9.8, 9.85, 9.9, 9.95), butteraugli3=(2, 1.5, 1.2, 1, .8, .6)).items():
        for value in values:
            width = dict(ssimulacra2=2.5, cvvdp=.03, butteraugli3=value * .12)[name]
            line = [f'{name} {value}']
            for format in ('JPEG', 'WebP', 'AVIF'):
                near = [float(r['rating']) for r in rows if r['format'] == format and r[name] and abs(float(r[name]) - value) <= width]
                line.append(f'{format} {len(near):3} {np.median(near):.1f} {np.percentile(near, 5):.1f}' if len(near) > 5 else f'{format} {len(near):3} -')
            print('  ' + ' | '.join(line))


def jnd_row(row):
    from PIL import Image
    from metrics import butteraugli_map, norm3, ssimulacra2
    directory = AIC4 / 'PTC_images' / f"{int(row['img_num']):05}"
    original, image = (np.asarray(Image.open(directory / name).convert('RGB'))
                       for name in (f"PTC_{int(row['img_num']):05}_0ref_00.png", row['img_distorted']))
    diff = butteraugli_map(original, image)
    return dict(image=row['img_num'], format=row['img_distorted'].split('_')[2], jnd=float(row['distortion']), ssimulacra2=ssimulacra2(original, image),
                ssimulacra2_reference=ssimulacra2(original, image, reference=True), butteraugli3=norm3(diff),
                butteraugli_max=float(diff.max()), cvvdp=float(row['CVVDP']))


def jnd():
    from scipy.stats import spearmanr
    with ProcessPoolExecutor(processes()) as pool:
        rows = list(pool.map(jnd_row, csv.DictReader(open(WORK / 'data/JPEG-AIC_metric_scores.csv'))))
    with open(WORK / 'aic4-scores.csv', 'w', newline='') as file:
        writer = csv.DictWriter(file, rows[0].keys())
        writer.writeheader()
        writer.writerows(rows)
    metrics = dict(ssimulacra2=1, ssimulacra2_reference=1, cvvdp=1, butteraugli3=-1, butteraugli_max=-1)
    formats = ('JPEG-1', 'AVIF')
    print('Rank correlation with the JND, JPEG and AVIF:')
    for limit in (9, 1):
        part = [r for r in rows if r['format'] in formats and r['jnd'] <= limit]
        print(f'  up to {limit} JND, {len(part)} images:', ', '.join(f"{m} {-sign * spearmanr([r[m] for r in part], [r['jnd'] for r in part])[0]:.3f}"
                                                                 for m, sign in metrics.items()))
    print('JND of the accepted images for a target: number, mean, worst')
    for metric, values in dict(ssimulacra2=(75, 80, 82, 85, 87, 90), ssimulacra2_reference=(80, 85, 90), cvvdp=(9.6, 9.7, 9.8, 9.85, 9.9),
                               butteraugli3=(1.6, 1.4, 1.2, 1.0, .8, .6)).items():
        for value in values:
            line = [f'{metric} {value}']
            for format in formats:
                accepted = [r['jnd'] for r in rows if r['format'] == format and (r[metric] - value) * metrics[metric] >= 0]
                line.append(f'{format} {len(accepted):2} {np.mean(accepted):.2f} {max(accepted):.2f}' if accepted else f'{format} -')
            print('  ' + ' | '.join(line))


def download():
    """CID22 (CC BY-SA 4.0) and the example data of JPEG AIC-4 (no license stated)"""
    import subprocess
    data = WORK / 'data'
    data.mkdir(parents=True, exist_ok=True)
    for url, name, directory in (
            ('https://cloudinary-marketing-res.cloudinary.com/raw/upload/v1682006242/CID22_validation_set.zip', 'cid22.zip', 'cid22'),
            ('https://aicdb.jpeg.org/JPEG_AIC-4_Sample_Dataset.zip', 'aic4.zip', 'aic4'),
            ('https://raw.githubusercontent.com/jpeg-aic/JPEG-AIC-4-datasets/main/JPEG-AIC_metric_scores.csv', 'JPEG-AIC_metric_scores.csv', None)):
        if (data / (directory or name)).exists():
            continue
        subprocess.run(['curl', '-sfL', '--retry', '3', '-o', data / name, url], check=True)
        if directory:
            subprocess.run(['unzip', '-q', data / name, '-d', data / directory], check=True)
            (data / name).unlink()


if __name__ == '__main__':
    dict(download=download, scores=scores, evaluate=evaluate, jnd=jnd)[sys.argv[1]]()
