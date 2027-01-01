package com.github.ruediste.p2psync.storage;

/**
 * The data has been written by a later version of the application, for example because it has
 * been downgraded. The application has to be updated to open it. Nothing has been changed.
 */
public final class NewerVersionException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /** @param what the part of the data whose version is not supported, such as "file format" */
    public NewerVersionException(String what, long version, long supported) {
        super("The data has been saved by a newer version of the app. Update the app to open it. (" + what + " "
                + version + ", supported up to " + supported + ")");
    }
}
