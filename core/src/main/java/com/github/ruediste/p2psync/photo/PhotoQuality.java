package com.github.ruediste.p2psync.photo;

import java.util.List;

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
    public static final PhotoQuality SMALLER = new PhotoQuality(85);
    /** What the user can choose from. */
    public static final List<PhotoQuality> CHOICES = List.of(BEST, SMALLER);

    /** Below, photos would clearly look worse. */
    private static final int MIN_SCORE = 50;
    /** Above, hardly any photo gets smaller. */
    private static final int MAX_SCORE = 95;

    public PhotoQuality {
        if (targetScore != 0 && (targetScore < MIN_SCORE || targetScore > MAX_SCORE))
            throw new IllegalArgumentException("Invalid score " + targetScore);
    }

    public boolean isReduced() {
        return targetScore != 0;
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
