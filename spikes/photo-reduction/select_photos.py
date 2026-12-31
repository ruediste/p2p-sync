"""Creates the list of test photos. Only needed to change the selection.

usage: select_photos.py <photos.csv> <commons.csv>

The photos of Wikimedia Commons are written to a separate list, as it takes a while to find them without
exceeding the number of requests allowed.
"""
import csv, html, json, random, re, sys, time, urllib.error, urllib.parse, urllib.request

LESC = "https://lesc.dinfo.unifi.it/"
HDR = "https://storage.googleapis.com/"
COMMONS = "https://commons.wikimedia.org/wiki/"
SHARE_ALIKE = "CC BY-SA 4.0"
PHONES = ("D07", "D14", "D16", "D17", "D19", "D21", "D25", "D26", "D27", "D30", "D32", "D34", "D35", "D36", "D37",
          "D40", "D41", "D43", "D44", "D46")
# kind, category on Commons, number of photos
CATEGORIES = [
    ("camera", "Taken with Sony ILCE-7RM4", 6), ("camera", "Taken with Nikon Z 7", 6),
    ("camera", "Taken with Canon EOS R5", 6), ("camera", "Taken with Fujifilm X-T4", 6),
    ("phone, high resolution", "Taken with Samsung Galaxy S23 Ultra", 5),
    ("phone, high resolution", "Taken with Google Pixel 7 Pro", 5),
    ("phone, high resolution", "Taken with iPhone 15 Pro", 5),
    ("screenshot", "Screenshots of KDE Plasma", 5), ("screenshot", "Screenshots of LibreOffice Writer", 5),
]
random = random.Random(1)


def get(url):
    request = urllib.request.Request(url, headers={"User-Agent": "photo-reduction-spike/1.0"})
    for attempt in range(10):
        time.sleep(6 if "wikimedia" in url else 0)
        try:
            return urllib.request.urlopen(request, timeout=60).read().decode()
        except urllib.error.HTTPError as e:
            if e.code != 429:
                raise
            time.sleep(max(60, int(e.headers.get("Retry-After") or 0)))
    raise SystemExit("Too many requests: " + url)


def commons():
    for kind, category, count in CATEGORIES:
        page = get(COMMONS + "Category:" + urllib.parse.quote(category.replace(" ", "_")))
        extension = "png" if kind == "screenshot" else "jpe?g"
        files = sorted(set(re.findall(rf'href="/wiki/(File:[^"]+\.{extension})"', page, re.I)))
        random.shuffle(files)
        found = 0
        for name in files:
            if found == count:
                break
            page = get(COMMONS + name)
            url = re.search(r'fullImageLink"[^>]*><a href="([^"]+)"', page)
            license = re.search(r'class="licensetpl_short"[^>]*>([^<]+)<', page)
            edited = re.search(r"(Photoshop|Lightroom|GIMP|darktable|Capture One|Snapseed|RawTherapee|Luminar|DxO)", page)
            if url and license and not (edited and kind != "screenshot"):
                found += 1
                yield kind, category.removeprefix("Taken with "), html.unescape(license.group(1)), \
                    urllib.parse.urljoin(COMMONS, url.group(1).split("?")[0]), COMMONS + name
        print(kind, category, len(files), found, file=sys.stderr)


def write(path, prefix, rows):
    with open(path, "w", newline="") as file:
        writer = csv.writer(file, lineterminator="\n")
        writer.writerow(["name", "kind", "camera", "license", "url", "page"])
        for i, row in enumerate(rows):
            writer.writerow([f"{prefix}{i:03}." + row[3].rsplit(".", 1)[1].lower(), *row])


def main():
    rows = []
    files = get(LESC + "FloreView/FloreView_Dataset.txt").split()
    for phone in PHONES:
        # flat ones show the sky or a wall
        for part, kind, count in (("/Nat/jpeg", "phone", 4), ("/Flat/jpeg", "smooth", 1)):
            own = [f for f in files if f"/{phone}_" in f and part in f and re.search(r"\.jpe?g$", f, re.I)]
            for url in random.sample(own, min(count, len(own))):
                rows.append((kind, url.split("/")[5][4:], SHARE_ALIKE, url, LESC + "FloreView/"))
    for url in random.sample([f for f in files if "/Nat/" in f and f.lower().endswith("heic")], 12):
        rows.append(("phone, HEIC", url.split("/")[5][4:], SHARE_ALIKE, url, LESC + "FloreView/"))
    files = get(LESC + "VISION/VISION_files.txt").split()
    for part, kind, count in (("/natWA/", "messenger", 12), ("/nat/", "old phone", 14)):
        for url in random.sample([f for f in files if part in f and "/images/" in f], count):
            rows.append((kind, url.split("/")[5][4:], SHARE_ALIKE, url, LESC + "VISION/"))
    bursts = json.loads(get(HDR + "storage/v1/b/hdrplusdata/o?delimiter=/&prefix="
                            + urllib.parse.quote("20171106_subset/results_20171023/")))["prefixes"]
    for burst in random.sample(bursts, 16):
        rows.append(("low light and people", "HDR+", "CC BY-SA", HDR + "hdrplusdata/" + burst + "final.jpg",
                     "https://hdrplusdata.org/dataset.html"))
    write(sys.argv[1], "", rows)
    write(sys.argv[2], "c", list(commons()))


main()
