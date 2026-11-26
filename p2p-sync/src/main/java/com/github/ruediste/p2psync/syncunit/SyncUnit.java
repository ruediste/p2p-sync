package com.github.ruediste.p2psync.syncunit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Sync;
import com.google.protobuf.ByteString;

/**
 * A replicated collection of signed operations shared by a set of users. The
 * base class holds what every kind of unit has in common: the log of
 * authorization and content operations, the membership derived from it, the
 * transfer of operations between nodes and the persistence of all of that. A
 * subclass gives the content operations their meaning: it says which kinds it
 * accepts, how they are applied and which typed API it offers.
 *
 * <p>
 * Neither the log nor the unfinished transfers are held in memory: both live in
 * B-trees of the node data file. A unit only keeps small metadata (clock,
 * counters, the active node set and the authorization state derived from the
 * log). All methods expect the {@linkplain SyncUnitHost#lock() node lock}; the
 * methods taking user input acquire it themselves.
 */
// todo: the SyncUnit should define the contract of a sync unit. Shared logic
// should be moved into helper methods, or to classes managing the sync units.
public abstract class SyncUnit {
    /** A member, or a user with a pending invitation, of a unit. */
    public record MemberStatus(UserId userId, SyncUnitAuthorization.Role role, boolean pendingInvitation) {
    }

    /**
     * Receives the content operations accepted while the log is replayed, to
     * rebuild derived state. The result replaces the previous one only if the
     * whole log is accepted.
     */
    protected interface ContentReplay {
        void accept(OperationId id, SyncUnitContentOperation content);

        void commit();
    }

    protected final SyncUnitHost host;
    public final SyncUnitId id;
    public final SyncUnitAuthorization.Type type;
    public final UserId creator;

    private OperationTree operationTree;
    /**
     * Unfinished incoming operations; a unit and its scratch copies may share one
     * store, see {@link #copyTo}.
     */
    private PartialOperationStore partials;
    private long clock;
    private long entityCounter;
    private ActiveNodeSet activeNodeSet = new ActiveNodeSet();
    private SyncUnitAuthorization.State authorization;

    protected SyncUnit(SyncUnitHost host, SyncUnitId id, SyncUnitAuthorization.Type type, UserId creator) {
        this.host = host;
        this.id = id;
        this.type = type;
        this.creator = creator;
        authorization = SyncUnitAuthorization.replay(id, type, creator, List.of());
    }

    // ---- what a subclass defines ----

    /** A new, empty unit of the same kind, hosted by {@code target}. */
    protected abstract SyncUnit newInstance(SyncUnitHost target);

    /**
     * The authorization action needed to author a content operation of the given
     * kind, or null if this kind of unit does not hold content operations of that
     * kind.
     */
    protected abstract SyncUnitAuthorization.Action contentAction(SyncUnitContentOperation.Kind kind);

    /** Applies a content operation that was accepted into the log of this unit. */
    protected void applyContent(SyncUnitContentOperation operation) {
    }

    /**
     * Starts rebuilding derived state from the log, or returns null if there is
     * none.
     */
    protected ContentReplay startContentReplay() {
        return null;
    }

    /** The home unit of a user keeps its content in the file tree of the user. */
    public boolean isHome() {
        return false;
    }

    /**
     * Whether the unit has an active node set of its own. The unit of a user shares
     * the set of the user instead.
     */
    protected boolean usesActiveNodeSet() {
        return true;
    }

    /**
     * The next short node ID of the unit's GUID mapper, for units that have one.
     */
    protected long nextNodeId() {
        return 0;
    }

    protected void restoreNextNodeId(long nextNodeId) {
    }

    // ---- state ----

    public final SyncUnitAuthorization.State authorization() {
        return authorization;
    }

    public final long clock() {
        return clock;
    }

    /** Raises the Lamport clock of the unit to at least {@code atLeast}. */
    public final void advanceClock(long atLeast) {
        clock = Math.max(clock, atLeast);
    }

    /** Advances the Lamport clock and returns the new value. */
    public final long tick() {
        return ++clock;
    }

    public final long entityCounter() {
        return entityCounter;
    }

    public final void raiseEntityCounter(long atLeast) {
        entityCounter = Math.max(entityCounter, atLeast);
    }

    public final long nextEntityCounter() {
        return ++entityCounter;
    }

