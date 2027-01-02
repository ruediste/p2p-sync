package com.github.ruediste.p2psync.reception;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.proto.Reception.ReceivedUntilProto;
import com.github.ruediste.p2psync.proto.Reception.ReceptionTableProto;
import com.github.ruediste.p2psync.sync.OperationBasedSyncUnit;

/**
 * Keeps the {@link ReceptionTables} of the profiles up to date. The device lock must not be held
 * when calling this service, unless noted otherwise.
 */
public final class ReceptionService {
    private static final Logger LOG = LoggerFactory.getLogger(ReceptionService.class);

    private final Device device;

    public ReceptionService(Device device) {
        this.device = device;
    }

    // ------------------------------------------------------------------
    // Transfer of a unit
    // ------------------------------------------------------------------

    /**
     * What to send together with the operations of a unit. The caller holds the device lock,
     * also while reading the received clocks.
     *
     * @param proven the profiles the other device has proven. Nothing is sent to others, as the
     *               members of a folder must not know which participants are the same device
     */
    public List<ReceivedUntilProto> localRows(OperationBasedSyncUnit<?> unit, Collection<ProfileId> proven) {
        var result = new ArrayList<ReceivedUntilProto>();
        for (var profile : proven) {
            var profileUnit = device.findWritableProfileSyncUnit(profile);
            if (profileUnit == null)
                continue;
            var row = profileUnit.reception.localRow(unit.id, unit.participantId, System.currentTimeMillis());
            if (row.getEntriesCount() > 0)
                result.add(row);
        }
        return result;
    }

    /**
     * Has to be called after a transfer which was completed, thus everything the other device
     * had at the start has been received.
     *
     * @param rows   see {@link #localRows}, of the other device. Malformed ones are ignored
     * @param proven the profiles the other device has proven
     */
    public void received(OperationBasedSyncUnit<?> unit, List<ReceivedUntilProto> rows, Collection<ProfileId> proven) {
        for (var row : rows) {
            try {
                var profile = ProfileId.fromProto(row.getProfileId());
                if (proven.contains(profile))
                    withUnit(profile, profileUnit -> {
                        profileUnit.reception.received(unit.id, unit.participantId, row);
                        return true;
                    });
            } catch (IllegalArgumentException e) {
                LOG.debug("Malformed row", e);
            }
        }
    }

    // ------------------------------------------------------------------
    // Exchange
    // ------------------------------------------------------------------

    /**
     * Exchanges the tables of all profiles hosted by both devices. A failure is only logged, as
     * the tables are exchanged regularly.
     */
    public void exchange(Connection connection, ProfileProofProtocol profileProofs, ReceptionProtocol protocol) {
        try {
            var profiles = device.read(() -> device.profileSyncUnits().filter(unit -> !unit.isExcluded())
                    .map(unit -> unit.owner).toList());
            for (var profile : profileProofs.hostedProfiles(connection, profiles))
                merge(profile, protocol.exchange(connection, profile, tables(profile)));
        } catch (RuntimeException e) {
            LOG.debug("Exchanging the tables failed", e);
        }
    }

    boolean isAvailable(ProfileId profile) {
        return withUnit(profile, unit -> true) != null;
    }

    private List<ReceptionTableProto> tables(ProfileId profile) {
        return Objects.requireNonNullElse(withUnit(profile, unit -> {
            unit.reception.updateLocal(System.currentTimeMillis());
            return unit.reception.all();
        }), List.of());
    }

    /**
     * Adds what another device knows.
     *
     * @return everything known to this device afterwards
     */
    List<ReceptionTableProto> merge(ProfileId profile, List<ReceptionTableProto> tables) {
        try {
            withUnit(profile, unit -> {
                unit.reception.merge(tables);
                return true;
            });
        } catch (IllegalArgumentException e) {
            LOG.debug("Malformed tables", e);
        }
        return tables(profile);
    }

    /** Returns {@code null} if the profile is not available on this device (anymore). */
    private <T> T withUnit(ProfileId profile, Function<ProfileSyncUnit, T> action) {
        return device.read(() -> {
            var unit = device.findWritableProfileSyncUnit(profile);
            return unit == null ? null : action.apply(unit);
        });
    }

    // ------------------------------------------------------------------
    // Storage
    // ------------------------------------------------------------------

    /** Writes the changes of the tables. Does nothing if there are none. */
    public void write() {
        if (device.haltedBy() != null || device.isClosed()
                || !device.read(() -> device.profileSyncUnits().anyMatch(unit -> unit.reception.isModified())))
            return;
        device.modifySilently(() -> {
            device.profileSyncUnits().forEach(unit -> unit.reception.write());
            return null;
        });
    }
}
