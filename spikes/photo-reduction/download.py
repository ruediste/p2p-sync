"""Downloads the photos of a list which are not there yet.

usage: download.py <photos.csv> <directory>
"""
import csv, os, sys, time, urllib.request
from concurrent.futures import ThreadPoolExecutor

photos = list(csv.DictReader(open(sys.argv[1])))
os.makedirs(sys.argv[2], exist_ok=True)


def download(photo):
    path = os.path.join(sys.argv[2], photo["name"])
    if os.path.exists(path):
        return
    request = urllib.request.Request(photo["url"], headers={"User-Agent": "photo-reduction-spike/1.0"})
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            data = response.read()
        with open(path + ".part", "wb") as file:
            file.write(data)
        os.rename(path + ".part", path)
    except OSError as e:
        print(photo["name"], photo["url"], e)


wikimedia = [p for p in photos if "wikimedia" in p["url"]]
with ThreadPoolExecutor(4) as executor:
    list(executor.map(download, [p for p in photos if p not in wikimedia]))
for photo in wikimedia:
    download(photo)
    time.sleep(1)
print(len(os.listdir(sys.argv[2])), "of", len(photos))
