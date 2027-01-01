package com.github.ruediste.p2psync.status;

/** What the application has to be updated for, see {@code doc/core-concepts.md#versions}. */
public enum RequiredUpdate {
    /** No update is required. */
    NONE,
    /** To receive further changes. Those of this device are still sent. */
    TO_RECEIVE,
    /**
     * To get the data, or to change it again if this device has been removed from the others
     * and has to join again.
     */
    TO_JOIN
}
