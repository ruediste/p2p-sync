package com.github.ruediste.p2psync.device;

/**
 * Thrown when accessing a device which was halted, see {@link Device#haltedBy()}.
 * The cause is the error which occurred.
 */
public class DeviceHaltedException extends IllegalStateException {
    DeviceHaltedException(Throwable cause) {
        super("The device stopped working because of an error, restart the application: " + cause, cause);
    }
}
