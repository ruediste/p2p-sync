package com.github.ruediste.p2psync.photo;

import java.util.List;
import java.util.Optional;

import com.github.ruediste.p2psync.proto.Photo.PhotoSettingsProto;

/**
 * Whether photos are reduced when adding them to a library, and how much. The score is
 * stored instead of one of the {@link #CHOICES}, so these can be changed without
 * affecting the devices which do not know the new ones yet.
 *
 * @param targetScore the score of {@link Ssimulacra2} a reduced photo has to reach, 0 if
 *                    photos are not reduced
 */
public record PhotoQuality(int targetScore) {
    /** Photos are identical to the original. */
    public static final PhotoQuality BEST = new PhotoQuality(0);
    /** No difference is visible. */
    public static final PhotoQuality NO_VISIBLE_DIFFERENCE = new PhotoQuality(85);
    /** A difference is only visible if the photo is enlarged. */
    public static final PhotoQuality UNLESS_ENLARGED = new PhotoQuality(75);
    /** What the user can choose from, in addition to an own target. */
    public static final List<PhotoQuality> CHOICES = List.of(BEST, NO_VISIBLE_DIFFERENCE, UNLESS_ENLARGED);

    /** Below, photos would clearly look worse. */
    public static final int MIN_SCORE = 50;
    /** Above, hardly any photo gets smaller. */
    public static final int MAX_SCORE = 95;

    public PhotoQuality {
        if (targetScore != 0 && (targetScore < MIN_SCORE || targetScore > MAX_SCORE))
            throw new IllegalArgumentException("Invalid score " + targetScore);
    }

    public boolean isReduced() {
        return targetScore != 0;
    }

    /** Whether the target was entered by the user, here or on another device. */
    public boolean isOwnTarget() {
        return !CHOICES.contains(this);
    }

    /** @return the quality for a target entered by the user, empty if it is not valid */
    public static Optional<PhotoQuality> parseTarget(String text) {
        try {
            int score = Integer.parseInt(text.strip());
            return score < MIN_SCORE || score > MAX_SCORE ? Optional.empty() : Optional.of(new PhotoQuality(score));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    PhotoSettingsProto toProto() {
        return PhotoSettingsProto.newBuilder().setTargetScore(targetScore).build();
    }

    /**
     * @param proto can be {@code null}
     * @throws IllegalArgumentException if the score is not valid
     */
    static PhotoQuality fromProto(PhotoSettingsProto proto) {
        return proto == null ? BEST : new PhotoQuality(proto.getTargetScore());
    }
}
