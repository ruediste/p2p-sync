package com.github.ruediste.p2psync.photo;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Divides a photo into tiles, and chooses those used to search the quality. */
final class PhotoTiles {
    /** {@link Ssimulacra2} was developed using images of this size. */
    static final int SIZE = 512;
    private static final int COLUMNS = 4;

    /** Tiles together with how detailed they are. */
    record RankedTile(PhotoTile tile, double detail) {
    }

    private PhotoTiles() {
    }

    /**
     * Covers the whole photo. The last tiles overlap those before, so all of them
     * have the same size.
     */
    static List<PhotoTile> all(int width, int height) {
        int tileWidth = Math.min(SIZE, width), tileHeight = Math.min(SIZE, height);
        var result = new ArrayList<PhotoTile>();
        for (int y = 0; y < height; y += SIZE)
            for (int x = 0; x < width; x += SIZE)
                result.add(new PhotoTile(Math.min(x, width - tileWidth), Math.min(y, height - tileHeight), tileWidth, tileHeight));
        return result;
    }

    /** How detailed an image is: the mean difference between neighbours in green. */
    static double detail(PixelImage image) {
        int[] pixels = image.pixels();
        int width = image.width();
        long sum = 0;
        for (int y = 1; y < image.height(); y++)
            for (int x = 1; x < width; x++) {
                int i = y * width + x, green = pixels[i] >> 8 & 0xff;
                sum += Math.abs(green - (pixels[i - 1] >> 8 & 0xff)) + Math.abs(green - (pixels[i - width] >> 8 & 0xff));
            }
        return (double) sum / pixels.length;
    }

    /**
     * Selects a quarter of the tiles from the smoothest ones, a quarter from the
     * most detailed ones, and the others distributed evenly between.
     */
    static List<PhotoTile> select(List<RankedTile> tiles, int count) {
        var ranked = tiles.stream().sorted(Comparator.comparingDouble(RankedTile::detail)).map(RankedTile::tile).toList();
        if (ranked.size() <= count)
            return ranked;
        int quarter = count / 4, between = count - 2 * quarter;
        var result = new ArrayList<>(ranked.subList(0, quarter));
        var middle = ranked.subList(quarter, ranked.size() - quarter);
        for (int i = 0; i < between; i++)
            result.add(middle.get((int) ((i + 0.5) * middle.size() / between)));
        result.addAll(ranked.subList(ranked.size() - quarter, ranked.size()));
        return result;
    }

    /** The positions of tiles of the same size when they are put together to one image. */
    static List<PhotoTile> montage(int count, int tileWidth, int tileHeight) {
        var result = new ArrayList<PhotoTile>();
        for (int i = 0; i < count; i++)
            result.add(new PhotoTile(i % COLUMNS * tileWidth, i / COLUMNS * tileHeight, tileWidth, tileHeight));
        return result;
    }
}
