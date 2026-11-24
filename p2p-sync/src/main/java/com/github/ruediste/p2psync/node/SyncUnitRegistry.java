package com.github.ruediste.p2psync.node;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;
import com.github.ruediste.p2psync.libp2p.crypto.PubKey;
import com.github.ruediste.p2psync.proto.Sync;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.syncunit.OperationId;
import com.github.ruediste.p2psync.syncunit.PartialOperationStore;
import com.github.ruediste.p2psync.syncunit.SyncUnit;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitHost;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;
import com.github.ruediste.p2psync.syncunit.SyncUnitOperationTransfer;
import com.github.ruediste.p2psync.syncunit.UnitRootStore;
import com.github.ruediste.p2psync.syncunit.messagechannel.MessageChannelUnit;
import com.github.ruediste.p2psync.syncunit.sharedfolder.SharedFolderUnit;
import com.github.ruediste.p2psync.syncunit.todolist.TodoListUnit;
import com.github.ruediste.p2psync.syncunit.user.HomeUnit;
import com.github.ruediste.p2psync.syncunit.user.UserUnit;
import com.google.protobuf.ByteString;

/**
 * The {@link SyncUnit}s hosted by a node, and the protocol that exchanges them
 * with other nodes: creating and finding units, joining an invitation,
 * synchronizing with a peer and answering the requests of peers.
 *
 * <p>
 * The units themselves hold the operations and the typed content API; the
 * registry holds what spans units and nodes. It guards its state with the
 * monitor of the node. The methods running on a <em>sibling</em> node of the same
 * in-process network ({@link #receiveInvitation}, {@link #install},
 * {@link #drop}) do not take the monitor of that node, only
 * {@link Node#persistState()} does, as before the extraction of the registry:
 * holding the monitors of two nodes would risk a deadlock.
 */
public final class SyncUnitRegistry {
    static final int COUNTER_HANDLE_ID = 3;
    private static final int BYTE_BUDGET = 1_000_000;

    /** What a user sees of a unit in a list of units. */
    public record Status(SyncUnitId id, SyncUnitAuthorization.Type type, SyncUnitAuthorization.Role role,
            boolean pendingInvitation, int memberCount, int pendingInvitationCount) {
    }

    /** The peer does not host the unit. */
    static final class UnknownSyncUnitException extends IllegalArgumentException {
        UnknownSyncUnitException(String message) {
            super(message);
        }
    }

    /** The peer found that this node's users are no longer members of the unit. */
    static final class SyncUnitRevokedException extends IllegalArgumentException {
        SyncUnitRevokedException(String message) {
            super(message);
        }
    }

    /** One unit to synchronize with one peer. */
    record PeerSync(SyncUnitId unitId, PeerId peerId) {
    }

    private record RemoteResult(SyncUnit unit, boolean revoked) {
    }

    private final Node node;
    private final DataStorage.RootLongHandle counter;
    private final Map<SyncUnitId, SyncUnit> units = new HashMap<>();
    private final UnitHost host = new UnitHost();

    SyncUnitRegistry(Node node) {
        this.node = node;
        counter = node.dataStorage.getRootLongHandle(COUNTER_HANDLE_ID);
    }

    /** Registers the counter handle on a storage opened for inspection only. */
    static void registerStorageCheckHandles(DataStorage storage) {
        storage.getRootLongHandle(COUNTER_HANDLE_ID);
    }

    /** What a unit may ask of the node that hosts it. */
    private final class UnitHost implements SyncUnitHost {
        @Override
        public Object lock() {
            return node;
        }

        @Override
        public DataStorage dataStorage() {
            return node.dataStorage;
        }

        @Override
        public UnitRootStore unitRoots() {
            return node.unitRoots();
        }

        @Override
        public NodeId nodeId() {
            return node.nodeId();
        }

        @Override
        public boolean hostsUser(UserId userId) {
            return node.hostsUser(userId);
        }

        @Override
        public PrivKey userKey(UserId userId) {
            return node.requireConfiguredUser(userId).userKey;
        }

        @Override
        public void persistState() {
            node.persistState();
        }

        @Override
        public void observeClock(long clock) {
            node.observeClock(clock);
        }

