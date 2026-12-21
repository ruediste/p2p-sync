package com.github.ruediste.p2psync.node;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

import com.github.ruediste.p2psync.identity.NodeId;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationsProto;
import com.github.ruediste.p2psync.storage.DataStorage;

public class Node implements AutoCloseable {
    DataStorage storage;

    SaveArgs saveArgs;
    NodeState nodeState;

    public synchronized void start(String nodeDbFile) {
        storage = new DataStorage();
        nodeState = new NodeState(storage);
        storage.newFileInitialized.addListener(ignored -> nodeState.initializeNewStorage());
        storage.open(nodeDbFile);
        nodeState.load();
    }

    public synchronized void save() {
        nodeState.save(saveArgs);
        storage.commit();
    }

    /** The id of this node, derived from the node key pair. */
    public synchronized NodeId nodeId() {
        return nodeState.nodeId;
    }

    /** The user configurations of this node, in storage order. */
    public synchronized List<NodeUserConfigurationProto> userConfigurations() {
        return nodeState.nodeUserConfigurations.getConfigsList();
    }

    /**
     * Creates a new user with a newly generated key pair and saves the node.
     *
     * @return the id of the new user
     */
    public synchronized UserId createUser(String label) {
        Objects.requireNonNull(label, "label");
        var config = NodeUserConfigs.generate(label);
        var userId = NodeUserConfigs.userId(config);
        addUserSyncUnit(userId, config);
        updateUserConfigurations(nodeState.nodeUserConfigurations.toBuilder().addConfigs(config).build());
        return userId;
    }

    /**
     * Sets the label of the user with the given id and saves the node.
     *
     * @throws IllegalArgumentException if this node has no such user
     */
    public synchronized void setUserLabel(UserId userId, String label) {
        Objects.requireNonNull(label, "label");
        int index = userIndex(userId);
        var configs = nodeState.nodeUserConfigurations.toBuilder();
        configs.setConfigs(index, configs.getConfigs(index).toBuilder().setUserLabel(label));
        updateUserConfigurations(configs.build());
    }

    /**
     * Removes the user with the given id, including its key pair and its USER
     * sync unit, and saves the node. Unless the key pair was exported, the user
     * identity is lost.
     *
     * @throws IllegalArgumentException if this node has no such user
     */
    public synchronized void removeUser(UserId userId) {
        int index = userIndex(userId);
        var syncUnitId = UserSyncUnit.syncUnitId(userId);
        if (nodeState.syncUnits.remove(syncUnitId) != null)
            nodeState.removedSyncUnits.add(syncUnitId);
        updateUserConfigurations(nodeState.nodeUserConfigurations.toBuilder().removeConfigs(index).build());
    }

    /**
     * Exports the key pair and label of the user with the given id. The result
     * contains the unencrypted private key and can be passed to
     * {@link #importUserKeyPair(byte[])} on another node.
     *
     * @throws IllegalArgumentException if this node has no such user
     */
    public synchronized byte[] exportUserKeyPair(UserId userId) {
        return NodeUserConfigs.serialize(nodeState.nodeUserConfigurations.getConfigs(userIndex(userId)));
    }

    /**
     * Imports a key pair exported by {@link #exportUserKeyPair(UserId)} as a new
     * user of this node and saves the node.
     *
     * <p>
     * The user's USER sync unit is not created: it already exists on the nodes
     * hosting the user and has to be joined by downloading its causally stable
     * snapshot from one of them (see {@code doc/core-concepts.md}). Until then,
     * {@link #hasUserSyncUnit(UserId)} is false and the user's data, such as the
     * contacts, is not available. Joining is not implemented yet.
     *
     * @return the id of the imported user
     * @throws IllegalArgumentException if the data is invalid or the user already
     *                                  exists on this node
     */
    public synchronized UserId importUserKeyPair(byte[] data) {
        var config = NodeUserConfigs.parse(data);
        var userId = NodeUserConfigs.userId(config);
        if (findUserIndex(userId) >= 0)
            throw new IllegalArgumentException("User " + userId + " already exists on this node");
        updateUserConfigurations(nodeState.nodeUserConfigurations.toBuilder().addConfigs(config).build());
        return userId;
    }

    // ------------------------------------------------------------------
    // Locking
    // ------------------------------------------------------------------

    /**
     * Runs a read access to the node state, such as a sync unit obtained by
     * {@link #userSyncUnit(UserId)}, while holding the node lock.
     */
    public synchronized <T> T read(Supplier<T> reader) {
        return reader.get();
    }

    /**
     * Runs a modification of the node state, such as changing a sync unit
     * obtained by {@link #userSyncUnit(UserId)}, while holding the node lock, and
     * saves the node if the modification completes normally.
     */
    public synchronized <T> T modify(Supplier<T> modification) {
        T result = modification.get();
        save();
        return result;
    }

    /** See {@link #modify(Supplier)}. */
    public synchronized void modify(Runnable modification) {
        modification.run();
        save();
    }

    /**
     * Whether the USER sync unit of the given user is available on this node. It
     * is available for a user created on this node, but not for an imported user
     * until the node joined the sync unit.
     *
     * @throws IllegalArgumentException if this node has no such user
     */
    public synchronized boolean hasUserSyncUnit(UserId userId) {
        userIndex(userId);
        return nodeState.syncUnits.containsKey(UserSyncUnit.syncUnitId(userId));
    }

    /**
     * The USER sync unit of a user of this node. Access it within
     * {@link #read(Supplier)} or {@link #modify(Supplier)} only.
     *
     * @throws IllegalArgumentException if this node has no such user
     * @throws IllegalStateException    if the sync unit is not available, see
     *                                  {@link #hasUserSyncUnit(UserId)}
     */
    public synchronized UserSyncUnit userSyncUnit(UserId userId) {
        userIndex(userId);
        var unit = nodeState.syncUnits.get(UserSyncUnit.syncUnitId(userId));
        if (unit == null)
            throw new IllegalStateException("The data of user " + userId
                    + " is not available on this node yet: the node has not joined the user's sync unit");
        return (UserSyncUnit) unit;
    }

    /** Creates the USER sync unit of a newly created user. */
    private void addUserSyncUnit(UserId userId, NodeUserConfigurationProto config) {
        var id = UserSyncUnit.syncUnitId(userId);
        nodeState.removedSyncUnits.remove(id);
        nodeState.syncUnits.put(id, UserSyncUnit.create(storage, userId, nodeState.author(config)));
    }

    private void updateUserConfigurations(NodeUserConfigurationsProto configs) {
        nodeState.nodeUserConfigurations = configs;
        nodeState.nodeUserConfigurationsChanged = true;
        save();
    }

    private int userIndex(UserId userId) {
        int index = findUserIndex(userId);
        if (index < 0)
            throw new IllegalArgumentException("Unknown user " + userId);
        return index;
    }

    private int findUserIndex(UserId userId) {
        Objects.requireNonNull(userId, "userId");
        var configs = nodeState.nodeUserConfigurations.getConfigsList();
        for (int i = 0; i < configs.size(); i++) {
            if (NodeUserConfigs.userId(configs.get(i)).equals(userId))
                return i;
        }
        return -1;
    }

    @Override
    public synchronized void close() {
        if (storage != null) {
            storage.close();
        }
    }
}
