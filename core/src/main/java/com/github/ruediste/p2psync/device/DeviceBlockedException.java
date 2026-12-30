package com.github.ruediste.p2psync.device;

/**
 * Thrown when accessing a device which was blocked, see {@link Device#blockedBy()}.
 * The cause is the error which occurred.
 */
public class DeviceBlockedException extends IllegalStateException {
    DeviceBlockedException(Throwable cause) {
        super("The device stopped working because of an error, restart the application: " + cause, cause);
    }
}