        @Override
        public void membershipChanged(SyncUnit unit, Membership change, UserId subject) {
            onMembershipChanged(unit, change, subject);
        }
    }

    SyncUnitHost host() {
        return host;
    }

    // ---- finding units ----

    public boolean hosts(SyncUnitId id) {
        synchronized (node) {
            return units.containsKey(id);
        }
    }

    /**
     * @throws IllegalArgumentException if this node does not host the unit
     */
    public SyncUnit get(SyncUnitId id) {
        synchronized (node) {
            return require(id);
        }
    }

    public SharedFolderUnit sharedFolder(SyncUnitId id) {
        return typed(id, SyncUnitAuthorization.Type.SHARED_FOLDER, SharedFolderUnit.class);
    }

    public TodoListUnit todoList(SyncUnitId id) {
        return typed(id, SyncUnitAuthorization.Type.TODO_LIST, TodoListUnit.class);
    }

    public MessageChannelUnit messageChannel(SyncUnitId id) {
        return typed(id, SyncUnitAuthorization.Type.MESSAGE_CHANNEL, MessageChannelUnit.class);
    }

    private <T extends SyncUnit> T typed(SyncUnitId id, SyncUnitAuthorization.Type type, Class<T> unitClass) {
        synchronized (node) {
            var unit = require(id);
            if (unit.type != type)
                throw new IllegalArgumentException("Expected " + type + " SyncUnit, got " + unit.type);
            if (!unitClass.isInstance(unit))
                throw new IllegalArgumentException("The home SyncUnit has no shared-folder API");
            return unitClass.cast(unit);
        }
    }

    /** The hosted unit, or null; the caller holds the node lock or knows it is not needed. */
    SyncUnit find(SyncUnitId id) {
        return units.get(id);
    }

    private SyncUnit require(SyncUnitId id) {
        var unit = units.get(id);
        if (unit == null)
            throw new IllegalArgumentException("Unknown SyncUnit " + id);
        return unit;
    }

    /**
     * The units a user participates in or is invited to, ordered by type and ID.
     * The home unit of a user is not listed.
     */
    public List<Status> list(UserId userId) {
        synchronized (node) {
            var user = node.requireConfiguredUser(userId);
            return units.values().stream()
                    .filter(unit -> !unit.isHome())
                    .filter(unit -> user.participatingSyncUnitIds.contains(unit.id.toString())
                            || unit.authorization().pendingInvitations().containsKey(userId))
                    .map(unit -> new Status(unit.id, unit.type, unit.authorization().members().get(userId),
                            unit.authorization().pendingInvitations().containsKey(userId),
                            unit.authorization().members().size(),
                            unit.authorization().pendingInvitations().size()))
                    .sorted(Comparator.comparing((Status status) -> status.type().ordinal())
                            .thenComparing(status -> status.id().toString()))
                    .toList();
        }
    }

    // ---- creating units ----

    /** Creates a unit owned by a user configured on this node. */
    public SyncUnitId create(UserId creatorId, SyncUnitAuthorization.Type type) {
        synchronized (node) {
            if (type == SyncUnitAuthorization.Type.USER)
                throw new IllegalArgumentException("User SyncUnits are created with createNewUser");
            var creator = node.requireConfiguredUser(creatorId);
            SyncUnitId id;
            do {
                id = newUnitId();
            } while (units.containsKey(id));
            var unit = newUnit(type, false, id, creatorId);
            unit.openPersistent();
            unit.markHosted();
            units.put(id, unit);
            node.recordSyncUnitParticipation(creator, id, true);
            return id;
        }
    }

    SyncUnitId newUnitId() {
        return SyncUnitId.create(node.nodeId(), ++counter.value);
    }

    private SyncUnit newUnit(SyncUnitAuthorization.Type type, boolean home, SyncUnitId id, UserId creator) {
        if (home)
            return new HomeUnit(host, id, creator);
        return switch (type) {
            case USER -> new UserUnit(host, id, creator);
            case SHARED_FOLDER -> new SharedFolderUnit(host, id, creator);
            case TODO_LIST -> new TodoListUnit(host, id, creator);
            case MESSAGE_CHANNEL -> new MessageChannelUnit(host, id, creator);
        };
    }

