package com.github.ruediste.p2psync.photo;

import com.github.ruediste.p2psync.photo.PhotoOverviewService.Overview;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Remaining;

/** Texts about the backup of photos. */
public final class PhotoTexts {
    private PhotoTexts() {
    }

    static String photos(int count) {
        return count == 1 ? "1 photo" : count + " photos";
    }

    static String quality(PhotoQuality quality) {
        if (!quality.isReduced())
            return "Best quality";
        return PhotoQuality.CHOICES.contains(quality) ? "Smaller files" : "Smaller files, quality " + quality.targetScore();
    }

    static String explanation(PhotoQuality quality) {
        return quality.isReduced() ? "They look practically the same. Videos stay as they are."
                : "Photos are stored exactly as they were taken.";
    }

    /**
     * What happens when a device is removed, {@code null} if no photo is concerned.
     *
     * @param device such as "this device"
     */
    public static String consequence(Remaining remaining, String device) {
        String lost = remaining.lost() == 0 ? ""
                : "<b>" + photos(remaining.lost()) + (remaining.lost() == 1 ? " is" : " are") + " only on " + device
                        + ", and " + (remaining.lost() == 1 ? "is" : "are") + " lost.</b>";
        String single = remaining.single() == 0 ? ""
                : photos(remaining.single()) + (remaining.single() == 1 ? " remains" : " remain")
                        + " on a single device, and thus "
                        + (remaining.single() == 1 ? "is" : "are") + " not backed up anymore.";
        if (lost.isEmpty() && single.isEmpty())
            return null;
        return lost + (lost.isEmpty() || single.isEmpty() ? "" : "<br>") + single;
    }

    /** One line about the photos which are not backed up. */
    static String backup(Overview overview) {
        int missing = overview.notBackedUp().size();
        if (overview.count() == 0)
            return "";
        if (missing == 0)
            return "All photos are backed up.";
        return photos(missing) + (missing == 1 ? " is" : " are") + " not backed up yet. "
                + (overview.others().isEmpty() ? "Add another device to have a second copy."
                        : overview.keep() == PhotoKeep.ALL ? "A second device has to store them."
                                : "This continues when other devices are connected.");
    }
}
