package com.github.ruediste.p2psync.sync;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.identity.AuthorId;
import com.github.ruediste.p2psync.identity.TimestampP2P;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Sync.NodeRemovalProto;
import com.github.ruediste.p2psync.proto.Unit.AcknowledgeOperationProto;
import com.github.ruediste.p2psync.proto.Unit.CommonOperationProto;
import com.github.ruediste.p2psync.proto.Unit.NodeAddOperationProto;
import com.github.ruediste.p2psync.proto.Unit.NodeLeaveOperationProto;
import com.github.ruediste.p2psync.proto.Unit.NodeRemoveOperationProto;
import com.github.ruediste.p2psync.proto.Unit.NodeRenameOperationProto;
import com.github.ruediste.p2psync.proto.Unit.NodeUserAddOperationProto;
import com.github.ruediste.p2psync.proto.Unit.NodeUserRemoveOperationProto;
import com.github.ruediste.p2psync.proto.Unit.UnitNodeProto;
import com.github.ruediste.p2psync.proto.Unit.UnitNodeStatusProto;
import com.github.ruediste.p2psync.storage.BTree;
import com.github.ruediste.p2psync.storage.BTreeConfig;
import com.github.ruediste.p2psync.storage.BTreeConfig.KeyType;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.SlotBlock;
import com.github.ruediste.p2psync.storage.SlotBlock.RefSlot;
import com.google.protobuf.ByteString;

/**
 * The nodes of a sync unit and what they have acknowledged, see
 * {@code doc/core-concepts.md}. This is the part of the replicated state which
 * is common to all operation based units. Only changed by applying operations.
 */
public final class ActiveNodeStore {
    /** Limits the size of the entries. More than any valid host name. */
    static final int MAX_NAME_BYTES = 256;

    /**
     * @param node   the node which authored the acknowledgment
     * @param author the author of the operations acknowledged
     */
    public record AcknowledgmentKey(AuthorId node, AuthorId author) {
        static final KeyType<AcknowledgmentKey> KEY_TYPE = new KeyType<>() {
            @Override
            public int keySize() {
                return 2 * AuthorId.LENGTH;
            }

            @Override
            public ByteBuffer serialize(AcknowledgmentKey value) {
                return ByteBuffer.allocate(keySize()).put(value.node.bytes()).put(value.author.bytes()).flip();
            }

            @Override
            public AcknowledgmentKey deserialize(ByteBuffer buffer) {
                return new AcknowledgmentKey(AuthorId.KEY_TYPE.deserialize(buffer),
                        AuthorId.KEY_TYPE.deserialize(buffer));
            }
        };
    }

    private static final BTreeConfig<AuthorId, UnitNodeProto> NODES_CONFIG = BTreeConfig.create(Area.META,
            AuthorId.KEY_TYPE, UnitNodeProto.parser());
    private static final BTreeConfig<AcknowledgmentKey, Long> ACKNOWLEDGMENTS_CONFIG = BTreeConfig.create(Area.META,
            AcknowledgmentKey.KEY_TYPE, BTreeConfig.valueType(DataStorage.LONG_SERIALIZER));

    /** The slots of a block referencing the nodes. */
    static final class Slots {
        private final RefSlot nodes;
        private final RefSlot acknowledgments;

        Slots(SlotBlock<?> block) {
            nodes = block.refSlot(NODES_CONFIG);
            acknowledgments = block.refSlot(ACKNOWLEDGMENTS_CONFIG);
        }
    }

    /** All nodes which have ever been added, including those not active anymore. */
    final BTree<AuthorId, UnitNodeProto> nodes;
    /**
     * The clock value up to which a node has acknowledged the operations of an
     * author.
     */
    final BTree<AcknowledgmentKey, Long> acknowledgments;

    ActiveNodeStore(DataStorage storage) {
        nodes = new BTree<>(storage, NODES_CONFIG, 0);
        acknowledgments = new BTree<>(storage, ACKNOWLEDGMENTS_CONFIG, 0);
    }