    private SyncUnit fromProto(Sync.PersistedSyncUnitProto stored) {
        if (stored.getType() < 0 || stored.getType() >= SyncUnitAuthorization.Type.values().length)
            throw new IllegalStateException("Invalid persisted SyncUnit type");
        return newUnit(SyncUnitAuthorization.Type.values()[stored.getType()], stored.getHome(),
                SyncUnitId.fromBytes(stored.getId().toByteArray()),
                UserId.fromBytes(stored.getCreatorUserId().toByteArray()));
    }

    /**
     * Creates an unregistered unit from its metadata. It receives into
     * {@code partials} if given, which stay owned by their unit, and into an empty
     * store otherwise.
     */
    private SyncUnit scratch(Sync.PersistedSyncUnitProto stored, PartialOperationStore partials) {
        var unit = fromProto(stored);
        unit.openScratch(partials != null ? partials : new PartialOperationStore(node.dataStorage));
        unit.loadMetadata(stored);
        return unit;
    }

    /** The unit of a user lives as long as the user and shares its clocks and active node set. */
    void ensureUserUnit(Node.NodeUserData user) {
        var id = user.syncUnitId();
        var unit = units.get(id);
        if (unit == null) {
            unit = new UserUnit(host, id, user.userId());
            unit.openPersistent();
            units.put(id, unit);
        }
        unit.advanceClock(user.clock);
        unit.raiseEntityCounter(user.entityCounter);
        unit.useActiveNodeSet(user.activeNodeSet);
    }

    /** The home unit of a user has an ID, a clock, a counter and a membership of its own. */
    void ensureHomeUnit(Node.NodeUserData user) {
        var id = user.homeSyncUnitId;
        var unit = units.get(id);
        if (unit == null) {
            unit = new HomeUnit(host, id, user.userId());
            unit.openPersistent();
            // The same nodes host the home of the user, so the unit starts as a copy of the user's state.
            unit.useActiveNodeSet(user.activeNodeSet.copy());
            unit.advanceClock(user.clock);
            units.put(id, unit);
        }
        unit.raiseEntityCounter(user.entityCounter);
    }

    // ---- persistence ----

    /** Loads the units of the persisted node state, replaying their operations. */
    void restore(List<Sync.PersistedSyncUnitProto> stored) {
        for (var storedUnit : stored) {
            var unit = fromProto(storedUnit);
            unit.loadMetadata(storedUnit);
            if (units.putIfAbsent(unit.id, unit) != null)
                throw new IllegalStateException("Duplicate persisted SyncUnit ID");
            unit.openPersistent();
        }
    }

    /** Writes the roots of the trees of all units into the root store, so that the next commit keeps them. */
    void registerRoots() {
        units.values().forEach(SyncUnit::registerRoots);
    }

    void addMetadata(Sync.NodeStateProto.Builder state) {
        units.values().forEach(unit -> state.addSyncUnits(unit.toProto()));
    }

    // ---- reacting to membership changes ----

    private void onMembershipChanged(SyncUnit unit, SyncUnitHost.Membership change, UserId subject) {
        switch (change) {
            case INVITED -> {
                for (var peer : peersHosting(subject))
                    peer.syncUnits().receiveInvitation(unit);
            }
            case ACCEPTED -> {
                var user = node.users.get(subject);
                if (user != null)
                    node.recordSyncUnitParticipation(user, unit.id, true);
                node.persistState();
                for (var peer : peersHosting(subject))
                    peer.syncUnits().install(unit, true, false);
            }
            case REMOVED -> {
                var user = node.users.get(subject);
                if (user != null)
                    node.recordSyncUnitParticipation(user, unit.id, false);
                node.persistState();
                for (var peer : peersHosting(subject)) {
                    peer.recordSyncUnitParticipation(peer.users.get(subject), unit.id, false);
                    peer.syncUnits().drop(unit.id);
                    peer.persistState();
                }
            }
        }
    }

    /** The other nodes of the in-process network that host a user. */
    private List<Node> peersHosting(UserId userId) {
        return node.network.nodes.values().stream()
                .filter(peer -> peer != node && peer.users.containsKey(userId))
                .toList();
    }

