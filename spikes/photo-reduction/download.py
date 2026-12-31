"""Downloads the photos listed in photos.csv to work/photos. Existing ones are kept.

usage: [PHOTOS=number] [COMMONS=1] download.py [source or id...]

One file at a time per source, or few for slow servers. Wikimedia Commons limits the number of original files. If
it refuses them, the script waits as long as it is told to. Not all photos are needed for the measurements.
"""
import csv
import hashlib
import os
import sys
import time
import zlib
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from commons import fetch

HERE = Path(__file__).resolve().parent
DIRECTORY = HERE / 'work' / 'photos'
CONNECTIONS = {'FloreView': 2, 'VISION': 1, 'HDR+': 2, 'FiveK': 2}


def photos():
    with open(HERE / 'photos.csv', newline='') as file:
        return list(csv.DictReader(file))


def selected():
    """The photos to measure, in a random order which is always the same. The environment variable PHOTOS limits the
    number, and COMMONS=1 adds those of Wikimedia Commons"""
    chosen = [p for p in photos() if p['source'] != 'Commons' or os.environ.get('COMMONS')]
    chosen.sort(key=lambda p: zlib.crc32(p['id'].encode()))
    return chosen[:int(os.environ.get('PHOTOS') or len(chosen))]


def path_of(photo):
    return DIRECTORY / (photo['id'] + Path(photo['url']).suffix.lower())


def download(photo):
    path = path_of(photo)
    if path.exists():
        return True
    try:
        data = fetch(photo['url'], timeout=600)
    except Exception as e:
        print('FAILED', photo['id'], photo['url'], e, flush=True)
        return False
    if photo['sha1'] and hashlib.sha1(data).hexdigest() != photo['sha1']:
        print('CHANGED since the list was made:', photo['id'], photo['title'], flush=True)
    path.with_suffix('.part').write_bytes(data)
    path.with_suffix('.part').rename(path)
    if photo['source'] == 'Commons':
        time.sleep(2)
    return True


def download_source(source):
    chosen = [p for p in selected() if source == p['source']] or [p for p in photos() if source == p['id']]
    with ThreadPoolExecutor(CONNECTIONS.get(source, 1)) as pool:
        results = list(pool.map(download, chosen))
    print(source, sum(results), 'of', len(results), flush=True)


if __name__ == '__main__':
    DIRECTORY.mkdir(parents=True, exist_ok=True)
    sources = sys.argv[1:] or sorted({p['source'] for p in selected()})
    with ThreadPoolExecutor(len(sources)) as pool:
        list(pool.map(download_source, sources))
