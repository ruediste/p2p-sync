package com.github.ruediste.p2psync.node;

import com.github.ruediste.p2psync.storage.DataStorage;

public class Node implements AutoCloseable {
    DataStorage storage;

    SaveArgs saveArgs;
    NodeState nodeState;

    public void start(String nodeDbFile) {
        storage = new DataStorage();
        nodeState = new NodeState(storage);
        storage.open(nodeDbFile);
        nodeState.load();
    }

    public void save() {
        nodeState.save(saveArgs);
        storage.commit();
    }

    @Override
    public void close() {
        if (storage != null) {
            storage.close();
        }
    }
}