    void load(Slots slots) {
        nodes.rootOffset = slots.nodes.blockOffset;
        acknowledgments.rootOffset = slots.acknowledgments.blockOffset;
    }

    void save(Slots slots) {
        slots.nodes.blockOffset = nodes.rootOffset;
        slots.acknowledgments.blockOffset = acknowledgments.rootOffset;
    }

    /**
     * Whether the operations of the author are applied, and other nodes have to
     * wait for its acknowledgments.
     */
    public boolean isActive(AuthorId author) {
        return isActive(nodes.get(author));
    }

    private static boolean isActive(UnitNodeProto node) {
        return node != null && node.getStatus() == UnitNodeStatusProto.UNIT_NODE_ACTIVE;
    }

    /** Whether operations of the node are still applied. */
    private static boolean isApplied(UnitNodeProto node) {
        return isActive(node) || isRemoving(node);
    }

    private static boolean isRemoving(UnitNodeProto node) {
        return node != null && node.getStatus() == UnitNodeStatusProto.UNIT_NODE_REMOVING;
    }

    /** Whether another node has removed this one, even if not confirmed yet. */
    boolean isRemoved(AuthorId author) {
        UnitNodeProto node = nodes.get(author);
        return node != null
                && (isRemoving(node) || node.getStatus() == UnitNodeStatusProto.UNIT_NODE_REMOVED);
    }

    boolean hasLeft(AuthorId author) {
        UnitNodeProto node = nodes.get(author);
        return node != null && node.getStatus() == UnitNodeStatusProto.UNIT_NODE_LEFT;
    }

    /** All active nodes, including the local one. */
    List<AuthorId> activeNodes() {
        return nodes(ActiveNodeStore::isActive);
    }

    /**
     * The users of a node who take part in the unit. If the node is not active
     * anymore, the last ones.
     */
    Set<UserId> users(AuthorId author) {
        UnitNodeProto node = nodes.get(author);
        return node == null ? Set.of() : users(node);
    }

    private static Set<UserId> users(UnitNodeProto node) {
        return node.getUsersList().stream().map(UserId::fromProto).collect(Collectors.toSet());
    }

    /** The users of the nodes which are not active anymore. */
    Set<UserId> usersOfInactiveNodes() {
        var result = new HashSet<UserId>();
        nodes.forEach((author, node) -> {
            if (!isActive(node))
                result.addAll(users(node));
        });
        return result;
    }

    /** The users of the nodes which are being removed, or have left. */
    Set<UserId> usersOfRemovingAndLeftNodes() {
        var result = new HashSet<UserId>();
        nodes.forEach((author, node) -> {
            if (isRemoving(node) || node.getStatus() == UnitNodeStatusProto.UNIT_NODE_LEFT)
                result.addAll(users(node));
        });
        return result;
    }

    /** Whether there is an active node with another user. */
    boolean hasOtherUsers(UserId user) {
        return activeNodes().stream().anyMatch(node -> users(node).stream().anyMatch(other -> !other.equals(user)));
    }

    /** The users of the nodes being removed. */
    Set<UserId> usersOfRemovingNodes() {
        return removingNodes().stream().flatMap(node -> users(node).stream()).collect(Collectors.toSet());
    }

    /** The nodes being removed, see {@link #completeRemovals()}. */
    List<AuthorId> removingNodes() {
        return nodes(ActiveNodeStore::isRemoving);
    }

    /**
     * The nodes of which operations can still arrive, and which can have added
     * nodes the local one does not know yet: the active ones and those being
     * removed.
     */
    List<AuthorId> awaitedNodes() {
        return nodes(ActiveNodeStore::isApplied);
    }

    private List<AuthorId> nodes(Predicate<UnitNodeProto> predicate) {
        var result = new ArrayList<AuthorId>();
        nodes.forEach((author, node) -> {
            if (predicate.test(node))
                result.add(author);
        });
        return result;
    }

