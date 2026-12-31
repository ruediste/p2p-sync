package com.github.ruediste.p2psync.photo;

import com.github.ruediste.p2psync.proto.Photo.PhotoKeepProto;

/** Which full files of a library a device stores permanently. */
public enum PhotoKeep {
    /** Those imported are passed on to other devices. */
    NONE(PhotoKeepProto.PHOTO_KEEP_NONE),
    /** Those imported on this device. */
    IMPORTED(PhotoKeepProto.PHOTO_KEEP_IMPORTED),
    ALL(PhotoKeepProto.PHOTO_KEEP_ALL);

    private final PhotoKeepProto proto;

    PhotoKeep(PhotoKeepProto proto) {
        this.proto = proto;
    }

    PhotoKeepProto toProto() {
        return proto;
    }

    /** @throws IllegalArgumentException if the value is unknown */
    static PhotoKeep fromProto(PhotoKeepProto proto) {
        for (var keep : values()) {
            if (keep.proto == proto)
                return keep;
        }
        throw new IllegalArgumentException("Unknown setting " + proto);
    }
}
