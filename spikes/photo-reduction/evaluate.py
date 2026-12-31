"""Evaluates the output of grid.py.

usage: evaluate.py <directory with the output> <list of photos.csv ...>
"""
import csv, glob, math, os, statistics as st, sys

FORMATS = ("jpeg420", "jpeg444", "jpegli", "webp", "avif")
MIN_SAVING = 0.2
kinds = {row["name"]: row["kind"] for path in sys.argv[2:] for row in csv.DictReader(open(path))}

photos = {}
for path in sorted(glob.glob(sys.argv[1] + "/*.txt")):
    photo = {"attempts": {}, "none": {}, "original": {}}
    for line in open(path):
        parts = line.split()
        if parts[0] == "photo":
            photo["pixels"] = int(parts[4]) * int(parts[5])
        elif parts[0].startswith("original"):
            photo["original"][parts[0]] = int(parts[3])
        else:
            scores = [float(s) for s in parts[4:]]
            if parts[0] == "none":
                photo["none"][float(parts[1])] = scores
            else:
                photo["attempts"].setdefault((parts[0], float(parts[1])), []).append((int(parts[2]), int(parts[3]), scores))
    if photo["original"]:
        photos[os.path.basename(path)[:-4]] = photo


def size_at(attempts, rule, target):
    """The smallest size which reaches the target, interpolated between the attempts. None if not reached."""
    points = [(size, rule(scores)) for _, size, scores in attempts]
    if points[0][1] >= target:
        return points[0][0]
    for (size1, score1), (size2, score2) in zip(points, points[1:]):
        if score1 < target <= score2:
            part = (target - score1) / (score2 - score1)
            return math.exp(math.log(size1) + part * (math.log(size2) - math.log(size1)))
    return None


RULES = {
    "average": st.mean,
    "average, worst tile up to 3 lower": lambda s: min(st.mean(s), min(s) + 3),
    "worst tile": min,
}


def percent(value):
    return f"{100 * value:.0f}%"


print(f"{len(photos)} photos\n")
repack = [p["original"]["original-progressive"] / p["original"]["original"] for p in photos.values()]
print(f"Repacked without loss (progressive): {percent(1 - st.median(repack))} smaller (median)\n")
total = sum(p["original"]["original"] for p in photos.values())
for name, rule in RULES.items():
    print(f"\nTarget for the {name}\n")
    print("| Format | Target | Median size | Not reached | Reduced by 20% or more | Space saved in total |\n| --- | --- | --- | --- | --- | --- |")
    for format in FORMATS:
        for target in (85, 88, 90):
            ratios, saved = [], 0
            for p in photos.values():
                size = size_at(p["attempts"][format, 1], rule, target)
                original = p["original"]["original"]
                ratios.append(math.inf if size is None else size / original)
                if ratios[-1] <= 1 - MIN_SAVING:
                    saved += original - size
            print(f"| {format} | {target} | {percent(st.median(ratios)) if st.median(ratios) < 9 else '-'} | {percent(st.mean(r == math.inf for r in ratios))} "
                  f"| {percent(st.mean(r <= 1 - MIN_SAVING for r in ratios))} | {percent(saved / total)} |")

rule = RULES["average, worst tile up to 3 lower"]
print("\nBy kind, target 88 (worst tile up to 3 lower): space saved\n")
print("| Kind | Photos | Bits per pixel | " + " | ".join(FORMATS) + " |\n|" + " --- |" * (len(FORMATS) + 3))
for kind in sorted(set(kinds[n] for n in photos)):
    group = [p for n, p in photos.items() if kinds[n] == kind]
    cells = []
    for format in FORMATS:
        saved = 0
        for p in group:
            size, original = size_at(p["attempts"][format, 1], rule, 88), p["original"]["original"]
            if size is not None and size <= original * (1 - MIN_SAVING):
                saved += original - size
        cells.append(percent(saved / sum(p["original"]["original"] for p in group)))
    bits = st.median(8 * p["original"]["original"] / p["pixels"] for p in group)
    print(f"| {kind} | {len(group)} | {bits:.1f} | " + " | ".join(cells) + " |")

print("\nReducing the resolution\n")
print("| Scale | Reaches 90 without compression (average / worst tile) |\n| --- | --- |")
for scale in (0.84, 0.71, 0.59, 0.5):
    values = [p["none"][scale] for p in photos.values()]
    print(f"| {percent(scale)} | {percent(st.mean(st.mean(v) >= 90 for v in values))} / {percent(st.mean(min(v) >= 90 for v in values))} |")
gains = []
for p in photos.values():
    full, small = (size_at(p["attempts"]["jpeg420", s], rule, 85) for s in (1, 0.71))
    if small and full:
        gains.append(small / full)
print(f"\nJPEG at 71% reaches the target 85 for {len(gains)} photos" + (f", with {percent(st.median(gains))} of the size at full resolution (median), smaller for {sum(g < 1 for g in gains)}" if gains else ""))
