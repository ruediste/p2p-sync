package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile;

/**
 * The photos and videos of the phone, provided by the platform. The methods are
 * called without holding the device lock, and can take long.
 */
public interface PhotoGallery {
    /**
     * A file of the gallery.
     *
     * @param id           identifies the file while {@link #version()} is the same
     * @param generation   increases whenever the file changes
     * @param duplicateRaw whether it is a RAW file, and the gallery also contains the
     *                     same photo as JPEG
     * @param album        the id of the album
     * @param addedAt      when it was added to the gallery, in milliseconds since
     *                     1970-01-01
     * @param favorite     whether the user has marked it as favorite
     */
    record GalleryFile(long id, long generation, PhotoFile file, boolean duplicateRaw, String album, long addedAt,
            boolean favorite) {
    }

    /** Whether the files can be read, including the location. */
    boolean isPermitted();

    /** If it changes, all ids and generations are different ones. */
    String version();

    /** The latest generation of all files. */
    long generation();

    /** Everything deciding which files can be converted, such as the version of the app. */
    String platform();

    /**
     * Files which are complete, the latest first.
     *
     * @param albums          the ids of the albums
     * @param afterGeneration only files which have been changed later
     * @throws IOException if the gallery cannot be read
     */
    List<GalleryFile> files(Set<String> albums, long afterGeneration) throws IOException;
}
