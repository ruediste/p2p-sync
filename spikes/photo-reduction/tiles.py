"""Dividing a photo into tiles, and choosing those used for the search."""
import numpy as np

SIZE = 512


def positions(length):
    """Covers the whole length: the last tile overlaps the one before"""
    if length <= SIZE:
        return [0]
    return list(range(0, length - SIZE, SIZE)) + [length - SIZE]


def all_tiles(rgb):
    return [(x, y) for y in positions(rgb.shape[0]) for x in positions(rgb.shape[1])]


def cut(rgb, tile):
    x, y = tile
    return rgb[y:y + SIZE, x:x + SIZE]


def activity(rgb):
    """How detailed a tile is: the mean difference between neighbours in green"""
    green = rgb[:, :, 1].astype(np.int16)
    return float(np.abs(np.diff(green, axis=0)).mean() + np.abs(np.diff(green, axis=1)).mean())


def select(rgb, tiles, count=16):
    """A quarter are the smoothest, a quarter the most detailed ones, and the others are distributed evenly between"""
    if len(tiles) <= count:
        return tiles
    ranked = sorted(tiles, key=lambda tile: activity(cut(rgb, tile)))
    quarter = count // 4
    middle = ranked[quarter:-quarter]
    between = [middle[int((i + .5) * len(middle) / (count - 2 * quarter))] for i in range(count - 2 * quarter)]
    return ranked[:quarter] + between + ranked[-quarter:]


def montage(rgb, tiles):
    """One image of the tiles, so the time for the search does not depend on the size of the photo"""
    columns = max(1, int(np.ceil(np.sqrt(len(tiles)))))
    rows = -(-len(tiles) // columns)
    height, width = cut(rgb, tiles[0]).shape[:2]
    image = np.zeros((rows * height, columns * width, 3), np.uint8)
    places = []
    for i, tile in enumerate(tiles):
        x, y = i % columns * width, i // columns * height
        image[y:y + height, x:x + width] = cut(rgb, tile)
        places.append((slice(y, y + height), slice(x, x + width)))
    return image, places
