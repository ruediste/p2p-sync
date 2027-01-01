package com.github.ruediste.p2psync.status;

import java.util.List;

/**
 * Whether a function can be used which requires a later unit version, see
 * {@code doc/core-concepts.md#versions}.
 *
 * @param available   whether the version is active
 * @param outdated    the names of the devices which have to be updated before, including those of
 *                    other people. They do not receive changes anymore if the version is activated
 *                    nevertheless
 * @param canActivate whether the profile may activate the version without waiting for them
 */
public record VersionAvailability(boolean available, List<String> outdated, boolean canActivate) {
    static final VersionAvailability UNKNOWN = new VersionAvailability(false, List.of(), false);
}