    public final ActiveNodeSet activeNodeSet() {
        return activeNodeSet;
    }

    /** Tracks the given set instead of the unit's own. */
    public final void useActiveNodeSet(ActiveNodeSet activeNodeSet) {
        this.activeNodeSet = activeNodeSet;
    }

    public final PartialOperationStore partials() {
        return partials;
    }

    /**
     * The users who are members of the unit, followed by those who are only
     * invited.
     */
    public final List<MemberStatus> members() {
        synchronized (host.lock()) {
            var result = new ArrayList<MemberStatus>();
            authorization.members().forEach((userId, role) -> result.add(new MemberStatus(userId, role, false)));
            authorization.pendingInvitations()
                    .forEach((userId, role) -> result.add(new MemberStatus(userId, role, true)));
            result.sort(Comparator.comparing(member -> HexFormat.of().formatHex(member.userId().bytes())));
            return List.copyOf(result);
        }
    }

    // ---- storage ----

    /**
     * Attaches the operation log and the unfinished transfers stored for this unit
     * in the node data file and verifies the log by replaying it.
     */
    public final void openPersistent() {
        if (operationTree == null)
            operationTree = new OperationTree(host.dataStorage(),
                    host.unitRoots().get(id, UnitRootStore.SYNC_UNIT_OPERATIONS));
        if (partials == null)
            partials = new PartialOperationStore(host.dataStorage(),
                    host.unitRoots().get(id, UnitRootStore.PARTIAL_SYNC_UNIT_OPERATIONS));
        replayOperations();
    }

    /**
     * Attaches an empty operation log that is not registered in the node data
     * file, and the given unfinished transfers (null for none). Scratch units are
     * used to validate and merge operations; they may become the registered unit
     * of the node.
     */
    public final void openScratch(PartialOperationStore partials) {
        operationTree = new OperationTree(host.dataStorage());
        this.partials = partials;
    }

    /**
     * Writes the roots of all B-trees of the unit into the root store, so that the
     * next commit keeps them.
     */
    public void registerRoots() {
        host.unitRoots().put(id, UnitRootStore.SYNC_UNIT_OPERATIONS, operationRootOffset());
        if (partials != null)
            host.unitRoots().put(id, UnitRootStore.PARTIAL_SYNC_UNIT_OPERATIONS, partials.rootOffset());
    }

    /**
     * Releases the storage of a unit the node stops hosting. The blocks are freed
     * with the next commit.
     */
    public void dispose() {
        host.unitRoots().put(id, UnitRootStore.SYNC_UNIT_OPERATIONS, 0);
        host.unitRoots().put(id, UnitRootStore.PARTIAL_SYNC_UNIT_OPERATIONS, 0);
    }

    public final Sync.PersistedSyncUnitProto toProto() {
        return Sync.PersistedSyncUnitProto.newBuilder()
                .setId(ByteString.copyFrom(id.bytes()))
                .setType(type.ordinal())
                .setCreatorUserId(ByteString.copyFrom(creator.bytes()))
                .setClock(clock)
                .setEntityCounter(entityCounter)
                .setActiveNodeSet(activeNodeSet.toProto())
                .setHome(isHome())
                .setNextNodeId(nextNodeId())
                .build();
    }

    /**
     * Restores the metadata written by {@link #toProto()}; the operations are
     * separate.
     */
    public final void loadMetadata(Sync.PersistedSyncUnitProto stored) {
        clock = stored.getClock();
        entityCounter = stored.getEntityCounter();
        restoreNextNodeId(stored.getNextNodeId());
        activeNodeSet.loadFrom(stored.getActiveNodeSet());
    }

    // ---- the operation log ----

    public final Iterable<SyncUnitOperation> operations() {
        // todo: tree can be null? Why not always initialized?
        if (operationTree == null)
            return List.of();
        return () -> new Iterator<>() {
            private final Iterator<Operation> source = operationTree.operations().iterator();

            @Override
            public boolean hasNext() {
                return source.hasNext();
            }

            @Override
            public SyncUnitOperation next() {
                return SyncUnitOperation.parse(source.next().payload);
            }
        };
    }

    public final SyncUnitOperation operation(OperationId id) {
        var stored = operationTree == null ? null : operationTree.get(id);
        return stored == null ? null : SyncUnitOperation.parse(stored.payload);
    }

