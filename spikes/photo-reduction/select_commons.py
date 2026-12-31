"""Creates work/commons.csv, which is used by select_photos.py: files of Wikimedia Commons with a free license, chosen by camera and by motif.

Only has to be run to change the selection. The selection is random with a fixed seed, but Commons changes,
so photos.csv is the reference. Files of phones which were edited (according to EXIF) are avoided. Those of good cameras are usually
converted from RAW, so they are accepted.
"""
import csv
import random
import re
import sys
import time

from commons import query

# kind, number of photos, search expression.
CATEGORIES = [
    ('phone', 5, 'Taken with Samsung Galaxy S23 Ultra'),
    ('phone', 5, 'Taken with Samsung Galaxy S20 FE 5G'),
    ('phone', 5, 'search:"Taken with Samsung Galaxy A52" filemime:jpeg fileres:>2900'),
    ('phone', 5, 'Taken with Google Pixel 8 Pro'),
    ('phone', 5, 'Taken with Google Pixel 6a'),
    ('phone', 5, 'Taken with iPhone 15 Pro'),
    ('phone', 5, 'Taken with iPhone 13'),
    ('phone', 5, 'Taken with iPhone SE (2nd generation)'),
    ('phone', 5, 'Taken with Xiaomi 14 Ultra'),
    ('phone', 5, 'Taken with Xiaomi 12'),
    ('phone', 5, 'Taken with Xiaomi Redmi Note 5'),
    ('phone', 5, 'Taken with Huawei P30 Lite'),
    ('phone', 5, 'Taken with Huawei P30 Pro'),
    ('phone', 5, 'Taken with Fairphone 4'),
    ('phone', 5, 'Taken with OnePlus 6'),
    ('phone 48+ MP', 12, 'search:incategory:"Taken with Samsung Galaxy S23 Ultra" fileres:>6900'),
    ('phone 48+ MP', 8, 'search:incategory:"Taken with iPhone 15 Pro" fileres:>6000'),
    ('phone 48+ MP', 6, 'search:incategory:"Taken with Google Pixel 8 Pro" fileres:>6000'),
    ('camera', 8, 'Taken with Nikon D850'),
    ('camera', 8, 'Taken with Sony ILCE-7RM4'),
    ('camera', 8, 'Taken with Canon EOS R5'),
    ('camera', 8, 'Taken with Fujifilm X-T4'),
    ('face', 12, 'search:deepcat:"Portrait photographs of smiling people" filemime:jpeg fileres:>2400'),
    ('face', 8, 'search:portrait smiling face filemime:jpeg fileres:>2400'),
    ('sky', 10, 'search:deepcat:"Blue sky" filemime:jpeg fileres:>2900'),
    ('leaves', 10, 'search:deepcat:"Meadows in Switzerland" filemime:jpeg fileres:>2900'),
    ('building', 10, 'search:deepcat:"Facades in Germany" filemime:jpeg fileres:>2900'),
    ('text', 8, 'search:deepcat:"Information boards in Germany" filemime:jpeg fileres:>2900'),
    ('night', 14, 'search:deepcat:"Night photographs" filemime:jpeg fileres:>2900'),
    ('noise', 10, 'Images with noise'),
    ('motion blur', 10, 'Motion blur'),
    ('small', 14, 'search:whatsapp filemime:jpeg fileres:<1700'),
    ('screenshot', 12, 'search:incategory:"Screenshots of free software" filemime:png fileres:>1000'),
    ('screenshot', 6, 'search:intitle:screenshot android filemime:png'),
    ('transparent', 10, 'search:deepcat:"Transparent background" filemime:png fileres:>900'),
]
LICENSE = re.compile(r'^(cc0|cc[- ]by(-sa)?[- ]|cc-by|public domain|pd)', re.I)
MAX_BYTES = 45_000_000


def candidates(source):
    info = dict(prop='imageinfo', iiprop='url|size|mime|sha1|extmetadata|metadata',
                iiextmetadatafilter='LicenseShortName|LicenseUrl|Artist')
    if source.startswith('search:'):
        result = query(generator='search', gsrsearch=source[7:], gsrnamespace=6, gsrlimit=50, gsrsort='random', **info)
    else:
        result = query(generator='categorymembers', gcmtitle='Category:' + source, gcmtype='file', gcmlimit=50, **info)
    return sorted(result.get('query', {}).get('pages', []), key=lambda page: page['title'])


def main():
    rng = random.Random(14)
    seen, rows = set(), []
    for kind, count, source in CATEGORIES:
        try:
            pages = candidates(source)
        except Exception as e:  # a category can be renamed
            print('FAILED', source, e, file=sys.stderr)
            continue
        rng.shuffle(pages)
        chosen, authors = 0, {}
        for page in pages:
            image = (page.get('imageinfo') or [{}])[0]
            extra = image.get('extmetadata', {})
            license_name = extra.get('LicenseShortName', {}).get('value', '')
            author = re.sub(r'\s+', ' ', re.sub(r'<[^>]*>', '', extra.get('Artist', {}).get('value', ''))).strip()[:80]
            exif = {entry['name']: entry['value'] for entry in image.get('metadata') or [] if 'name' in entry}
            software = str(exif.get('Software', ''))
            if (chosen == count or image.get('sha1') in seen or image.get('size', MAX_BYTES) >= MAX_BYTES
                    or image.get('mime') not in ('image/jpeg', 'image/png') or not LICENSE.match(license_name)
                    or authors.get(author, 0) >= max(2, count // 3)):
                continue
            if kind.startswith('phone') and re.search('photoshop|gimp|lightroom|snapseed|capture one|luminar', software, re.I):
                continue
            seen.add(image['sha1'])
            authors[author] = authors.get(author, 0) + 1
            chosen += 1
            rows.append(dict(id=f'{len(rows) + 1:03}', kind=kind, title=page['title'][5:], width=image['width'], height=image['height'],
                             bytes=image['size'], camera=f"{exif.get('Make', '')} {exif.get('Model', '')}".strip()[:60],
                             license=license_name, author=author, sha1=image['sha1'], page=image['descriptionurl'], url=image['url'].split('?')[0]))
        print(f'{kind}: {chosen} of {count} from {len(pages)}: {source}', flush=True)
        time.sleep(1)
    with open('work/commons.csv', 'w', newline='') as file:
        writer = csv.DictWriter(file, rows[0].keys(), lineterminator='\n')
        writer.writeheader()
        writer.writerows(rows)
    print(len(rows), 'photos', sum(row['bytes'] for row in rows) / 1e6, 'MB')


main()
