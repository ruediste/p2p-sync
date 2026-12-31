"""Compresses the center of each photo with a grid of formats and qualities.

usage: grid.py <directory of the photos> <output directory> <classes of core> <cjpegli> [part of the name ...]

Writes one file per photo with a line for each attempt: format, scale, quality, size in bytes and the scores
of the tiles. Photos with an existing output are skipped.
"""
import glob, os, subprocess, sys, tempfile, time
from PIL import Image

Image.MAX_IMAGE_PIXELS = None
CROP = 1536
here = os.path.dirname(os.path.abspath(__file__))
photos, output, classes, cjpegli = sys.argv[1:5]
os.makedirs(output, exist_ok=True)
temporary = tempfile.TemporaryDirectory(dir="/dev/shm")
T = temporary.name + "/"

ENCODERS = {
    # name: (command, file, qualities)
    "jpeg420": (lambda q: ["cjpeg", "-optimize", "-quality", str(q), "-outfile", T + "out.jpg", T + "in.ppm"], "out.jpg", (75, 82, 88, 92, 95, 97)),
    "jpeg444": (lambda q: ["cjpeg", "-optimize", "-sample", "1x1", "-quality", str(q), "-outfile", T + "out.jpg", T + "in.ppm"], "out.jpg", (70, 78, 85, 90, 94, 97)),
    "jpegli": (lambda q: [cjpegli, T + "in.ppm", T + "out.jpg", "-q", str(q), "--chroma_subsampling=444"], "out.jpg", (70, 78, 84, 89, 93, 96)),
    "webp": (lambda q: ["cwebp", "-quiet", "-m", "4", "-sharp_yuv", "-q", str(q), T + "in.ppm", "-o", T + "out.webp"], "out.webp", (75, 84, 90, 94, 97, 100)),
    "avif": (lambda q: ["avifenc", "-j", "4", "-s", "6", "-y", "444", "-q", str(q), T + "in.png", T + "out.avif"], "out.avif", (60, 70, 78, 85, 90, 95)),
}
SCALES = (0.84, 0.71, 0.59, 0.5)

os.makedirs(T + "classes")
subprocess.run(["javac", "-cp", classes, "-d", T + "classes", os.path.join(here, "src/Scorer.java")], check=True, stderr=subprocess.DEVNULL)
scorer = subprocess.Popen(["java", "-Xmx3g", "-cp", classes + ":" + T + "classes", "Scorer"], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True)


def score(size, image):
    with open(T + "reduced.rgb", "wb") as file:
        file.write(image.tobytes())
    scorer.stdin.write(f"{size[0]} {size[1]} {T}original{counter}.rgb {T}reduced.rgb\n")
    scorer.stdin.flush()
    return scorer.stdout.readline().strip()


counter = 0
for path in sorted(glob.glob(photos + "/*")):
    name = os.path.basename(path)
    target = os.path.join(output, name + ".txt")
    if name.endswith((".part", ".heic")) or os.path.exists(target) or sys.argv[5:] and not any(n in name for n in sys.argv[5:]):
        continue
    start = time.time()
    counter += 1
    image = Image.open(path).convert("RGB")
    # keeps the blocks of the original JPEG
    x, y = (max(0, (size - CROP) // 2) // 16 * 16 for size in image.size)
    crop = image.crop((x, y, min(image.width, x + CROP), min(image.height, y + CROP)))
    crop.info.clear()
    with open(f"{T}original{counter}.rgb", "wb") as file:
        file.write(crop.tobytes())
    lines = [f"photo {image.width} {image.height} {os.path.getsize(path)} {crop.width} {crop.height}"]
    # the size of the same part of the file without a further loss
    for option in ([], ["-optimize"], ["-progressive"]) if name.endswith((".jpg", ".jpeg")) else ():
        subprocess.run(["jpegtran", *option, "-copy", "none", "-crop", f"{crop.width}x{crop.height}+{x}+{y}", "-outfile", T + "out.jpg", path], check=True)
        lines.append(f"original{''.join(option)} 1 0 {os.path.getsize(T + 'out.jpg')}")
    for scale in (1, *SCALES):
        small = crop if scale == 1 else crop.resize([round(size * scale) for size in crop.size], Image.LANCZOS)
        enlarge = lambda i: i if scale == 1 else i.resize(crop.size, Image.BICUBIC)
        if scale != 1:
            lines.append(f"none {scale} 0 0 {score(crop.size, enlarge(small))}")
        small.save(T + "in.ppm")
        small.save(T + "in.png", compress_level=0)
        for format, (command, file, qualities) in ENCODERS.items():
            if scale not in (1, 0.71) or scale != 1 and format != "jpeg420":
                continue
            for quality in qualities if scale == 1 else qualities[2:]:
                subprocess.run(command(quality), check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
                size = os.path.getsize(T + file)
                lines.append(f"{format} {scale} {quality} {size} {score(crop.size, enlarge(Image.open(T + file).convert('RGB')))}")
    os.remove(f"{T}original{counter}.rgb")
    with open(target, "w") as file:
        file.write("\n".join(lines) + "\n")
    print(name, f"{time.time() - start:.1f} s", flush=True)
scorer.stdin.close()
