package com.github.ruediste.p2psync.photo;

/** A rectangular part of a photo, for example one for which the quality is calculated. */
public record PhotoTile(int x, int y, int width, int height) {
    public boolean contains(PhotoTile other) {
        return x <= other.x && y <= other.y && x + width >= other.x + other.width && y + height >= other.y + other.height;
    }
}
