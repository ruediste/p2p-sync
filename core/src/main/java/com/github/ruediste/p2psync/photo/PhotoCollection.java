package com.github.ruediste.p2psync.photo;

import java.util.Objects;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;

/**
 * The photo library of a profile, or an album the profile takes part in.
 *
 * @param profile the one viewing or changing it
 * @param album   {@code null} for the library
 */
public record PhotoCollection(ProfileId profile, FullGuid album) {
    public PhotoCollection {
        Objects.requireNonNull(profile, "profile");
    }

    public static PhotoCollection library(ProfileId profile) {
        return new PhotoCollection(profile, null);
    }

    public static PhotoCollection album(ProfileId profile, FullGuid album) {
        return new PhotoCollection(profile, Objects.requireNonNull(album, "album"));
    }

    public boolean isLibrary() {
        return album == null;
    }
}