    /** Stores a copy of the authorization operations of an invitation, unless the unit is hosted already. */
    void receiveInvitation(SyncUnit source) {
        if (units.containsKey(source.id))
            return;
        var invitation = source.copyTo(host, false, false);
        units.put(invitation.id, invitation);
        node.persistState();
    }

    /**
     * Replaces the unit by a copy of {@code source} made in the storage of this
     * node, which becomes an active node of the unit and a participant for each of
     * its users that are members.
     */
    SyncUnit install(SyncUnit source, boolean includeContent, boolean sharePartials) {
        var copy = source.copyTo(host, includeContent, sharePartials);
        copy.markHosted();
        units.put(copy.id, copy);
        addParticipation(copy);
        node.persistState();
        return copy;
    }

    /** Stops hosting a unit and releases its storage with the next commit. */
    void drop(SyncUnitId id) {
        var removed = units.remove(id);
        if (removed != null)
            removed.dispose();
    }

    private void addParticipation(SyncUnit unit) {
        for (var user : node.users.values())
            if (unit.authorization().members().containsKey(user.userId()))
                user.participatingSyncUnitIds.add(unit.id.toString());
    }

    /**
     * Merges the state another node has of a unit into the hosted unit, which is
     * installed first if it was not hosted yet.
     */
    void merge(SyncUnit incoming, NodeId senderNodeId) {
        var local = units.get(incoming.id);
        if (local == null) {
            install(incoming, false, false);
            local = require(incoming.id);
        }
        local.mergeFrom(incoming, senderNodeId);
        local.markHosted();
        addParticipation(local);
        node.persistState();
    }

    // ---- joining an invitation ----

    /**
     * Accepts a pending invitation by probing the known peers for a node that
     * hosts it.
     */
    public void join(SyncUnitId id, UserId inviteeId) {
        synchronized (node) {
            node.requireConfiguredUser(inviteeId);
        }
        RuntimeException lastFailure = null;
        for (var peer : List.copyOf(node.network.nodes.values())) {
            if (peer == node || !peer.syncUnits().hosts(id))
                continue;
            try {
                join(peer.peerId, id, inviteeId);
                return;
            } catch (RuntimeException error) {
                lastFailure = error;
            }
        }
        for (PeerId candidate : node.remotePeerCandidates()) {
            try {
                join(candidate, id, inviteeId);
                return;
            } catch (RuntimeException error) {
                lastFailure = error;
            }
        }
        // A single node has no peer to probe, so accept an invitation it hosts
        // itself. This also covers a locally replicated invitation when all
        // remote candidates are unreachable.
        if (hosts(id)) {
            try {
                joinLocal(node, id, inviteeId);
                return;
            } catch (RuntimeException error) {
                lastFailure = error;
            }
        }
        var error = new IllegalArgumentException("No known peer hosts this SyncUnit invitation");
        if (lastFailure != null)
            error.addSuppressed(lastFailure);
        throw error;
    }

    /** Accepts a pending invitation hosted by the given peer and synchronizes the unit from it. */
    public void join(PeerId sourcePeerId, SyncUnitId id, UserId inviteeId) {
        var source = node.network.nodes.get(sourcePeerId);
        synchronized (node) {
            node.requireConfiguredUser(inviteeId);
        }
        if (source != null) {
            synchronized (node) {
                joinLocal(source, id, inviteeId);
            }
            return;
        }
        SyncUnit sourceUnit = null;
        Sync.RemoteSyncResponseProto response;
        do {
            Sync.RemoteSyncRequestProto request;
            synchronized (node) {
                request = buildRemoteRequest(id, inviteeId, sourceUnit, null);
            }
            response = node.exchangeRemote(sourcePeerId, request);
            synchronized (node) {
                var result = applyRemoteResponse(response, sourceUnit);
                sourceUnit = result.unit();
                if (sourceUnit == null)
                    throw new UnknownSyncUnitException("Remote peer does not host an invitation to this SyncUnit");
            }
        } while (response.hasSyncUnitOperationTransfer());
        synchronized (node) {
            // The unit received from the peer becomes the hosted unit
            units.putIfAbsent(id, sourceUnit);
            var localUnit = require(id);
            if (!localUnit.authorization().pendingInvitations().containsKey(inviteeId))
                throw new IllegalArgumentException("User has no pending invitation to this SyncUnit");
            localUnit.advanceClock(sourceUnit.lastOperationClock());
            node.observeClock(sourceUnit.lastOperationClock());
            localUnit.acceptInvitation(inviteeId);
        }
        syncFrom(sourcePeerId, id);
    }

