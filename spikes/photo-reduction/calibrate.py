"""Compares the scores of the metrics with the ratings of the CID22 validation set.

usage: calibrate.py <directory of CID22_validation_set> <annotations.csv> <directory of the tools> <scores.csv>

The scores are only calculated if the output file does not exist yet.
"""
import csv, os, re, subprocess, sys
from concurrent.futures import ThreadPoolExecutor
import numpy as np
from scipy.stats import spearmanr

data, annotations, tools, output = sys.argv[1:5]


def score(row):
    files = [os.path.join(data, row[name]) for name in ("reference_img", "distorted_img")]
    run = lambda tool: subprocess.run([os.path.join(tools, tool), *files], capture_output=True, text=True, check=True).stdout
    ssimulacra = float(run("ssimulacra2").split()[-1])
    lines = run("butteraugli_main").split("\n")
    return [row["reference_img"], row["distorted_img"], row["encoder"], row["MCOS"], ssimulacra,
            float(lines[0]), float(re.search(r"3-norm: ([\d.]+)", lines[1]).group(1))]


if not os.path.exists(output):
    with open(annotations) as file:
        rows = list(csv.DictReader(file))
    with ThreadPoolExecutor() as executor:
        results = list(executor.map(score, rows))
    with open(output, "w") as file:
        writer = csv.writer(file)
        writer.writerow(["reference", "distorted", "encoder", "rating", "ssimulacra2", "butteraugli_max", "butteraugli_3norm"])
        writer.writerows(results)

rows = list(csv.DictReader(open(output)))
originals = np.array([float(r["rating"]) for r in rows if r["encoder"] == "Reference"])
rows = [r for r in rows if r["encoder"] != "Reference"]
rating = np.array([float(r["rating"]) for r in rows])
of_original = {}
for r in csv.DictReader(open(output)):
    if r["encoder"] == "Reference":
        of_original[r["reference"]] = float(r["rating"])
loss = np.array([of_original[r["reference"]] for r in rows]) - rating
value = {name: np.array([float(r[name]) for r in rows]) for name in ("ssimulacra2", "butteraugli_max", "butteraugli_3norm")}
print(f"{len(rows)} images, originals rated {originals.min():.1f} to {originals.max():.1f}, median {np.median(originals):.1f}\n")

print("| Metric | Correlation (SROCC), all | rated 80 or better |\n| --- | --- | --- |")
for name, v in value.items():
    good = rating >= 80
    print(f"| {name} | {abs(spearmanr(v, rating)[0]):.3f} | {abs(spearmanr(v[good], rating[good])[0]):.3f} |")

print("\nLoss: rating of the original minus rating of the image.\n")
print("| Condition | Images | Median loss | 95% below | Worst | Loss over 5 |\n| --- | --- | --- | --- | --- | --- |")


def line(label, mask):
    l = loss[mask]
    if len(l):
        print(f"| {label} | {len(l)} | {np.median(l):.1f} | {np.percentile(l, 95):.1f} | {l.max():.1f} | {100 * np.mean(l > 5):.0f}% |")


s, b, m = value["ssimulacra2"], value["butteraugli_3norm"], value["butteraugli_max"]
for low, high in ((70, 75), (75, 80), (80, 82.5), (82.5, 85), (85, 87.5), (87.5, 90), (90, 100)):
    line(f"SSIMULACRA 2 {low} to {high}", (s >= low) & (s < high))
for low, high in ((0, .4), (.4, .5), (.5, .6), (.6, .7), (.7, .8), (.8, 1), (1, 1.3)):
    line(f"Butteraugli 3-norm {low} to {high}", (b >= low) & (b < high))
for limit in (80, 85, 88, 90):
    for norm in (.6, .8, 1):
        line(f"SSIMULACRA 2 >= {limit} and 3-norm <= {norm}", (s >= limit) & (b <= norm))
