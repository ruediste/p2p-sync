package com.github.ruediste.p2psync.sync;

import java.util.Set;

import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;

/**
 * A device taking part in a sync unit, as shown to the user.
 *
 * @param name               the name of the device
 * @param profiles           the profiles of the device which take part in the unit
 * @param local              whether it is this device
 * @param removing           whether it has been removed, but not all devices have
 *                           confirmed it yet
 * @param acknowledgedMillis when the device last acknowledged changes of others,
 *                           0 if never
 * @param behind             whether the device has not acknowledged the latest
 *                           changes yet. The space of deleted content cannot be
 *                           reused before.
 * @param outdated           whether another device supports a later unit version
 */
public record Participant(ParticipantId id, String name, Set<ProfileId> profiles, boolean local, boolean removing,
        long acknowledgedMillis,
        boolean behind, boolean outdated) {
}