    private void joinLocal(Node source, SyncUnitId id, UserId inviteeId) {
        var sourceUnit = source.syncUnits().require(id);
        receiveInvitation(sourceUnit);
        var localUnit = require(id);
        if (!localUnit.authorization().pendingInvitations().containsKey(inviteeId))
            throw new IllegalArgumentException("User has no pending invitation to this SyncUnit");
        localUnit.advanceClock(sourceUnit.lastOperationClock());
        node.observeClock(sourceUnit.lastOperationClock());
        localUnit.acceptInvitation(inviteeId);
        merge(sourceUnit, source.nodeId());
    }

    // ---- synchronizing with a peer ----

    /** Synchronizes a hosted unit with a peer: operations are exchanged in both directions. */
    public void syncFrom(PeerId sourcePeerId, SyncUnitId id) {
        var source = node.network.nodes.get(sourcePeerId);
        if (source != null) {
            synchronized (node) {
                syncLocal(source, id);
            }
            return;
        }
        OperationId sentThrough = null;
        OperationId sendingId = null;
        String sendingClockKey = null;
        int sendingOffset = 0;
        Map<String, Long> peerClocks = Map.of();
        boolean more;
        do {
            Sync.RemoteSyncRequestProto request;
            SyncUnit update;
            UserId localMember;
            SyncUnitOperationTransfer outgoingTransfer;
            String outgoingClockKey;
            synchronized (node) {
                update = require(id);
                localMember = localMemberId(update);
                if (sendingId == null) {
                    var next = update.nextOperationToSend(sentThrough, peerClocks);
                    if (next != null) {
                        sendingId = next.id;
                        sendingClockKey = (next.authorization == null ? "c:" : "a:") + next.id.nodeKey;
                    }
                }
                outgoingTransfer = sendingId == null ? null
                        : update.createTransfer(sendingId, sendingOffset, BYTE_BUDGET);
                outgoingClockKey = sendingClockKey;
                request = buildRemoteRequest(id, localMember, update, outgoingTransfer);
            }
            var response = node.exchangeRemote(sourcePeerId, request);
            synchronized (node) {
                applyRemoteResponseAndMerge(sourcePeerId, id, response, update, localMember);
            }
            peerClocks = response.getSyncUnitOperationClockList().stream()
                    .collect(Collectors.toMap(Sync.OperationClockProto::getNodeId,
                            Sync.OperationClockProto::getClock, Math::max));
            if (outgoingTransfer != null) {
                if (peerClocks.getOrDefault(outgoingClockKey, 0L) >= outgoingTransfer.id.clock) {
                    sentThrough = outgoingTransfer.id;
                    sendingId = null;
                    sendingClockKey = null;
                    sendingOffset = 0;
                } else if (outgoingTransfer.complete) {
                    throw new IllegalStateException("Remote peer did not retain a complete SyncUnit operation");
                } else {
                    sendingOffset += outgoingTransfer.bytes.length;
                }
            }
            more = outgoingTransfer != null || response.hasSyncUnitOperationTransfer();
        } while (more);
    }

    private void syncLocal(Node source, SyncUnitId id) {
        var unit = require(id);
        var localMember = localMemberId(unit);
        if (!unit.authorization().members().containsKey(localMember))
            throw new IllegalArgumentException("No configured user participates in this SyncUnit");
        var sourceUnit = source.syncUnits().find(id);
        if (sourceUnit == null)
            throw new UnknownSyncUnitException("Peer does not host this SyncUnit");
        merge(sourceUnit, source.nodeId());
        unit.updateLeaving();
    }

