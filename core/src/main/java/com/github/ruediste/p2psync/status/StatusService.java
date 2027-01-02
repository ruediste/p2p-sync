package com.github.ruediste.p2psync.status;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.device.DeviceNetwork;
import com.github.ruediste.p2psync.identity.DeviceId;
import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ParticipantId;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.Connection;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.photo.MissingPhotos;
import com.github.ruediste.p2psync.profile.ProfileSyncUnit;
import com.github.ruediste.p2psync.reception.ReceptionOverview;
import com.github.ruediste.p2psync.reception.ReceptionWarning;
import com.github.ruediste.p2psync.status.SyncOverview.DeviceSync;
import com.github.ruediste.p2psync.status.SyncOverview.State;
import com.github.ruediste.p2psync.sync.Participant;
import com.github.ruediste.p2psync.sync.PeerSyncStatus;
import com.github.ruediste.p2psync.sync.SyncAppCtrl;
import com.github.ruediste.p2psync.sync.SyncProblem;

/** Tells whether the data of a profile is safe and up to date on the devices of the user. */
public final class StatusService {
    /**
     * A failure is only worth a hint after this time. Connecting is tried each minute, and works
     * again soon if the other device was just being started or the connection was interrupted.
     */
    private static final Duration FAILING_AFTER = Duration.ofMinutes(2);

    private final Device device;

    public StatusService(Device device) {
        this.device = device;
    }

    /**
     * The devices using the profile, this one first. The others might not have the data
     * yet, see {@link #hasData}. Empty if it is not available on this device yet.
     */
    public List<Participant> devices(ProfileId profile) {
        return device.read(() -> !device.hasProfileSyncUnit(profile) ? List.of()
                : device.profileSyncUnit(profile).participants().stream()
                        .filter(participant -> !participant.removing())
                        .sorted(Comparator.comparing(participant -> !participant.local())).toList());
    }

    /** Whether the application has to be updated to use the data of a profile, or to receive changes. */
    public RequiredUpdate requiredUpdate(ProfileId profile) {
        return requiredUpdate(ProfileSyncUnit.syncUnitId(profile));
    }

    /** Like {@link #requiredUpdate(ProfileId)}, for a folder, an album or the photos. */
    public RequiredUpdate requiredUpdate(FullGuid unitId) {
        var network = device.network();
        // the device lock must not be requested while holding another one
        boolean joinOutdated = network != null && network.syncCtrl != null
                && network.syncCtrl.status(unitId).joinOutdated();
        return device.read(() -> {
            var unit = device.findAnyUnit(unitId);
            if (unit == null || unit.hasLeft())
                return RequiredUpdate.NONE;
            if (unit.isJoining())
                return joinOutdated ? RequiredUpdate.TO_JOIN : RequiredUpdate.NONE;
            if (!unit.isUpdateRequired())
                return RequiredUpdate.NONE;
            return unit.isExcluded() ? RequiredUpdate.TO_JOIN : RequiredUpdate.TO_RECEIVE;
        });
    }

    /**
     * Whether a profile can use a function which requires the given unit version. Nothing is
     * known while the unit is not available on this device, or paused.
     */
    public VersionAvailability versionAvailability(FullGuid unitId, int version, ProfileId profile) {
        return device.read(() -> {
            var unit = device.findAnyUnit(unitId);
            if (unit == null || unit.isJoining() || unit.hasLeft() || unit.isUpdateRequired())
                return VersionAvailability.UNKNOWN;
            if (unit.unitVersion() >= version)
                return new VersionAvailability(true, List.of(), false);
            return new VersionAvailability(false,
                    unit.devicesNotSupporting(version).stream().map(Participant::name).sorted().toList(),
                    unit.canActivateVersion(version, profile));
        });
    }

    /**
     * Whether the device has the data of the profile. Another one is already known
     * while it is downloading it, and could be lost before it has finished.
     */
    public static boolean hasData(Participant participant) {
        return participant.local() || participant.acknowledgedMillis() != 0;
    }

    /**
     * The devices of the user this one is connected to, and the other people whose devices
     * it is connected to. Those which are not known are omitted, such as the devices of
     * strangers in the same network. The network does not have to be running.
     */
    public List<String> connected() {
        var network = device.network();
        if (network == null || network.syncCtrl == null)
            return List.of();
        var result = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        for (Connection connection : network.connections()) {
            var participants = network.syncCtrl.participants(connection.secureSession().getRemoteId());
            // the device lock must not be requested while holding another one
            Set<String> names = device.read(() -> names(connection, participants));
            result.addAll(names);
        }
        return List.copyOf(result);
    }

