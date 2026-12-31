package com.github.ruediste.p2psync.photo;

import com.github.ruediste.p2psync.proto.Photo.PhotoFormatProto;

/** The formats of full files. Recognized by {@link PhotoFormats}. */
public enum PhotoFormat {
    JPEG(PhotoFormatProto.PHOTO_JPEG, "jpg", "image/jpeg"),
    HEIC(PhotoFormatProto.PHOTO_HEIC, "heic", "image/heic"),
    PNG(PhotoFormatProto.PHOTO_PNG, "png", "image/png"),
    /** Not animated. */
    WEBP(PhotoFormatProto.PHOTO_WEBP, "webp", "image/webp"),
    /** Not animated. */
    AVIF(PhotoFormatProto.PHOTO_AVIF, "avif", "image/avif"),
    /** With H.264, H.265, VP9 or AV1. */
    MP4(PhotoFormatProto.PHOTO_MP4, "mp4", "video/mp4");

    private final PhotoFormatProto proto;
    /** Of a file, without the dot. */
    public final String extension;
    public final String mediaType;

    PhotoFormat(PhotoFormatProto proto, String extension, String mediaType) {
        this.proto = proto;
        this.extension = extension;
        this.mediaType = mediaType;
    }

    public boolean isVideo() {
        return this == MP4;
    }

    PhotoFormatProto toProto() {
        return proto;
    }

    /** @throws IllegalArgumentException if the format is not supported */
    static PhotoFormat fromProto(PhotoFormatProto proto) {
        for (var format : values()) {
            if (format.proto == proto)
                return format;
        }
        throw new IllegalArgumentException("Unsupported format " + proto);
    }
}
