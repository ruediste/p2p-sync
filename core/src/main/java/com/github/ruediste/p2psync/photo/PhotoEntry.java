package com.github.ruediste.p2psync.photo;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.TimeUnit;

import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.proto.Photo.PhotoEntryProto;

/**
 * A photo or video of a library.
 *
 * @param id               the hash of the original
 * @param name             the file name of the original
 * @param takenAt          in milliseconds since 1970-01-01
 * @param utcOffsetMinutes of the place where it was taken, {@code null} if not known
 * @param width            in pixels, with the orientation applied
 * @param duration         in milliseconds, 0 for photos
 * @param deletedAt        when it was moved to the recycle bin, {@code null} if it is
 *                         not there
 */
public record PhotoEntry(PhotoHash id, String name, long takenAt, Integer utcOffsetMinutes, int width, int height,
        long duration, PhotoFormat format, PhotoHash fullHash, long fullSize, ProfileId addedBy, Long deletedAt) {
    private static final long MAX_OFFSET_MINUTES = TimeUnit.HOURS.toMinutes(18);

    /** The month at the place where the photo was taken. */
    public YearMonth month() {
        // damaged files can contain any value
        ZoneId zone = utcOffsetMinutes == null || Math.abs((long) utcOffsetMinutes) > MAX_OFFSET_MINUTES
                ? ZoneId.systemDefault()
                : ZoneOffset.ofTotalSeconds(utcOffsetMinutes * 60);
        return YearMonth.from(Instant.ofEpochMilli(takenAt).atZone(zone));
    }

    /** The name for a copy of the full file. If it was converted, the extension is another one. */
    public String fileName() {
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        boolean unchanged = id.equals(fullHash) && !extension.isEmpty() || extension.equals(format.extension);
        String result = unchanged ? name : (dot > 0 ? name.substring(0, dot) : name) + "." + format.extension;
        // names come from other devices
        return result.replaceAll("[/\\\\:*?\"<>|\\p{Cntrl}]", "_");
    }

    static PhotoEntry of(PhotoEntryProto entry) {
        var photo = entry.getPhoto();
        return new PhotoEntry(PhotoHash.fromProto(photo.getOriginalHash()), photo.getName(), photo.getTakenAt(),
                photo.hasUtcOffsetMinutes() ? photo.getUtcOffsetMinutes() : null, photo.getWidth(), photo.getHeight(),
                photo.getDuration(), PhotoFormat.fromProto(photo.getFormat()),
                PhotoHash.fromProto(photo.getFullHash()), photo.getFullSize(), ProfileId.fromProto(entry.getAddedBy()),
                entry.hasDeletion() ? entry.getDeletion().getDeletedAt() : null);
    }
}