    private UserId localMemberId(SyncUnit unit) {
        return node.users.values().stream()
                .filter(user -> unit.authorization().members().containsKey(user.userId()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException(
                        "No configured user participates in this SyncUnit"))
                .userId();
    }

    private void applyRemoteResponseAndMerge(PeerId sourcePeerId, SyncUnitId id,
            Sync.RemoteSyncResponseProto response, SyncUnit update, UserId localMember) {
        var result = applyRemoteResponse(response, update);
        if (result.revoked()) {
            drop(id);
            var localUser = node.users.get(localMember);
            if (localUser != null)
                node.recordSyncUnitParticipation(localUser, id, false);
            node.persistState();
            throw new SyncUnitRevokedException("SyncUnit membership was revoked");
        }
        if (result.unit() == null)
            throw new UnknownSyncUnitException("Remote peer does not host this SyncUnit");
        merge(result.unit(), node.nodeIdFor(sourcePeerId));
        var localUnit = require(id);
        for (var partial : localUnit.partials().partials())
            if (localUnit.hasOperation(partial.id()))
                localUnit.partials().remove(partial.id());
        localUnit.updateLeaving();
        node.persistState();
    }

    private Sync.RemoteSyncRequestProto buildRemoteRequest(SyncUnitId id, UserId requesterId, SyncUnit update,
            SyncUnitOperationTransfer outgoingTransfer) {
        var requester = node.requireConfiguredUser(requesterId);
        var request = Sync.RemoteSyncRequestProto.newBuilder()
                .setSyncUnitId(ByteString.copyFrom(id.bytes()))
                .setRequesterUserPublicKey(ByteString.copyFrom(requester.userKey.publicKey().bytes()))
                .setByteBudget(BYTE_BUDGET);
        if (update != null) {
            request.setSyncUnitUpdate(update.toProto());
            for (var clock : update.maxOperationClocks().entrySet())
                request.addFromClock(Sync.OperationClockProto.newBuilder()
                        .setNodeId(clock.getKey()).setClock(clock.getValue()));
            for (var partial : update.partials().partials())
                request.addSyncUnitOperationOffsets(Sync.SyncUnitOperationOffsetProto.newBuilder()
                        .setNodeId(partial.id().nodeId.hex())
                        .setLamportClock(partial.id().clock)
                        .setOffset(partial.receivedLength()));
        }
        if (outgoingTransfer != null)
            request.setSyncUnitOperationTransfer(outgoingTransfer.toProto());
        return Node.signRemoteRequest(request.build(), requester.userKey);
    }

    /**
     * Builds the unit the peer answered with, adds the operations of {@code update}
     * (the unit as hosted by this node, or null) and the operation segment of the
     * response. The result is unregistered; it is merged or becomes the hosted unit.
     */
    private RemoteResult applyRemoteResponse(Sync.RemoteSyncResponseProto response, SyncUnit update) {
        SyncUnit unit = response.getSyncUnitFound()
                ? scratch(response.getSyncUnit(), update == null ? null : update.partials())
                : null;
        if (unit != null && update != null)
            unit.absorb(update);
        if (unit != null && response.hasSyncUnitOperationTransfer())
            unit.receiveOperation(SyncUnitOperationTransfer.fromProto(response.getSyncUnitOperationTransfer()));
        return new RemoteResult(unit, response.getSyncUnitRevoked());
    }

    // ---- answering a peer ----

    /**
     * Answers the request of a peer for a unit: merges what the peer sent, then
     * returns the unit's metadata and the next operation segment the peer needs.
     * The caller holds the node lock.
     */
    Sync.RemoteSyncResponseProto handleRemoteRequest(Sync.RemoteSyncRequestProto request, NodeId remoteNodeId) {
        var id = SyncUnitId.fromBytes(request.getSyncUnitId().toByteArray());
        var requesterPublicKey = PubKey.from(request.getRequesterUserPublicKey().toByteArray());
        var requesterId = UserId.fromPublicKey(requesterPublicKey);
        if (!Node.hasValidRequesterSignature(request, requesterPublicKey))
            return Sync.RemoteSyncResponseProto.newBuilder().setNodeClock(node.clock).build();
        var unit = units.get(id);
        if (unit == null)
            return Sync.RemoteSyncResponseProto.newBuilder().setNodeClock(node.clock).build();
        boolean knownMember = unit.authorization().members().containsKey(requesterId);
        boolean invited = unit.authorization().pendingInvitations().containsKey(requesterId);
        if (!knownMember && !invited)
            return Sync.RemoteSyncResponseProto.newBuilder().setNodeClock(node.clock).setSyncUnitRevoked(true)
                    .build();
        if (request.hasSyncUnitUpdate()) {
            try {
                var update = scratch(request.getSyncUnitUpdate(), null);
                if (!update.id.equals(id) || update.type != unit.type || !update.creator.equals(unit.creator))
                    throw new IllegalArgumentException("Remote SyncUnit update metadata does not match");
                merge(update, remoteNodeId);
                unit = units.get(id);
                knownMember = unit.authorization().members().containsKey(requesterId);
            } catch (IllegalArgumentException | IllegalStateException invalidUpdate) {
            }
        }
        if (request.hasSyncUnitOperationTransfer()) {
            var update = unit.copy(false, true);
            var transfer = SyncUnitOperationTransfer.fromProto(request.getSyncUnitOperationTransfer());
            if (!knownMember && !transfer.complete)
                throw new IllegalArgumentException(
                        "Pending SyncUnit invitees may only send complete authorization operations");
            update.receiveOperation(transfer);
            if (transfer.complete)
                merge(update, remoteNodeId);
            else
                node.persistState();
            unit = units.get(id);
            knownMember = unit.authorization().members().containsKey(requesterId);
            invited = unit.authorization().pendingInvitations().containsKey(requesterId);
        }
        var fromClock = new TreeMap<String, Long>();
        request.getFromClockList()
                .forEach(entry -> fromClock.merge(entry.getNodeId(), entry.getClock(), Math::max));
        var operationOffsets = new HashMap<String, Integer>();
        request.getSyncUnitOperationOffsetsList().forEach(
                entry -> operationOffsets.put(entry.getNodeId() + ":" + entry.getLamportClock(),
                        entry.getOffset()));
        int byteBudget = request.getByteBudget() <= 0 ? BYTE_BUDGET : request.getByteBudget();
        var response = Sync.RemoteSyncResponseProto.newBuilder()
                .setNodeClock(node.clock)
                .setSyncUnitFound(true)
                .setSyncUnit(unit.toProto());
        unit.maxOperationClocks().forEach((source, operationClock) -> response.addSyncUnitOperationClock(
                Sync.OperationClockProto.newBuilder().setNodeId(source).setClock(operationClock)));
        if (knownMember || invited) {
            var transfer = knownMember
                    ? unit.serveOperation(fromClock, operationOffsets, byteBudget)
                    : unit.serveAuthorizationForInvite(fromClock, operationOffsets, byteBudget);
            if (transfer != null)
                response.setSyncUnitOperationTransfer(transfer.toProto());
        }
        return response.build();
    }

    // ---- synchronizing with all known peers ----

    /**
     * The units of the users of this node to synchronize with each peer. A unit that
     * knows only this node is bootstrapping and probes every reachable peer to
     * discover the remaining members; once its active node set contains another
     * node, only those nodes are synchronized. The caller holds the node lock.
     */
    List<PeerSync> planPeerSync(Collection<PeerId> peers) {
        var work = new ArrayList<PeerSync>();
        for (var user : node.users.values()) {
            for (String unitIdHex : user.participatingSyncUnitIds) {
                var unitId = SyncUnitId.fromBytes(HexFormat.of().parseHex(unitIdHex));
                var unit = units.get(unitId);
                if (unit == null || unit.type == SyncUnitAuthorization.Type.USER || unit.isHome())
                    continue;
                for (PeerId remotePeerId : peers) {
                    var remoteNodeId = node.nodeIdFor(remotePeerId);
                    if (unit.activeNodeSet().nodes.size() <= 1 || unit.activeNodeSet().nodes.contains(remoteNodeId))
                        work.add(new PeerSync(unitId, remotePeerId));
                }
            }
        }
        return work;
    }

    /** Synchronizes one planned pair; a peer that does not host the unit or revoked it is skipped. */
    void runPeerSync(PeerSync work) {
        Node localPeer = node.network.nodes.get(work.peerId());
        if (localPeer != null && !localPeer.syncUnits().hosts(work.unitId()))
            return;
        try {
            syncFrom(work.peerId(), work.unitId());
        } catch (UnknownSyncUnitException | SyncUnitRevokedException ignored) {
        }
    }
}
