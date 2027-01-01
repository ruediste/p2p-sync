"""SSIMULACRA 2 with double precision, to judge the rounding errors of the implementations using float.

usage: exact.py original distorted...   prints the exact score, and those of the implementations with float
"""
import re
import sys

import numpy as np
from PIL import Image
from scipy.ndimage import correlate1d

from encoders import WORK
from metrics import ssimulacra2

SOURCE = (WORK / 'src/libjxl/tools/ssimulacra2.cc').read_text()
WEIGHTS = np.array([float(x) for x in re.search(r'weight\[108\] = \{(.*?)\};', SOURCE, re.S).group(1).split(',')]).reshape(3, 6, 2, 3)
OPSIN = np.array([[.3, .622, .078], [.23, .692, .078], [.24342268924547819, .20476744424496821, 1 - .24342268924547819 - .20476744424496821]])
BIAS = 0.0037930732552754493


def kernel(sigma=1.5, n=5):
    w = np.array([1, 3, 5]) * np.pi / (2 * n)
    p = np.array([1, -1, 1]) / np.tan(w / 2)
    r = np.array([1, -1, 1]) * p * p / np.sin(w)
    rho = np.exp(-.5 * sigma ** 2 * w * w) / n
    d = p[0] * r[1] - r[0] * p[1]
    z1, z3 = (p[1] * r[2] - r[1] * p[2]) / d, (p[2] * r[0] - r[2] * p[0]) / d
    beta = np.linalg.solve([p, r, [z1, z3, 1]], [1, n * n - sigma ** 2, z1 * rho[0] + z3 * rho[1] + rho[2]])
    x = np.arange(1 - n, n)
    return (beta[:, None] * np.cos(w[:, None] * x)).sum(0)


KERNEL = kernel()


def blur(plane):
    return correlate1d(correlate1d(plane, KERNEL, axis=0, mode='constant'), KERNEL, axis=1, mode='constant')


def exact(a, b):
    images = []
    for image in (a, b):
        v = image / 255.
        images.append(np.where(v <= .04045, v / 12.92, ((v + .055) / 1.055) ** 2.4))
    total = 0
    for scale in range(6):
        if min(images[0].shape[:2]) < 8:  # checked before halving, as in the reference implementation
            break
        if scale:
            for i, image in enumerate(images):
                image = np.pad(image, [(0, n % 2) for n in image.shape[:2]] + [(0, 0)], mode='edge')
                images[i] = (image[::2, ::2] + image[1::2, ::2] + image[::2, 1::2] + image[1::2, 1::2]) / 4
        planes = []
        for image in images:
            l, m, s = np.moveaxis(np.cbrt(image @ OPSIN.T + BIAS) - np.cbrt(BIAS), 2, 0)
            planes.append([(l - m) * 7 + .42, (l + m) / 2 + .01, s - (l + m) / 2 + .55])
        for c in range(3):
            x, y = planes[0][c], planes[1][c]
            mx, my = blur(x), blur(y)
            d = np.maximum(0, 1 - (1 - (mx - my) ** 2) * (2 * (blur(x * y) - mx * my) + .0009) / (blur(x * x) - mx * mx + blur(y * y) - my * my + .0009))
            e = (1 + abs(y - my)) / (1 + abs(x - mx)) - 1
            for i, m in enumerate((d, np.maximum(e, 0), np.maximum(-e, 0))):
                total += WEIGHTS[c, scale, 0, i] * m.mean() + WEIGHTS[c, scale, 1, i] * (m ** 4).mean() ** .25
    total *= 0.9562382616834844
    total = 2.326765642916932 * total - 0.020884521182843837 * total ** 2 + 6.248496625763138e-05 * total ** 3
    return 100 - 10 * total ** 0.6276336467831387 if total > 0 else 100.


if __name__ == '__main__':
    original, *others = (np.asarray(Image.open(p).convert('RGB')) for p in sys.argv[1:])
    for other in others:
        print(f'exact {exact(original, other):.3f} float {ssimulacra2(original, other):.3f} reference {ssimulacra2(original, other, reference=True):.3f}')
