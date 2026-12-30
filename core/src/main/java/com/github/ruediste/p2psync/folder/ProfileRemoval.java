package com.github.ruediste.p2psync.folder;

/**
 * What removing a profile from this device means for its data, see
 * {@link SharedFolderService#removal}.
 *
 * @param copies     where else the messages and contacts of the profile are
 * @param passOn     whether other devices, also those of other people, have to
 *                   receive the latest changes first, see
 *                   {@link SharedFolderService#startRemovingProfile}
 * @param losesFiles whether there are folders no other device has
 */
public record ProfileRemoval(Copies copies, boolean passOn, boolean losesFiles) {
    public enum Copies {
        /** Another device of the profile has them too. */
        OTHER_DEVICES,
        /** They are lost, even if folders are shared with other people. */
        NONE,
        /**
         * This device has not received them yet, so nothing is known about the other
         * devices.
         */
        UNKNOWN
    }
}
