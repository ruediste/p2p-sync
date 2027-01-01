package com.github.ruediste.p2psync.sharing;

import com.github.ruediste.p2psync.folder.SharedFolderService;
import com.github.ruediste.p2psync.identity.FullGuid;

/**
 * A folder of a profile, as shown in the list of the folders.
 *
 * @param selected     whether it is downloaded, or would be if only the selected
 *                     folders are
 * @param otherDevices whether other devices have the folder too. Only known if it
 *                     is
 *                     available.
 * @param role         of the profile, {@code null} if not known or not a member
 * @param writable     whether the profile can change the files on this device
 * @param members      the number of members, 0 if not known
 */
public record SharedUnitInfo(FullGuid id, String label, State state, boolean selected, boolean otherDevices,
        SharedUnitRole role, boolean writable, int members) {
    public enum State {
        /** Only on other devices. */
        NOT_DOWNLOADED,
        /** Is being downloaded for the first time. */
        JOINING,
        AVAILABLE,
        /**
         * The profile is not a member anymore. The files are kept, but cannot be changed
         * and are not synchronized.
         */
        EXCLUDED,
        /**
         * Like {@link #EXCLUDED}, but the profile is a member again, or only this device has
         * been removed. The copy on this device contains changes nobody has received, so
         * the user has to agree before it is replaced, see
         * {@link SharedFolderService#replaceCopy}.
         */
        REPLACEABLE,
        /** Is removed once another device has received the last changes. */
        LEAVING
    }

    /** Whether the files can be shown. */
    public boolean readable() {
        return state == State.AVAILABLE || state == State.EXCLUDED || state == State.REPLACEABLE;
    }
}
