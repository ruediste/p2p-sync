package com.github.ruediste.p2psync.sync;

/** The other device sent something which does not conform to the protocol. */
final class InvalidDataException extends Exception {
    private static final long serialVersionUID = 1L;

    InvalidDataException(String message) {
        super(message);
    }
}
