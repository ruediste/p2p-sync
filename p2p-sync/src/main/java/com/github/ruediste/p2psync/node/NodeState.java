package com.github.ruediste.p2psync.node;

import java.util.HashMap;
import java.util.Map;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.proto.Sync.NodeUserConfigurationsProto;
import com.github.ruediste.p2psync.storage.BlockChain;

public class NodeState {

    public boolean nodeUserConfigurationsChanged;
    public NodeUserConfigurationsProto nodeUserConfigurations;

    public Map<FullGuid, SyncUnit> syncUnits = new HashMap<>();

    public void save(SaveArgs args) {
        // Implementation here
        if (nodeUserConfigurationsChanged) {
            args.nodeUserConfigurationsRef.blockOffset = BlockChain.write(args.storage,
                    nodeUserConfigurations.toByteArray());
        }
        syncUnits.values().forEach(x -> x.save(args));
    }
}
