package com.github.ruediste.p2psync.status;

import com.github.ruediste.p2psync.reception.ReceptionWarning;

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

    /** A device has been missing changes or photos for too long. */
    record MissingChanges(ReceptionWarning warning) implements StatusHint {
    }
}
