package com.github.ruediste.p2psync.status;

/**
 * What somebody could do next after starting to use the application. In the order of the key tasks,
 * the most important one first.
 */
public enum Suggestion {
    /** The data is only on this device. */
    ADD_DEVICE,
    /** There is nobody to write to. */
    ADD_CONTACT,
    /** There is a contact, but no conversation yet. */
    WRITE_MESSAGE,
    /** There is no folder. Also useful without contacts, for the own devices. */
    ADD_FOLDER,
    /** There is no photo in the library, and the backup of this device is off. */
    BACK_UP_PHOTOS
}