    public final boolean hasOperation(OperationId id) {
        return operationTree != null && operationTree.contains(id);
    }

    /** The last operation of the log, or null if it is empty. */
    public final OperationId lastOperationId() {
        return operationTree == null ? null : operationTree.lastId();
    }

    /** The Lamport clock of the last operation of the log, 0 if it is empty. */
    public final long lastOperationClock() {
        var lastId = lastOperationId();
        return lastId == null ? 0 : lastId.clock;
    }

    public final byte[] operationPayload(OperationId id) {
        var operation = operationTree == null ? null : operationTree.get(id);
        return operation == null ? null : operation.payload;
    }

    public final long operationRootOffset() {
        return operationTree == null ? 0 : operationTree.rootOffset();
    }

    /**
     * The highest operation clock per source node, with {@code c:} prefixing
     * content and {@code a:} authorization operations.
     */
    public final Map<String, Long> maxOperationClocks() {
        var result = new TreeMap<String, Long>();
        for (var operation : operations()) {
            String prefix = operation.authorization == null ? "c:" : "a:";
            result.merge(prefix + operation.id.nodeKey, operation.id.clock, Math::max);
        }
        return result;
    }

    /**
     * Adds an operation to the log without checking it. Returns the operation that
     * was already stored under the same ID, or null.
     *
     * @throws IllegalArgumentException if a different operation has the same ID
     */
    final SyncUnitOperation putOperation(SyncUnitOperation operation) {
        if (operationTree == null)
            throw new IllegalStateException("SyncUnit operation tree is not initialized");
        var previous = operation(operation.id);
        if (previous != null) {
            if (!SyncUnitOperation.same(previous, operation))
                throw new IllegalArgumentException("Conflicting SyncUnit operations share an ID");
            return previous;
        }
        operationTree.put(operation.id, operation.toStoredOperation());
        return null;
    }

    final SyncUnitOperation removeOperation(OperationId id) {
        var previous = operation(id);
        if (previous != null)
            operationTree.remove(id);
        return previous;
    }

    /** Adds all operations of another unit to this one and replays the log. */
    public final void absorb(SyncUnit other) {
        for (var operation : other.operations())
            putOperation(operation);
        replayOperations();
    }

    /**
     * Rebuilds the authorization state and the content-derived state from the log,
     * checking every operation. Nothing changes if an operation is rejected.
     */
    final void replayOperations() {
        // todo: separate replay? I would have expected the sync unit to store and
        // manage its member state. The sync unit itself is responsible for maintaining
        // the correct state based on the operations in the logs.
        var authorizationReplay = SyncUnitAuthorization.newReplay(id, type, creator);
        var contentReplay = startContentReplay();
        // todo: spurious if, operations() is empty if tree is null
        if (operationTree != null) {
            // todo: always start at the beginning? Consider log truncation
            for (var operation : operations()) {
                if (operation.authorization != null) {
                    if (!operation.authorization.unitId().equals(id))
                        throw new IllegalArgumentException("SyncUnit authorization operation belongs to "
                                + operation.authorization.unitId() + ", expected " + id);
                    authorizationReplay.apply(operation.authorization);
                    continue;
                }
                var content = operation.content;
                if (!content.unitId().equals(id))
                    throw new IllegalArgumentException("SyncUnit content operation belongs to "
                            + content.unitId() + ", expected " + id);
                if (!content.hasValidSignature())
                    throw new IllegalArgumentException("Invalid SyncUnit content operation signature");
                var action = contentAction(content.kind());
                if (action == null)
                    throw new IllegalArgumentException("Content operation does not match SyncUnit type");
                if (!authorizationReplay.isAuthorized(content.author(), action))
                    throw new IllegalArgumentException("User is not authorized for SyncUnit content operation");
                if (contentReplay != null)
                    contentReplay.accept(operation.id, content);
            }
        }
        authorization = authorizationReplay.state();
        if (contentReplay != null)
            contentReplay.commit();
    }

    private void replayAuthorization() {
        var authorizationOperations = new ArrayList<SyncUnitAuthorization.Operation>();
        for (var operation : operations())
            if (operation.authorization != null)
                authorizationOperations.add(operation.authorization);
        authorization = SyncUnitAuthorization.replayOrdered(id, type, creator, authorizationOperations);
    }