    /** What is happening at the moment. The network does not have to be running. */
    public SyncOverview syncOverview(ProfileId profile) {
        var devices = devices(profile);
        boolean updateRequired = device.read(() -> device.allUnits()
                .filter(unit -> unit.accessProfiles().contains(profile)).map(unit -> unit.id).toList()).stream()
                .anyMatch(unit -> requiredUpdate(unit) != RequiredUpdate.NONE);
        var reception = device.reception.overview(profile, System.currentTimeMillis());
        var photos = device.missingPhotos.missing(profile);
        var warnings = warnings(reception, photos);
        var network = device.network();
        if (network == null || network.syncCtrl == null)
            return new SyncOverview(updateRequired ? State.UPDATE_REQUIRED : State.NOT_CONNECTED,
                    devices.stream().map(other -> new DeviceSync(other, other.local(), null,
                            reception.device(other.id()), photos.get(other.id()))).toList(),
                    List.of(), null, List.of(), 0, List.of(), warnings);

        var peers = network.syncCtrl.peerStatus();
        var connected = new HashMap<PeerId, Connection>();
        network.connections().forEach(connection -> connected.put(connection.secureSession().getRemoteId(), connection));
        var photoTransfer = network.photos.transfer();
        var transfers = new ArrayList<SyncOverview.Transfer>();
        var connectedDevices = new HashSet<ParticipantId>();
        var problems = new HashMap<ParticipantId, SyncProblem>();
        var unknownProblems = new ArrayList<SyncProblem>();
        var others = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        int unknown = 0;
        var ownPeers = ownPeers(profile, devices, peers);
        for (var entry : peers.entrySet()) {
            var peer = entry.getKey();
            var status = entry.getValue();
            var problem = problem(network, peer, status);
            var own = ownPeers.get(peer);
            if (own != null) {
                ParticipantId id = own.id();
                if (connected.containsKey(peer))
                    connectedDevices.add(id);
                if (problem != null)
                    problems.put(id, problem);
                if (status.transfer() != null)
                    device.read(() -> Optional.ofNullable(device.findAnyUnit(status.unit()))).ifPresent(
                            unit -> transfers.add(new SyncOverview.Transfer(unit.type, own.name(),
                                    status.transfer().bytes())));
                photoTransfer.filter(transfer -> transfer.peer().equals(peer)).ifPresent(transfer -> transfers
                        .add(new SyncOverview.Transfer(null, own.name(), transfer.bytes())));
                continue;
            }
            Set<String> names = !connected.containsKey(peer) ? Set.of()
                    : device.read(() -> names(connected.get(peer), status.participants()));
            others.addAll(names);
            if (names.isEmpty()) {
                if (connected.containsKey(peer))
                    unknown++;
                if (problem != null && status.participants().isEmpty())
                    unknownProblems.add(problem);
            }
        }
        var deviceSyncs = devices.stream().map(other -> new DeviceSync(other,
                other.local() || connectedDevices.contains(other.id()), problems.get(other.id()),
                reception.device(other.id()), photos.get(other.id()))).toList();
        State state = updateRequired ? State.UPDATE_REQUIRED
                : !transfers.isEmpty() ? State.SYNCHRONIZING
                        : !problems.isEmpty() ? State.PROBLEM
                                : !connectedDevices.isEmpty() ? State.CONNECTED : State.NOT_CONNECTED;
        return new SyncOverview(state, deviceSyncs, transfers, network.syncCtrl.status(profile).lastCompleted(),
                List.copyOf(others), unknown, unknownProblems, warnings);
    }