    /** The nodes which have been removed, and the operation which removed them. */
    Map<AuthorId, TimestampP2P> removals() {
        var result = new HashMap<AuthorId, TimestampP2P>();
        nodes.forEach((author, node) -> {
            if (node.hasRemovedBy())
                result.put(author, TimestampP2P.fromProto(node.getRemovedBy()));
        });
        return result;
    }

    static List<NodeRemovalProto> toProto(Map<AuthorId, TimestampP2P> removals) {
        return removals.entrySet().stream().map(entry -> NodeRemovalProto.newBuilder()
                .setAuthorId(ByteString.copyFrom(entry.getKey().bytes()))
                .setRemovedBy(entry.getValue().toProto()).build()).toList();
    }

    /** @throws IllegalArgumentException if an entry is malformed */
    static Map<AuthorId, TimestampP2P> fromProto(List<NodeRemovalProto> removals) {
        var result = new HashMap<AuthorId, TimestampP2P>();
        for (var removal : removals)
            result.put(AuthorId.fromBytes(removal.getAuthorId().toByteArray()),
                    TimestampP2P.fromProto(removal.getRemovedBy()));
        return result;
    }

    /** Whether the node has ever been added, even if it is not active anymore. */
    boolean contains(AuthorId author) {
        return nodes.contains(author);
    }

    /** The nodes shown to the user, the local one first. */
    List<UnitNode> list(AuthorId self) {
        var result = new ArrayList<UnitNode>();
        nodes.forEach((author, node) -> {
            if (isApplied(node))
                result.add(new UnitNode(author, node.getName(), users(node), author.equals(self), isRemoving(node),
                        node.getAcknowledgedAtMillis(), !author.equals(self) && isMissingAcknowledgment(author)));
        });
        result.sort(Comparator.comparing((UnitNode node) -> !node.local()).thenComparing(UnitNode::name)
                .thenComparing(node -> node.id().toString()));
        return result;
    }

    /** Whether a node has not acknowledged all changes. */
    private boolean isMissingAcknowledgment(AuthorId author) {
        for (var entry : nodes) {
            if (!entry.key.equals(author) && entry.value.getLastChangeClock() > acknowledged(author, entry.key))
                return true;
        }
        return false;
    }

    /**
     * The clock values of the last operation of each node which has authored any.
     */
    Map<AuthorId, Long> lastClocks() {
        var result = new HashMap<AuthorId, Long>();
        nodes.forEach((author, node) -> {
            if (node.getLastClock() > 0)
                result.put(author, node.getLastClock());
        });
        return result;
    }

    /**
     * The clock value up to which a node has acknowledged the operations of an
     * author, 0 if there is no acknowledgment.
     */
    public long acknowledged(AuthorId node, AuthorId author) {
        Long result = acknowledgments.get(new AcknowledgmentKey(node, author));
        return result == null ? 0 : result;
    }

    /**
     * See {@link OperationBasedSyncUnit#addChecks}.
     *
     * @param clocks see {@link SnapshotReader#clocks}
     */
    void addChecks(List<StateCheck<?>> checks, Map<AuthorId, Long> clocks) {
        checks.add(new StateCheck<>(nodes, author -> {
            UnitNodeProto node = nodes.get(author);
            // all operations applied are contained in the snapshot
            return isValidName(node.getName()) && node.getLastClock() >= 0
                    && node.getLastClock() <= clocks.getOrDefault(author, 0L)
                    && isValidRemoval(node) && hasValidUsers(node) && switch (node.getStatus()) {
                        case UNIT_NODE_ACTIVE, UNIT_NODE_REMOVED, UNIT_NODE_LEFT, UNIT_NODE_REMOVING -> true;
                        default -> false;
                    };
        }));
        checks.add(new StateCheck<>(acknowledgments,
                key -> nodes.contains(key.node()) && nodes.contains(key.author())));
    }

