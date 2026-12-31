package com.github.ruediste.p2psync.photo;

import java.util.function.BooleanSupplier;

/**
 * Limits how many bytes of photos are transferred during a sync window, so the
 * battery is not drained. See {@code doc/photos.md}.
 */
public final class PhotoWindowLimit {
    static final long MAX_BYTES = 200_000_000;

    private volatile BooleanSupplier unlimited = () -> true;
    private long transferred;

    /**
     * Has to be called at the start if there are sync windows.
     *
     * @param unlimited whether any amount can be transferred at the moment, such as while
     *                  charging. Also used for deciding whether to compress videos
     */
    public void setUnlimited(BooleanSupplier unlimited) {
        this.unlimited = unlimited;
    }

    public boolean isUnlimited() {
        return unlimited.getAsBoolean();
    }

    /** Has to be called at the start of each sync window. */
    public synchronized void startWindow() {
        transferred = 0;
    }

    synchronized void add(long bytes) {
        transferred += bytes;
    }

    public boolean isReached() {
        synchronized (this) {
            if (transferred < MAX_BYTES)
                return false;
        }
        return !isUnlimited();
    }

    /** Never negative. */
    long remaining() {
        if (isUnlimited())
            return Long.MAX_VALUE;
        synchronized (this) {
            return Math.max(0, MAX_BYTES - transferred);
        }
    }
}
