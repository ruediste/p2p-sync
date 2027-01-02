package com.github.ruediste.p2psync.photo;

import java.time.YearMonth;
import java.time.format.DateTimeFormatter;

import com.github.ruediste.p2psync.photo.BlindTest.Summary;
import com.github.ruediste.p2psync.photo.JpegReduction.Outcome;
import com.github.ruediste.p2psync.photo.PhotoAlbumService.Album;
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.ComparedPhoto;
import com.github.ruediste.p2psync.photo.PhotoOverviewService.Overview;
import com.github.ruediste.p2psync.photo.PhotoSyncUnit.Remaining;
import com.github.ruediste.p2psync.sharing.SharedUnitInfo;
import com.github.ruediste.p2psync.ui.Theme;

/** Texts about the backup of photos. */
public final class PhotoTexts {
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy");

    private PhotoTexts() {
    }

    static String photos(int count) {
        return count == 1 ? "1 photo" : count + " photos";
    }

    static String month(YearMonth month) {
        return month.format(MONTH);
    }

    /** One line about an album which is available. */
    static String album(Album album) {
        int members = album.info().members();
        int others = members - 1;
        return photos(album.photos()) + (!album.isOwn()
                ? ", from " + album.owner().text() + ", " + (members == 1 ? "1 member" : members + " members")
                : others < 1 ? ", not shared" : ", shared with " + (others == 1 ? "1 person" : others + " people"));
    }

    /** {@code null} if the album is available. */
    static String albumProblem(SharedUnitInfo.State state) {
        return switch (state) {
            case AVAILABLE -> null;
            case NOT_DOWNLOADED, JOINING -> "The album is being downloaded from another device.";
            case LEAVING -> "The album is being removed from this computer.";
            case EXCLUDED -> "You are not a member of this album anymore. You can still save what this computer has "
                    + "received.";
            case REPLACEABLE -> "This computer was removed from the album, but can join again. The album on this "
                    + "computer contains changes no other device has received.";
        };
    }

    static String quality(PhotoQuality quality) {
        if (quality.equals(PhotoQuality.BEST))
            return "Best quality";
        if (quality.equals(PhotoQuality.NO_VISIBLE_DIFFERENCE))
            return "No visible difference";
        if (quality.equals(PhotoQuality.UNLESS_ENLARGED))
            return "No visible difference unless enlarged";
        return "Own target: " + quality.targetScore();
    }

    /** The savings are the ones of the report in {@code spikes/photo-reduction}. */
    static String explanation(PhotoQuality quality) {
        if (quality.equals(PhotoQuality.BEST))
            return "Photos are stored exactly as they were taken.";
        if (quality.equals(PhotoQuality.NO_VISIBLE_DIFFERENCE))
            return "Saves about 45% of the space. Videos stay as they are.";
        if (quality.equals(PhotoQuality.UNLESS_ENLARGED))
            return "Saves about 68% of the space. You may see a difference when zooming in.";
        return OWN_TARGET;
    }

    static final String OWN_TARGET = "From " + PhotoQuality.MIN_SCORE + " to " + PhotoQuality.MAX_SCORE
            + ". Higher is closer to the original: at 90, only about 12% of the space is saved.<br>"
            + "Below 75, differences become easier to see.";
    static final String QUALITY_NOTE = "This only affects photos added from now on. A lower quality cannot be undone "
            + "once<br>the original is removed from the phone.";

    /** Why a photo is not reduced. */
    static String unchanged(Outcome outcome) {
        return "This photo is stored unchanged: " + switch (outcome) {
            case NOT_ENOUGH_SAVED -> "less than 20% of the space would be saved.";
            case ALREADY_REDUCED -> "it has been reduced already.";
            case NEVER_REDUCED -> "it is of a kind which is never reduced, such as HDR and motion photos, PNG and HEIC.";
            case INCOMPLETE -> "the end of the file is missing.";
            case TOO_SMALL -> "it has too few pixels.";
            case TOO_LARGE -> "it is too large for the memory of this computer.";
            case TARGET_NOT_REACHED -> "the target cannot be reached.";
            case REDUCED, FAILED -> "it could not be reduced.";
        };
    }

    static String problem(ComparedPhoto photo) {
        return switch (photo.problem()) {
            case UNSUPPORTED -> "Only photos can be compared. This file is a video, or has a format which is not supported.";
            case UNREADABLE -> "This photo could not be read.";
            case FAILED -> "This photo could not be reduced, for example because there is not enough memory.";
            case MISSING_LIBRARY -> "Install " + photo.library() + " to compare this photo.";
        };
    }

    /** For lists and the progress. Keeps the end, as photos of a camera often only differ there. */
    static String shortName(String name) {
        return name.length() <= MAX_NAME ? name : name.substring(0, MAX_NAME / 2) + "…" + name.substring(name.length() - MAX_NAME / 2);
    }

    private static final int MAX_NAME = 30;

    static String saving(long original, long reduced) {
        return Theme.size(original) + " → " + Theme.size(reduced) + ", "
                + PhotoComparisonAppCtrl.saving(original, reduced) + "% saved";
    }

    /** One line of the result of a blind test. */
    static String summary(Summary summary) {
        return "Target " + summary.quality().targetScore() + " at " + summary.zoom() * 100 + "%: " + summary.right()
                + " right, " + summary.wrong() + " wrong, " + summary.cannotTell() + " can't tell";
    }

    /**
     * What happens when a device is removed, {@code null} if no photo is concerned.
     *
     * @param device such as "this computer"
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
