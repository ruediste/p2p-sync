package com.github.ruediste.p2psync.node;

import java.util.ArrayList;
import java.util.List;

import com.github.ruediste.p2psync.proto.Libp2P.KeyPairProto;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationProto;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationsProto;
import com.github.ruediste.p2psync.storage.BlockChain;
import com.github.ruediste.p2psync.storage.BlockChain.ChainBlock;
import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.Area;
import com.github.ruediste.p2psync.storage.DataStorage.RootRefHandle;

public class Node implements AutoCloseable {
    DataStorage storage;

    // state:
    // - userSyncUnits: proto map stored as blob
    // - syncUnitMap: syncUnitId -> SyncUnit root block (stored in B-Tree)
    // -

    RootRefHandle<ChainBlock> nodeUserConfigurationsRef;

    List<UserSyncUnit> userSyncUnits = new ArrayList<>();

    public void start(String nodeDbFile) {
        storage = new DataStorage();
        // todo: register ref handles
        nodeUserConfigurationsRef = storage.getRootRefHandle(1, Area.DATA, BlockChain.TYPE);
        storage.open(nodeDbFile);
        if (nodeUserConfigurationsRef.blockOffset == 0) {
            initializeStorage();
        }
    }

    private void initializeStorage() {
        var keypair = KeyPairProto.newBuilder();
        var configs = NodeUserConfigurationsProto.newBuilder()
                .addConfigs(NodeUserConfigurationProto.newBuilder().setKeyPair(keypair)).build();
        nodeUserConfigurationsRef.blockOffset = BlockChain.write(storage, configs.toByteArray());
        storage.commit();
    }

    @Override
    public void close() {
        if (storage != null) {
            storage.close();
        }
    }
}
