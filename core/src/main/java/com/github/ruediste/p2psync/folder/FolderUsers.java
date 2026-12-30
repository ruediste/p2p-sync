package com.github.ruediste.p2psync.folder;

import java.util.Set;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.UserId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;

/** The users of this device, as needed by the folders. */
public interface FolderUsers {
    /** The key of a user of this device, {@code null} if there is no such user. */
    PrivKey userKey(UserId user);

    /** The users of this device whose list of folders contains the given one. */
    Set<UserId> localUsers(FullGuid folderId);

    /**
     * The members known from the invitations of the local users, from whose devices
     * a
     * folder can be joined.
     */
    Set<UserId> invitingMembers(FullGuid folderId);
}
