package com.github.ruediste.p2psync.status;

/**
 * Something the user should know or do, shown on a single line on the main pages. See
 * the UX concept.
 */
public sealed interface StatusHint {
    /**
     * The application has to be updated, see {@link StatusService#requiredUpdate}.
     *
     * @param update not {@link RequiredUpdate#NONE}
     */
    record UpdateRequired(RequiredUpdate update) implements StatusHint {
    }

    /** New messages arrive as soon as there is a connection. */
    record NoNetwork() implements StatusHint {
    }

    /** Messages only arrive while the app is open. */
    record MissingPermission() implements StatusHint {
    }

    /** The data is lost if this device breaks. */
    record SingleDevice() implements StatusHint {
    }

    /**
     * Another device has not received the latest changes for a while.
     *
     * @param upToDateMillis when it last had all changes
     */
    record OutdatedDevice(String name, long upToDateMillis) implements StatusHint {
    }
}
