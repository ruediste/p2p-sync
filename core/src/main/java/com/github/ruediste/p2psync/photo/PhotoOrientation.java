package com.github.ruediste.p2psync.photo;

/**
 * Converts positions between a photo as it is stored and as it is shown. The orientations
 * are those defined by Exif, 1 to 8. Others are treated like 1.
 */
public final class PhotoOrientation {
    private PhotoOrientation() {
    }

    /** Whether the width and height are exchanged. */
    public static boolean isTransposed(int orientation) {
        return orientation >= 5 && orientation <= 8;
    }

    /**
     * @param width  of the stored photo
     * @param height of the stored photo
     */
    public static PhotoTile toShown(PhotoTile stored, int orientation, int width, int height) {
        int right = width - stored.x() - stored.width();
        int bottom = height - stored.y() - stored.height();
        int x = switch (orientation) {
            case 2, 3 -> right;
            case 5, 8 -> stored.y();
            case 6, 7 -> bottom;
            default -> stored.x();
        };
        int y = switch (orientation) {
            case 3, 4 -> bottom;
            case 5, 6 -> stored.x();
            case 7, 8 -> right;
            default -> stored.y();
        };
        return isTransposed(orientation) ? new PhotoTile(x, y, stored.height(), stored.width())
                : new PhotoTile(x, y, stored.width(), stored.height());
    }

    /**
     * @param width  of the stored photo
     * @param height of the stored photo
     */
    public static PhotoTile toStored(PhotoTile shown, int orientation, int width, int height) {
        // only the rotations are not their own inverse
        int inverse = switch (orientation) {
            case 6 -> 8;
            case 8 -> 6;
            default -> orientation;
        };
        return isTransposed(orientation) ? toShown(shown, inverse, height, width) : toShown(shown, inverse, width, height);
    }
}
