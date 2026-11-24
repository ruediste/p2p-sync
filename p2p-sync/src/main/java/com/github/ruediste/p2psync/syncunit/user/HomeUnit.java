package com.github.ruediste.p2psync.syncunit.user;

import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.syncunit.SyncUnit;
import com.github.ruediste.p2psync.syncunit.SyncUnitAuthorization;
import com.github.ruediste.p2psync.syncunit.SyncUnitContentOperation;
import com.github.ruediste.p2psync.syncunit.SyncUnitHost;
import com.github.ruediste.p2psync.syncunit.SyncUnitId;

/**
 * The home folder of a user. Its content lives in the file tree of the user and
 * is synchronized by the user operations, so the unit itself holds no content
 * operations and cannot be shared. It exists to give the home folder an ID that
 * the root listing and the node bookkeeping can refer to.
 */
public final class HomeUnit extends SyncUnit {
    public HomeUnit(SyncUnitHost host, SyncUnitId id, UserId userId) {
        super(host, id, SyncUnitAuthorization.Type.SHARED_FOLDER, userId);
    }

    @Override
    protected SyncUnit newInstance(SyncUnitHost target) {
        return new HomeUnit(target, id, creator);
    }

    @Override
    protected SyncUnitAuthorization.Action contentAction(SyncUnitContentOperation.Kind kind) {
        return null;
    }

    @Override
    public boolean isHome() {
        return true;
    }

    @Override
    public void invite(UserId actorId, UserId inviteeId, SyncUnitAuthorization.Role role) {
        throw new IllegalArgumentException("The home SyncUnit cannot be shared");
    }
}
