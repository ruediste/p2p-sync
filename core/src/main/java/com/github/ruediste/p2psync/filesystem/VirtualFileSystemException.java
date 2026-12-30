package com.github.ruediste.p2psync.filesystem;

/** Tells an application why an access to the file system failed. */
public final class VirtualFileSystemException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    /** The error codes of Linux. */
    public enum Error {
        NOT_PERMITTED(1),
        NOT_FOUND(2),
        IO(5),
        BAD_HANDLE(9),
        ACCESS_DENIED(13),
        EXISTS(17),
        OTHER_FILE_SYSTEM(18),
        NOT_A_DIRECTORY(20),
        IS_A_DIRECTORY(21),
        INVALID(22),
        FILE_TOO_LARGE(27),
        NAME_TOO_LONG(36),
        NOT_EMPTY(39),
        /** The file has been deleted while it was open. */
        STALE(116);

        public final int code;

        Error(int code) {
            this.code = code;
        }
    }

    public final Error error;

    public VirtualFileSystemException(Error error) {
        super(error.name(), null, false, false);
        this.error = error;
    }
}
