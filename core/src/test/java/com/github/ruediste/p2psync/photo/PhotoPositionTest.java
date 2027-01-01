package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** Tests which part of a photo is shown, and where. */
class PhotoPositionTest {
    /**
     * Converts a part at the top left corner of a photo of 40 x 30 pixels. Verifies the
     * corner where it is shown for each orientation, as defined by Exif, and that the
     * conversion can be reverted.
     */
    @Test
    void orientations() {
        var stored = new PhotoTile(0, 0, 10, 5);
        PhotoTile[] shown = { new PhotoTile(0, 0, 10, 5), new PhotoTile(30, 0, 10, 5), new PhotoTile(30, 25, 10, 5),
                new PhotoTile(0, 25, 10, 5), new PhotoTile(0, 0, 5, 10), new PhotoTile(25, 0, 5, 10),
                new PhotoTile(25, 30, 5, 10), new PhotoTile(0, 30, 5, 10) };
        for (int orientation = 1; orientation <= 8; orientation++) {
            assertEquals(shown[orientation - 1], PhotoOrientation.toShown(stored, orientation, 40, 30),
                    "orientation " + orientation);
            var other = new PhotoTile(3, 7, 11, 13);
            assertEquals(other, PhotoOrientation.toStored(PhotoOrientation.toShown(other, orientation, 40, 30),
                    orientation, 40, 30), "orientation " + orientation);
        }
    }

    /**
     * Moves the photo beyond its borders. Verifies that it stops there, depending on the
     * enlargement, and that a small photo is centered.
     */
    @Test
    void positionIsLimited() {
        var position = new PhotoPosition(500, 500, 2).dragged(5000, -5000).within(200, 100, 1000, 1000);
        assertEquals(new PhotoPosition(50, 975, 2), position);
        assertEquals(0, position.left(200));
        assertEquals(100 - 2000, position.top(100));
        assertEquals(new PhotoPosition(50, 40, 1), position.withZoom(1).within(200, 100, 100, 80));
    }

    /** The decoded part contains the visible one, also after moving it a little, and does not exceed the photo. */
    @Test
    void decodedPartHasMargin() {
        var position = new PhotoPosition(500, 20, 2).within(200, 100, 1000, 1000);
        var visible = position.visible(200, 100, 1000, 1000, false);
        assertEquals(new PhotoTile(450, 0, 100, 50), visible);
        var decoded = position.visible(200, 100, 1000, 1000, true);
        assertEquals(new PhotoTile(400, 0, 200, 75), decoded);
        assertTrue(decoded.contains(position.dragged(90, 0).visible(200, 100, 1000, 1000, false)));
        assertTrue(!decoded.contains(position.dragged(110, 0).visible(200, 100, 1000, 1000, false)));
    }
}
