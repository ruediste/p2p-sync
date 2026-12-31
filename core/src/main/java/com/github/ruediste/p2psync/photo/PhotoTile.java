package com.github.ruediste.p2psync.photo;

/** A rectangular part of a photo, for which the quality is calculated. */
public record PhotoTile(int x, int y, int width, int height) {
}