    // ---- local changes ----

    /**
     * Fails unless the user is configured on this node and may perform the action.
     */
    public final void requireAccess(UserId userId, SyncUnitAuthorization.Action action) {
        var userKey = host.userKey(userId);
        SyncUnitAuthorization.requireAuthorized(type, creator, authorization.members(), userKey.publicKey(),
                action);
    }

    /** Signs a content operation for a local user and adds it to the log. */
    protected final SyncUnitContentOperation recordContent(UserId authorId, SyncUnitContentOperation.Kind kind,
            String key, byte[] payload) {
        synchronized (host.lock()) {
            var authorKey = host.userKey(authorId);
            requireAccess(authorId, contentAction(kind));
            var operation = SyncUnitContentOperation.sign(id, ++clock, host.nodeId(), authorKey, kind, key,
                    payload);
            putOperation(SyncUnitOperation.content(operation));
            replayOperations();
            applyContent(operation);
            host.persistState();
            return operation;
        }
    }

    private SyncUnitAuthorization.Operation appendAuthorization(UserId actorId,
            SyncUnitAuthorization.Action action, UserId subject, SyncUnitAuthorization.Role role) {
        var actorKey = host.userKey(actorId);
        var operation = SyncUnitAuthorization.Operation.sign(id, ++clock, host.nodeId(), actorKey, action,
                subject, role);
        var syncUnitOperation = SyncUnitOperation.authorization(operation);
        putOperation(syncUnitOperation);
        replayAuthorization();
        if (!authorization.lastOperationAccepted()) {
            removeOperation(syncUnitOperation.id);
            replayAuthorization();
            throw new IllegalArgumentException("User is not authorized to " + action + " this " + type);
        }
        host.persistState();
        return operation;
    }

    public void invite(UserId actorId, UserId inviteeId, SyncUnitAuthorization.Role role) {
        synchronized (host.lock()) {
            appendAuthorization(actorId, SyncUnitAuthorization.Action.INVITE, inviteeId, role);
            host.membershipChanged(this, SyncUnitHost.Membership.INVITED, inviteeId);
        }
    }

    public final void acceptInvitation(UserId inviteeId) {
        synchronized (host.lock()) {
            if (!authorization.pendingInvitations().containsKey(inviteeId))
                throw new IllegalArgumentException("User has no pending invitation to this SyncUnit");
            appendAuthorization(inviteeId, SyncUnitAuthorization.Action.ACCEPT_INVITATION, inviteeId, null);
            host.membershipChanged(this, SyncUnitHost.Membership.ACCEPTED, inviteeId);
        }
    }

    public final void changeRole(UserId actorId, UserId subject, SyncUnitAuthorization.Role role) {
        synchronized (host.lock()) {
            appendAuthorization(actorId, SyncUnitAuthorization.Action.CHANGE_ROLE, subject, role);
        }
    }

    public final void removeMember(UserId actorId, UserId subject) {
        synchronized (host.lock()) {
            appendAuthorization(actorId, SyncUnitAuthorization.Action.REMOVE_MEMBER, subject, null);
            host.membershipChanged(this, SyncUnitHost.Membership.REMOVED, subject);
        }
    }

    /**
     * Fails if a key of an item of the unit (a path, an item ID) is not acceptable.
     */
    protected static String validateKey(String key) {
        if (key == null || key.isBlank() || key.indexOf('\0') >= 0)
            throw new IllegalArgumentException("SyncUnit item key must not be blank or contain NUL");
        for (String component : key.split("/"))
            if (component.equals(".") || component.equals(".."))
                throw new IllegalArgumentException("SyncUnit item key must not traverse directories");
        return key;
    }

    // ---- copying and merging ----

    /**
     * Copies the operations of the unit into a new unit hosted by {@code target}.
     * Unfinished transfers are never copied: with {@code sharePartials} the copy
     * works on the partial store of this unit, so a copy replacing its source keeps
     * the transfers and a scratch copy receives into the real unit; otherwise the
     * copy starts without any. Sharing is only possible within one host.
     */
    public final SyncUnit copyTo(SyncUnitHost target, boolean includeContent, boolean sharePartials) {
        var copy = newInstance(target);
        copy.openScratch(sharePartials && partials != null ? partials
                : new PartialOperationStore(target.dataStorage()));
        copy.clock = clock;
        copy.entityCounter = entityCounter;
        copy.restoreNextNodeId(nextNodeId());
        if (usesActiveNodeSet())
            copy.activeNodeSet = activeNodeSet.copy();
        for (var operation : operations())
            if (includeContent || operation.authorization != null)
                copy.putOperation(operation);
        copy.replayOperations();
        return copy;
    }

