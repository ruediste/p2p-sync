package com.github.ruediste.p2psync.photo;

import com.github.ruediste.p2psync.proto.Photo.PhotoPreviewsProto;

/** Which display previews a device downloads before they are viewed. */
public enum PhotoPreviews {
    OFF(PhotoPreviewsProto.PHOTO_PREVIEWS_OFF),
    /** Of the photos taken in the last 12 months. */
    YEAR(PhotoPreviewsProto.PHOTO_PREVIEWS_YEAR), ALL(PhotoPreviewsProto.PHOTO_PREVIEWS_ALL);

    private final PhotoPreviewsProto proto;

    PhotoPreviews(PhotoPreviewsProto proto) {
        this.proto = proto;
    }

    PhotoPreviewsProto toProto() {
        return proto;
    }

    static PhotoPreviews fromProto(PhotoPreviewsProto proto) {
        for (var value : values()) {
            if (value.proto == proto)
                return value;
        }
        return OFF;
    }
}
