package com.github.ruediste.p2psync.node;

import java.util.List;
import java.util.Objects;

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
        updateUserConfigurations(nodeState.nodeUserConfigurations.toBuilder().addConfigs(config).build());
        return NodeUserConfigs.userId(config);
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
     * Removes the user with the given id, including its key pair, and saves the
     * node. Unless the key pair was exported, the user identity is lost.
     *
     * @throws IllegalArgumentException if this node has no such user
     */
    public synchronized void removeUser(UserId userId) {
        int index = userIndex(userId);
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
