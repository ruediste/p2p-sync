package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.ComparedPhoto;

class ComparisonCanvasTest {
    @TempDir
    Path tempDir;

    /**
     * Decodes a part of a photo for each orientation. Verifies that the pixels are the same
     * as those of the whole photo at this place.
     */
    @Test
    void partIsDecoded() throws Exception {
        byte[] data = TestImages.detailedPhoto(160, 120, 1);
        var file = Files.write(tempDir.resolve("photo.jpg"), data);
        for (int orientation = 1; orientation <= 8; orientation++) {
            var whole = Images.transform(ImageIO.read(new ByteArrayInputStream(data)), orientation, PhotoSource.ALL_PIXELS);
            var photo = new ComparedPhoto(0, "a", null, null, file, false, data.length, 160, 120, orientation, Map.of());
            var part = ComparisonCanvas.decode(file, photo, new PhotoTile(16, 32, 48, 40));
            assertArrayEquals(whole.getRGB(16, 32, 48, 40, null, 0, 48), part.getRGB(0, 0, 48, 40, null, 0, 48),
                    "orientation " + orientation);
        }
    }
}
