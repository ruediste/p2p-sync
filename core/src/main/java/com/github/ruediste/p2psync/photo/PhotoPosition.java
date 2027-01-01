package com.github.ruediste.p2psync.photo;

/**
 * Which part of a photo is visible when looking at its pixels.
 *
 * @param x    of the center of the view, in pixels of the photo as it is shown
 * @param y    like {@code x}
 * @param zoom how many pixels of the screen are used for each pixel of the photo, in both
 *             directions
 */
public record PhotoPosition(double x, double y, int zoom) {
    /** The center of a part of the photo. */
    public static PhotoPosition of(PhotoTile part, int zoom) {
        return new PhotoPosition(part.x() + part.width() / 2.0, part.y() + part.height() / 2.0, zoom);
    }

    public PhotoPosition withZoom(int zoom) {
        return new PhotoPosition(x, y, zoom);
    }

    /** Moves the photo on the screen, by this number of pixels of the screen. */
    public PhotoPosition dragged(double dx, double dy) {
        return new PhotoPosition(x - dx / zoom, y - dy / zoom, zoom);
    }

    /**
     * The nearest position without an empty space next to the photo. A photo which is
     * smaller than the view is centered.
     *
     * @param viewWidth in pixels of the screen, as {@code viewHeight}
     */
    public PhotoPosition within(int viewWidth, int viewHeight, int photoWidth, int photoHeight) {
        return new PhotoPosition(limit(x, viewWidth, photoWidth), limit(y, viewHeight, photoHeight), zoom);
    }

    private double limit(double center, int view, int photo) {
        double half = view / 2.0 / zoom;
        return photo <= 2 * half ? photo / 2.0 : Math.max(half, Math.min(photo - half, center));
    }

    /** Where the left border of the photo is on the screen, often outside of the view. */
    public int left(int viewWidth) {
        return (int) Math.round(viewWidth / 2.0 - x * zoom);
    }

    /** See {@link #left}. */
    public int top(int viewHeight) {
        return (int) Math.round(viewHeight / 2.0 - y * zoom);
    }

    /**
     * The visible part, enlarged by half of the view in each direction. So moving the photo
     * a little does not require decoding it again.
     *
     * @param margin whether the part is enlarged
     */
    public PhotoTile visible(int viewWidth, int viewHeight, int photoWidth, int photoHeight, boolean margin) {
        double halfWidth = viewWidth / (margin ? 1.0 : 2.0) / zoom;
        double halfHeight = viewHeight / (margin ? 1.0 : 2.0) / zoom;
        int left = (int) Math.max(0, Math.floor(x - halfWidth));
        int top = (int) Math.max(0, Math.floor(y - halfHeight));
        int right = (int) Math.min(photoWidth, Math.ceil(x + halfWidth));
        int bottom = (int) Math.min(photoHeight, Math.ceil(y + halfHeight));
        return new PhotoTile(Math.min(left, photoWidth - 1), Math.min(top, photoHeight - 1), Math.max(1, right - left),
                Math.max(1, bottom - top));
    }
}
