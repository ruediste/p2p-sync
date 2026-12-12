package com.github.ruediste.p2psync.node;

import com.github.ruediste.p2psync.storage.DataStorage;
import com.github.ruediste.p2psync.storage.DataStorage.RootRefHandle;

public class SaveArgs {

    public DataStorage storage;
    RootRefHandle<?> nodeUserConfigurationsRef;

}