    public final SyncUnit copy(boolean includeContent, boolean sharePartials) {
        return copyTo(host, includeContent, sharePartials);
    }

    /**
     * Merges the state of the same unit as seen by another node into this unit:
     * all operations are validated together with the local ones first, the new
     * ones are added and applied, and the clocks and the active node set are
     * merged.
     *
     * @throws IllegalArgumentException if the units differ in type or creator, if
     *                                  the combined log is invalid or if none of
     *                                  the users of this node is a member
     */
    public final void mergeFrom(SyncUnit incoming, NodeId senderNodeId) {
        synchronized (host.lock()) {
            if (type != incoming.type || !creator.equals(incoming.creator))
                throw new IllegalArgumentException("SyncUnit identity metadata does not match");
            var validation = newInstance(host);
            validation.openScratch(null);
            for (var operation : operations())
                validation.putOperation(operation);
            for (var operation : incoming.operations())
                validation.putOperation(operation);
            validation.replayOperations();
            if (validation.authorization.members().keySet().stream().noneMatch(host::hostsUser))
                throw new IllegalArgumentException("This node is not a member of the SyncUnit");
            for (var operation : validation.operations()) {
                if (operation(operation.id) != null)
                    continue;
                putOperation(operation);
                if (operation.content != null)
                    applyContent(operation.content);
            }
            replayOperations();
            advanceClock(incoming.clock);
            if (usesActiveNodeSet())
                activeNodeSet.mergeFrom(incoming.activeNodeSet, host.nodeId(), senderNodeId, this::tick);
            host.observeClock(incoming.lastOperationClock());
        }
    }

    /**
     * Records that this node hosts the unit: the node becomes an active node of
     * the unit and its version is advanced.
     */
    public final void markHosted() {
        if (!usesActiveNodeSet())
            return;
        activeNodeSet.nodes.add(host.nodeId());
        activeNodeSet.setVersion(host.nodeId(), ++clock);
    }

    /**
     * Advances the leaving protocol of the active node set, which depends on the
     * operations this node has seen. The home unit and the unit of a user are
     * synchronized with their user instead.
     */
    public final void updateLeaving() {
        synchronized (host.lock()) {
            if (isHome() || !usesActiveNodeSet())
                return;
            var clocks = new TreeMap<String, Long>();
            for (var operation : operations())
                clocks.merge(operation.id.nodeKey, operation.id.clock, Math::max);
            if (activeNodeSet.updateLeaving(host.nodeId(), clocks, this::tick))
                host.observeClock(clock);
        }
    }

    // ---- transferring operations ----

    /** The first authorization operation beyond the given per-source clocks. */
    public final SyncUnitOperation nextAuthorization(Map<String, Long> fromClock) {
        for (var operation : operations()) {
            if (operation.authorization == null)
                continue;
            String source = "a:" + operation.id.nodeKey;
            if (operation.id.clock > fromClock.getOrDefault(source, 0L))
                return operation;
        }
        return null;
    }

    /**
     * The first operation after {@code after} that a peer with the given clocks
     * does not have.
     */
    public final SyncUnitOperation nextOperationToSend(OperationId after, Map<String, Long> peerClocks) {
        for (var operation : operations()) {
            if (after != null && operation.id.compareTo(after) <= 0)
                continue;
            String source = (operation.authorization == null ? "c:" : "a:") + operation.id.nodeKey;
            if (operation.id.clock > peerClocks.getOrDefault(source, 0L))
                return operation;
        }
        return null;
    }

    public final SyncUnitOperationTransfer serveOperation(Map<String, Long> fromClock,
            Map<String, Integer> offsets, int byteBudget) {
        for (var operation : operations()) {
            var operationId = operation.id;
            String source = (operation.authorization == null ? "c:" : "a:") + operationId.nodeKey;
            if (operationId.clock <= fromClock.getOrDefault(source, 0L))
                continue;
            int offset = offsets.getOrDefault(operationId.offsetKey(), 0);
            return createTransfer(operationId, offset, byteBudget);
        }
        return null;
    }

