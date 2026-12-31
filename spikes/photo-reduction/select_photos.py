"""Creates photos.csv from the public data sets and from the files of Wikimedia Commons (select_commons.py).

Only has to be run to change the selection. It is random with a fixed seed.
"""
import csv
import json
import random
import re
import urllib.parse
from pathlib import Path

from commons import fetch

FLORENCE = 'https://lesc.dinfo.unifi.it/'
HDRPLUS = 'https://storage.googleapis.com/'
FIVEK = 'https://data.csail.mit.edu/graphics/fivek/'
rng = random.Random(14)
rows = []


def add(kind, source, url, license, author, page, camera='', title=None, sha1=''):
    prefix = dict(FloreView='F', VISION='V', FiveK='K', Commons='C').get(source, 'H')
    rows.append(dict(id=f"{prefix}{sum(r['id'][0] == prefix for r in rows) + 1:03}", kind=kind, source=source,
                     title=title or url.rsplit('/', 1)[1], camera=camera, license=license, author=author, sha1=sha1, page=page, url=url))


def florence(path, pattern):
    """The files by device. The server is slow, so the list is only downloaded once"""
    cache = Path('work/data', path.rsplit('/', 1)[1])
    if not cache.exists():
        cache.write_bytes(fetch(FLORENCE + path, timeout=600))
    result = {}
    for url in cache.read_text().split():
        match = re.search(pattern, url)
        if match:
            result.setdefault(match.group(1), []).append(url)
    return result


def main():
    about = dict(license='CC BY-SA 4.0', author='LESC, University of Florence')
    # the devices show the same scenes, so different ones are used for each of them
    seen = set()
    for device, urls in sorted(florence('FloreView/FloreView_Dataset.txt', r'/Dataset/D\d+_([^/]+)/Nat/jpeg.*\.jpg$').items()):
        chosen = [u for u in rng.sample(urls, len(urls)) if u.rsplit('_', 1)[1] not in seen][:2]
        seen |= {u.rsplit('_', 1)[1] for u in chosen}
        for url in chosen:
            add('phone', 'FloreView', url, camera=device.replace('_', ' '), page=FLORENCE + 'FloreView/', **about)
    for device, urls in sorted(florence('FloreView/FloreView_Dataset.txt', r'/Dataset/D\d+_([^/]+)/Nat/heic.*\.(?:heic|HEIC)$').items()):
        for url in rng.sample(urls, 3):
            add('phone HEIC', 'FloreView', url, camera=device.replace('_', ' '), page=FLORENCE + 'FloreView/', **about)
    vision = 'VISION/VISION_files.txt'
    for kind, count, pattern in (('older phone', 12, r'/dataset/D\d+_([^/]+)/images/nat/'), ('messenger', 12, r'/dataset/D\d+_([^/]+)/images/natWA/')):
        devices = florence(vision, pattern)
        for device in rng.sample(sorted(devices), count):
            add(kind, 'VISION', rng.choice(devices[device]), camera=device.replace('_', ' '), page=FLORENCE + 'VISION/', **about)

    bursts, token = [], ''
    while token is not None:
        page = json.loads(fetch(f'{HDRPLUS}storage/v1/b/hdrplusdata/o?prefix=20171106/results_20171023/&delimiter=/&maxResults=1000&pageToken={token}'))
        bursts += page['prefixes']
        token = page.get('nextPageToken')
    for burst in rng.sample(bursts, 50):
        add('phone low light', 'HDR+', f'{HDRPLUS}hdrplusdata/{burst}final.jpg', 'CC BY-SA 4.0', 'Google', 'https://hdrplusdata.org', 'Google Nexus or Pixel',
            title=burst.split('/')[2])

    names = sorted(n for n in fetch(FIVEK + 'legal/filesAdobe.txt').decode().split() if n.startswith('a'))
    for name in rng.sample(names, 36):
        add('camera RAW', 'FiveK', f'{FIVEK}img/dng/{name}.dng', 'Adobe research license, not commercial', 'MIT and Adobe', FIVEK)

    # more of them, as few originals can be downloaded from Commons at once
    used = {row['url'] for row in rows}
    for kind, count, folder in (('older phone', 14, 'nat'), ('messenger', 12, 'natFBH'), ('messenger', 8, 'natWA')):
        devices = florence(vision, rf'/dataset/D\d+_([^/]+)/images/{folder}/')
        for device in rng.sample(sorted(devices), count):
            url = rng.choice([u for u in devices[device] if u not in used])
            add(kind, 'VISION', url, camera=device.replace('_', ' '), page=FLORENCE + 'VISION/', **about)
    for burst in rng.sample([b for b in bursts if f'{HDRPLUS}hdrplusdata/{b}final.jpg' not in used], 24):
        add('phone low light', 'HDR+', f'{HDRPLUS}hdrplusdata/{burst}final.jpg', 'CC BY-SA 4.0', 'Google', 'https://hdrplusdata.org', 'Google Nexus or Pixel',
            title=burst.split('/')[2])

    if Path('work/commons.csv').exists():
        for row in csv.DictReader(open('work/commons.csv', newline='')):
            add(row['kind'], 'Commons', row['url'], row['license'], row['author'], row['page'], row['camera'], row['title'], row['sha1'])
    with open('photos.csv', 'w', newline='') as file:
        writer = csv.DictWriter(file, rows[0].keys(), lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)
    print(len(rows), 'photos')


main()
