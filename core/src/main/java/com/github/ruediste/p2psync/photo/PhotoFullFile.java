package com.github.ruediste.p2psync.photo;

/**
 * The full file of a photo, for viewing or exporting it. Has to be closed after reading
 * it. If it was retrieved from another device, it becomes part of the cache then.
 */
public final class PhotoFullFile implements AutoCloseable {
    public final PhotoData data;
    private final Runnable onClose;

    PhotoFullFile(PhotoData data, Runnable onClose) {
        this.data = data;
        this.onClose = onClose;
    }

    @Override
    public void close() {
        onClose.run();
    }
}