    public final SyncUnitOperationTransfer serveAuthorizationForInvite(Map<String, Long> fromClock,
            Map<String, Integer> offsets, int byteBudget) {
        var operation = nextAuthorization(fromClock);
        if (operation == null)
            return null;
        int offset = offsets.getOrDefault(operation.id.offsetKey(), 0);
        return createTransfer(operation.id, offset, byteBudget);
    }

    /** A segment of an operation; null if no byte fits into the budget. */
    public final SyncUnitOperationTransfer createTransfer(OperationId operationId, int offset, int byteBudget) {
        byte[] payload = operationPayload(operationId);
        if (payload == null)
            throw new IllegalArgumentException("Unknown SyncUnit operation");
        if (offset < 0 || offset > payload.length)
            throw new IllegalArgumentException("Invalid SyncUnit operation transfer offset");
        int count = Math.min(payload.length - offset, Math.max(0, byteBudget));
        boolean complete = offset + count == payload.length;
        if (count == 0 && !complete)
            return null;
        return new SyncUnitOperationTransfer(id, operationId, payload.length, offset,
                Arrays.copyOfRange(payload, offset, offset + count), complete);
    }

    /**
     * Receives a segment of an operation. The bytes of an unfinished operation are
     * kept in the partial store; a completed operation is verified and added to the
     * log.
     */
    public final void receiveOperation(SyncUnitOperationTransfer transfer) {
        if (!transfer.unitId.equals(id))
            throw new IllegalArgumentException("SyncUnit operation transfer has a mismatched unit");
        if (transfer.totalLength < 0 || transfer.offset < 0
                || transfer.offset + transfer.bytes.length > transfer.totalLength)
            throw new IllegalArgumentException("Invalid SyncUnit operation transfer");
        if (transfer.complete != (transfer.offset + transfer.bytes.length == transfer.totalLength))
            throw new IllegalArgumentException("SyncUnit operation transfer completion flag is invalid");
        if (partials == null)
            throw new IllegalStateException("SyncUnit partial store is not initialized");

        var slot = transfer.id;
        var partial = partials.get(slot);
        if (partial == null) {
            if (transfer.offset != 0)
                throw new IllegalArgumentException("Missing initial SyncUnit operation transfer segment");
        } else if (partial.totalLength() != transfer.totalLength) {
            throw new IllegalArgumentException("SyncUnit operation transfer does not continue partial data");
        }
        int received = partial == null ? 0 : partial.receivedLength();
        if (transfer.offset > received)
            throw new IllegalArgumentException("SyncUnit operation transfer segment is out of order");
        int overlap = Math.min(received - transfer.offset, transfer.bytes.length);
        if (overlap > 0 && !Arrays.equals(partials.read(slot, transfer.offset, overlap), 0, overlap,
                transfer.bytes, 0, overlap))
            throw new IllegalArgumentException("Conflicting SyncUnit operation transfer segment");

        if (!transfer.complete) {
            if (partial == null)
                partials.begin(slot, transfer.id, transfer.totalLength, new byte[0]);
            if (overlap < transfer.bytes.length)
                partials.append(slot, transfer.bytes, overlap, transfer.bytes.length - overlap);
            return;
        }

        // A transfer starting at zero carries the whole payload, otherwise the stored
        // bytes are followed by the not yet stored rest of the final segment.
        byte[] payload = transfer.offset == 0 ? transfer.bytes
                : partials.assemble(slot, Arrays.copyOfRange(transfer.bytes, overlap, transfer.bytes.length));
        if (payload.length != transfer.totalLength)
            throw new IllegalArgumentException("Incomplete SyncUnit operation marked complete");
        var operation = SyncUnitOperation.parse(payload);
        if (!operation.id.equals(transfer.id))
            throw new IllegalArgumentException("SyncUnit operation ID does not match its transfer");
        var previous = putOperation(operation);
        try {
            replayOperations();
        } catch (RuntimeException error) {
            if (previous == null)
                removeOperation(transfer.id);
            throw error;
        }
        // The partial is only dropped once the operation was accepted, so a rejected
        // completion leaves the stored progress untouched.
        if (partial != null)
            partials.remove(slot);
    }
}
