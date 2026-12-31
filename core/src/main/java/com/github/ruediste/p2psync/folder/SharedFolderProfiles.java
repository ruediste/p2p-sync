package com.github.ruediste.p2psync.folder;

import java.util.Set;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.crypto.PrivKey;

/** The profiles of this device, as needed by the folders or the albums. */
public interface SharedFolderProfiles {
    /** The access key of a profile of this device, {@code null} if there is no such profile. */
    PrivKey accessKey(ProfileId profile);

    /** The profiles of this device whose list contains the given one. */
    Set<ProfileId> localProfiles(FullGuid folderId);

    /**
     * The members known from the invitations of the local profiles, from whose devices
     * a
     * folder can be joined.
     */
    Set<ProfileId> invitingMembers(FullGuid folderId);
}
