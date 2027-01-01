"""Scaling in gamma encoded values, as Android and the common viewers do it."""
import numpy as np
from PIL import Image

FILTERS = dict(box=Image.BOX, bilinear=Image.BILINEAR, bicubic=Image.BICUBIC, lanczos=Image.LANCZOS)


def reduce(rgb, factor, filter='lanczos'):
    height, width = rgb.shape[:2]
    return np.asarray(Image.fromarray(rgb).resize((max(1, round(width * factor)), max(1, round(height * factor))), FILTERS[filter]))


def enlarge(rgb, width, height, filter='bilinear'):
    if rgb.shape[:2] == (height, width):
        return rgb
    return np.asarray(Image.fromarray(rgb).resize((width, height), FILTERS[filter]))
