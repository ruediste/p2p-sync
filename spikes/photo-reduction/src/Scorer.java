import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.github.ruediste.p2psync.photo.PhotoSimilarity;

/**
 * Scores images for the measurements. Each line of the input contains the width, the height and the files
 * with the original and the reduced image as raw RGB. The output contains the scores of the tiles.
 */
public class Scorer {
    private static final int TILE = 512;
    private static final ThreadLocal<PhotoSimilarity> SIMILARITY = ThreadLocal
            .withInitial(() -> new PhotoSimilarity(TILE * TILE));

    public static void main(String[] args) throws Exception {
        var in = new BufferedReader(new InputStreamReader(System.in));
        String lastOriginal = null;
        byte[] original = null;
        var prepared = new ConcurrentHashMap<Integer, PhotoSimilarity.Original>();
        for (String line = in.readLine(); line != null; line = in.readLine()) {
            String[] parts = line.split(" ");
            int width = Integer.parseInt(parts[0]), height = Integer.parseInt(parts[1]);
            if (!parts[2].equals(lastOriginal)) {
                original = Files.readAllBytes(Path.of(parts[2]));
                lastOriginal = parts[2];
                prepared.clear();
            }
            byte[] reduced = Files.readAllBytes(Path.of(parts[3]));
            int columns = Math.max(1, width / TILE), rows = Math.max(1, height / TILE);
            byte[] source = original;
            double[] scores = IntStream.range(0, columns * rows).parallel().mapToDouble(i -> {
                int x = i % columns * TILE, y = i / columns * TILE;
                int w = Math.min(TILE, width - x), h = Math.min(TILE, height - y);
                var similarity = SIMILARITY.get();
                var tile = prepared.computeIfAbsent(i,
                        ignored -> similarity.prepare(pixels(source, width, x, y, w, h), w, h));
                return similarity.score(tile, pixels(reduced, width, x, y, w, h));
            }).toArray();
            System.out.println(Arrays.stream(scores).mapToObj(score -> String.format("%.3f", score))
                    .collect(Collectors.joining(" ")));
        }
    }

    private static int[] pixels(byte[] data, int width, int x, int y, int w, int h) {
        int[] result = new int[w * h];
        for (int row = 0; row < h; row++)
            for (int column = 0; column < w; column++) {
                int i = ((y + row) * width + x + column) * 3;
                result[row * w + column] = (data[i] & 0xff) << 16 | (data[i + 1] & 0xff) << 8 | data[i + 2] & 0xff;
            }
        return result;
    }
}
