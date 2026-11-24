package com.github.ruediste.p2psync.syncunit.user;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.syncunit.SyncUnit;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitContentOperation;
import com.github.ruediste.p2psync.syncunit.SyncUnitHost;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;

/**
 * The unit of a user: the user is its only member and the unit carries no
 * content operations. The operations of the user themselves live in the
 * operation trees of the user; this unit only represents the user in the
 * registry and tracks the clock and entity counter. It uses the active node set
 * of the user instead of one of its own.
 */
public final class UserUnit extends SyncUnit {
    public UserUnit(SyncUnitHost host, SyncUnitId id, UserId userId) {
        super(host, id, SyncUnitAuthorization.Type.USER, userId);
    }

    @Override
    protected SyncUnit newInstance(SyncUnitHost target) {
        return new UserUnit(target, id, creator);
    }

    @Override
    protected SyncUnitAuthorization.Action contentAction(SyncUnitContentOperation.Kind kind) {
        return null;
    }

    @Override
    protected boolean usesActiveNodeSet() {
        return false;
    }
}