    private static boolean hasValidUsers(UnitNodeProto node) {
        try {
            return !users(node).isEmpty();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private boolean isValidRemoval(UnitNodeProto node) {
        if (!node.hasRemovedBy())
            return !isRemoving(node);
        try {
            return nodes.contains(TimestampP2P.fromProto(node.getRemovedBy()).authorId());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * The clock value up to which all awaited nodes have acknowledged the
     * operations
     * of an author, not considering the author and the local node.
     * {@link Long#MAX_VALUE} if there are no other nodes.
     */
    long acknowledgedByOthers(AuthorId author, AuthorId self) {
        return awaitedNodes().stream().filter(node -> !node.equals(author) && !node.equals(self))
                .mapToLong(node -> acknowledged(node, author)).min().orElse(Long.MAX_VALUE);
    }

    // ------------------------------------------------------------------
    // Creating operations
    // ------------------------------------------------------------------

    /** @throws IllegalArgumentException if the name is too long */
    static CommonOperationProto nodeAddOperation(AuthorId author, String nodeName, UserId user) {
        Objects.requireNonNull(nodeName, "nodeName");
        if (!isValidName(nodeName))
            throw new IllegalArgumentException("The node name is too long");
        return CommonOperationProto.newBuilder().setNodeAdd(NodeAddOperationProto.newBuilder()

                .setAuthorId(ByteString.copyFrom(author.bytes())).setNodeName(nodeName).setUserId(user.toProto()))
                .build();
    }

    static CommonOperationProto nodeUserAddOperation() {
        return CommonOperationProto.newBuilder().setNodeUserAdd(NodeUserAddOperationProto.getDefaultInstance())
                .build();
    }

    static CommonOperationProto nodeUserRemoveOperation(UserId user) {
        return CommonOperationProto.newBuilder()
                .setNodeUserRemove(NodeUserRemoveOperationProto.newBuilder().setUserId(user.toProto())).build();
    }

    static CommonOperationProto nodeLeaveOperation() {
        return CommonOperationProto.newBuilder().setNodeLeave(NodeLeaveOperationProto.getDefaultInstance()).build();
    }

    static CommonOperationProto nodeRemoveOperation(AuthorId author) {
        return CommonOperationProto.newBuilder().setNodeRemove(NodeRemoveOperationProto.newBuilder()
                .setAuthorId(ByteString.copyFrom(author.bytes()))).build();
    }

    /** @throws IllegalArgumentException if the name is blank or too long */
    static CommonOperationProto nodeRenameOperation(AuthorId author, String nodeName) {
        if (nodeName.isBlank())
            throw new IllegalArgumentException("The node name is empty");
        if (!isValidName(nodeName))
            throw new IllegalArgumentException("The node name is too long");
        return CommonOperationProto.newBuilder().setNodeRename(NodeRenameOperationProto.newBuilder()
                .setAuthorId(ByteString.copyFrom(author.bytes())).setNodeName(nodeName)).build();
    }

    static boolean isValidName(String name) {
        return name.getBytes(StandardCharsets.UTF_8).length <= MAX_NAME_BYTES;
    }

    /**
     * Whether the state contains operations of other nodes which are not
     * acknowledged by the given one, or it has not confirmed a removal.
     * Acknowledgments are not considered. Otherwise,
     * the nodes would acknowledge each other's acknowledgments forever.
     */
    boolean needsAcknowledgment(AuthorId self) {
        UnitNodeProto selfNode = nodes.get(self);
        if (!isActive(selfNode))
            return false;
        for (var entry : nodes) {
            if (!entry.key.equals(self) && entry.value.getLastChangeClock() > acknowledged(self, entry.key)
                    || isRemoving(entry.value) && !hasConfirmed(self, selfNode, entry.value))
                return true;
        }
        return false;
    }

    /**
     * The acknowledgment of all operations contained in the state, including the
     * acknowledgments of other nodes.
     */
    CommonOperationProto acknowledgeOperation(AuthorId self, long timeMillis) {
        var clocks = new HashMap<AuthorId, Long>();
        for (var entry : nodes) {
            if (!entry.key.equals(self) && entry.value.getLastClock() > acknowledged(self, entry.key))
                clocks.put(entry.key, entry.value.getLastClock());
        }
        return CommonOperationProto.newBuilder().setAcknowledge(AcknowledgeOperationProto.newBuilder()
                .addAllClocks(AuthorClocksHelper.toProto(clocks)).setAcknowledgedAtMillis(timeMillis)).build();
    }

    // ------------------------------------------------------------------
    // Applying operations
    // ------------------------------------------------------------------

    /**
     * Has to be called for each operation of the unit when it is applied. Malformed
     * operations have no effect.
     *
     * @param user      who has signed the operation
     * @param operation {@code null} if it is an operation of the subclass of the
     *                  unit
     * @return false if the author is not active, so the operation has to be ignored
     */
    boolean apply(TimestampP2P timestamp, UserId user, CommonOperationProto operation) {
        AuthorId author = timestamp.authorId();
        if (operation != null && operation.hasNodeAdd())
            addNode(author, operation.getNodeAdd());
        UnitNodeProto node = nodes.get(author);
        if (!isApplied(node))
            return false;
        var updated = node.toBuilder().setLastClock(timestamp.counter());
        if (operation != null && operation.hasAcknowledge()) {
            updated.setAcknowledgedAtMillis(operation.getAcknowledge().getAcknowledgedAtMillis())
                    .setAcknowledgeClock(timestamp.counter());
            acknowledge(timestamp, operation.getAcknowledge());
        } else
            updated.setLastChangeClock(timestamp.counter());
        // Nodes can leave concurrently. The last one keeps the data and remains active
        if (operation != null && operation.hasNodeLeave()
                && activeNodes().stream().anyMatch(other -> !other.equals(author)))
            updated.setStatus(UnitNodeStatusProto.UNIT_NODE_LEFT);
        nodes.put(author, updated.build());
        // otherwise, two nodes removing each other would both be removed
        if (operation != null && operation.hasNodeRemove() && isActive(node))
            removeNode(timestamp, operation.getNodeRemove());
        if (operation != null && operation.hasNodeRename() && isActive(node))
            renameNode(operation.getNodeRename());
        if (operation != null && operation.hasNodeUserAdd() && isActive(node))
            addUser(author, user);
        if (operation != null && operation.hasNodeUserRemove() && isActive(node))
            removeUser(author, operation.getNodeUserRemove());
        if (operation != null)
            completeRemovals();
        return true;
    }

    private void addUser(AuthorId author, UserId user) {
        UnitNodeProto node = nodes.get(author);
        if (isActive(node) && !users(node).contains(user))
            nodes.put(author, node.toBuilder().addUsers(user.toProto()).build());
    }

    private void removeUser(AuthorId author, NodeUserRemoveOperationProto operation) {
        UnitNodeProto node = nodes.get(author);
        try {
            var user = UserId.fromProto(operation.getUserId());
            if (isActive(node) && node.getUsersCount() > 1)
                nodes.put(author, withoutUser(node, user));
        } catch (IllegalArgumentException e) {
            // malformed
        }
    }

    private static UnitNodeProto withoutUser(UnitNodeProto node, UserId user) {
        return node.toBuilder().clearUsers()
                .addAllUsers(node.getUsersList().stream().filter(other -> !other.equals(user.toProto())).toList())
                .build();
    }

    /**
     * Has to be called when applying an operation after which a user may not access
     * the unit anymore. The nodes of which this was the only user are removed. If
     * the operation has been authored by one of them, that node has left: it still
     * passes on the operation. There must be an active node with another user, see
     * {@link #hasOtherUsers}.
     */
    void removeUser(TimestampP2P timestamp, UserId user) {
        for (AuthorId author : activeNodes()) {
            UnitNodeProto node = nodes.get(author);
            if (!users(node).contains(user))
                continue;
            if (node.getUsersCount() > 1)
                nodes.put(author, withoutUser(node, user));
            else if (author.equals(timestamp.authorId()))
                nodes.put(author, node.toBuilder().setStatus(UnitNodeStatusProto.UNIT_NODE_LEFT).build());
            else
                removeNode(timestamp, author);
        }
    }

    private void renameNode(NodeRenameOperationProto operation) {
        String name = operation.getNodeName();
        if (name.isBlank() || !isValidName(name))
            return;
        AuthorId renamed;
        try {
            renamed = AuthorId.fromBytes(operation.getAuthorId().toByteArray());
        } catch (IllegalArgumentException e) {
            return;
        }
        UnitNodeProto node = nodes.get(renamed);
        if (node != null)
            nodes.put(renamed, node.toBuilder().setName(name).build());
    }

    private void removeNode(TimestampP2P timestamp, NodeRemoveOperationProto operation) {
        AuthorId removed;
        try {
            removed = AuthorId.fromBytes(operation.getAuthorId().toByteArray());
        } catch (IllegalArgumentException e) {
            return;
        }
        removeNode(timestamp, removed);
    }

    private void removeNode(TimestampP2P timestamp, AuthorId removed) {
        UnitNodeProto node = nodes.get(removed);
        if (isActive(node) && !removed.equals(timestamp.authorId()))
            nodes.put(removed, node.toBuilder().setStatus(UnitNodeStatusProto.UNIT_NODE_REMOVING)
                    .setRemovedBy(timestamp.toProto()).build());
    }

    /**
     * Completes the removal of nodes once all active nodes have confirmed it by an
     * acknowledgment. From then on, a node does not exchange operations with the
     * removed one. So no further operations of the removed node can reach the
     * active
     * ones, and whoever has all confirmations also has all operations which did.
     */
    private void completeRemovals() {
        for (AuthorId removing : removingNodes()) {
            UnitNodeProto node = nodes.get(removing);
            if (activeNodes().stream().allMatch(active -> hasConfirmed(active, nodes.get(active), node)))
                nodes.put(removing, node.toBuilder().setStatus(UnitNodeStatusProto.UNIT_NODE_REMOVED).build());
        }
    }

    /** Whether a node has authored an acknowledgment after applying the removal. */
    private boolean hasConfirmed(AuthorId author, UnitNodeProto node, UnitNodeProto removing) {
        TimestampP2P removal = TimestampP2P.fromProto(removing.getRemovedBy());
        // nodes do not acknowledge their own operations
        return author.equals(removal.authorId()) ? node.getAcknowledgeClock() > removal.counter()
                : acknowledged(author, removal.authorId()) >= removal.counter();
    }

    private void addNode(AuthorId author, NodeAddOperationProto operation) {
        AuthorId added;
        UserId user;
        try {
            added = AuthorId.fromBytes(operation.getAuthorId().toByteArray());
            user = UserId.fromProto(operation.getUserId());
        } catch (IllegalArgumentException e) {
            return;
        }
        // The node creating the unit adds itself, all others are added by an active
        // one.
        // A node which was removed cannot return with the same id.
        boolean first = added.equals(author) && !nodes.iterator().hasNext();
        if (!isValidName(operation.getNodeName()) || nodes.contains(added) || !first && !isApplied(nodes.get(author)))
            return;
        nodes.put(added, UnitNodeProto.newBuilder().setStatus(UnitNodeStatusProto.UNIT_NODE_ACTIVE)
                .setName(operation.getNodeName()).addUsers(user.toProto()).build());
    }

    private void acknowledge(TimestampP2P timestamp, AcknowledgeOperationProto operation) {
        Map<AuthorId, Long> clocks;
        try {
            clocks = AuthorClocksHelper.fromProto(operation.getClocksList());
        } catch (IllegalArgumentException e) {
            return;
        }
        clocks.forEach((author, clock) -> {
            // a node can only have received earlier operations
            if (clock < timestamp.counter() && nodes.contains(author)
                    && clock > acknowledged(timestamp.authorId(), author))
                acknowledgments.put(new AcknowledgmentKey(timestamp.authorId(), author), clock);
        });
    }
}