    /**
     * Which of the peers in the network are devices of the user. Also known if a peer has not
     * answered since the start.
     *
     * @param devices see {@link #devices}
     * @param peers   see {@link SyncAppCtrl#peerStatus}
     */
    private Map<PeerId, Participant> ownPeers(ProfileId profile, List<Participant> devices,
            Map<PeerId, PeerSyncStatus> peers) {
        var deviceIds = device.read(() -> {
            var result = new HashMap<DeviceId, ParticipantId>();
            var unit = device.findProfileSyncUnit(profile);
            if (unit != null)
                unit.devices.all().forEach((id, units) -> result.put(units.deviceId(), id));
            return result;
        });
        var result = new HashMap<PeerId, Participant>();
        peers.forEach((peer, status) -> {
            var key = peer.publicKey();
            var participant = Optional.ofNullable(status.participants().get(ProfileSyncUnit.syncUnitId(profile)))
                    .orElse(key == null ? null : deviceIds.get(DeviceId.fromPublicKey(key)));
            devices.stream().filter(other -> other.id().equals(participant)).findFirst()
                    .ifPresent(own -> result.put(peer, own));
        });
        return result;
    }

    /** {@code null} if there is none. */
    private static SyncProblem problem(DeviceNetwork network, PeerId peer, PeerSyncStatus status) {
        return status.problem() != null ? status.problem() : network.photos.problem(peer);
    }

    /** The device of the user with which synchronizing has been failing for the longest time. */
    private Optional<StatusHint> syncFailing(ProfileId profile, List<Participant> devices, long nowMillis) {
        var network = device.network();
        if (network == null || network.syncCtrl == null)
            return Optional.empty();
        var latest = Instant.ofEpochMilli(nowMillis).minus(FAILING_AFTER);
        var peers = network.syncCtrl.peerStatus();
        StatusHint.SyncFailing result = null;
        for (var own : ownPeers(profile, devices, peers).entrySet()) {
            var problem = problem(network, own.getKey(), peers.get(own.getKey()));
            if (problem != null && !problem.since().isAfter(latest)
                    && (result == null || problem.since().isBefore(result.problem().since())))
                result = new StatusHint.SyncFailing(own.getValue().name(), problem);
        }
        return Optional.ofNullable(result);
    }

    private Set<String> names(Connection connection, Map<FullGuid, ParticipantId> participants) {
        var units = device.profileSyncUnits().filter(unit -> !unit.isJoining()).toList();
        for (var unit : units) {
            var own = unit.participants().stream().filter(other -> other.id().equals(participants.get(unit.id)))
                    .findFirst();
            if (own.isPresent())
                return Set.of(own.get().name());
        }
        var proofs = device.network() == null ? null : device.network().profileProofs;
        var names = new HashSet<String>();
        for (var unit : units) {
            for (var contact : unit.contacts.list()) {
                if (proofs != null && contact.profileId() != null && proofs.isProven(connection, contact.profileId()))
                    names.add(contact.displayName());
            }
        }
        return names;
    }

    /**
     * The most important hint, if there is something to know or to do.
     *
     * @param connected whether the device is connected to a network which can be used
     * @param permitted whether messages can arrive while the app is not open
     */
    public Optional<StatusHint> hint(ProfileId profile, boolean connected, boolean permitted, long nowMillis) {
        var update = requiredUpdate(profile);
        if (update != RequiredUpdate.NONE)
            return Optional.of(new StatusHint.UpdateRequired(update));
        if (!connected)
            return Optional.of(new StatusHint.NoNetwork());
        if (!permitted)
            return Optional.of(new StatusHint.MissingPermission());
        var devices = devices(profile);
        // can be the reason for the next ones
        var failing = syncFailing(profile, devices, nowMillis);
        if (failing.isPresent())
            return failing;
        if (!devices.isEmpty() && devices.stream().filter(StatusService::hasData).count() == 1)
            return Optional.of(new StatusHint.SingleDevice());
        return warnings(device.reception.overview(profile, nowMillis), device.missingPhotos.missing(profile))
                .stream().findFirst().map(StatusHint.MissingChanges::new);
    }

    /** The earliest one first. */
    public static List<ReceptionWarning> warnings(ReceptionOverview reception,
            Map<ParticipantId, MissingPhotos> photos) {
        var result = new ArrayList<>(reception.warnings());
        if (reception.warningDays() > 0) {
            for (var other : reception.devices()) {
                var missing = photos.get(other.id());
                if (missing != null && missing.overdue() > 0)
                    result.add(new ReceptionWarning.MissingFiles(other.name(), other.local(), missing.overdue(),
                            missing.reason(), missing.since()));
            }
        }
        result.sort(Comparator.comparing(ReceptionWarning::since));
        return result;
    }
}
