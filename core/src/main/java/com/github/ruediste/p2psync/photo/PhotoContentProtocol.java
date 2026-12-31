package com.github.ruediste.p2psync.photo;

import com.github.ruediste.p2psync.profile.ProfileProofProtocol;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentRequestProto;
import com.github.ruediste.p2psync.proto.Photo.PhotoContentResponseProto;
import com.github.ruediste.p2psync.sync.UnitTransferProtocol;

/**
 * The protocol retrieving full files and display previews from another device, see
 * {@code doc/photos.md}.
 */
public final class PhotoContentProtocol
        extends UnitTransferProtocol<PhotoContentRequestProto, PhotoContentResponseProto> {
    public static final String PROTOCOL = "/p2p-sync/photo-content/1.0.0";

    public PhotoContentProtocol(PhotoTransferService service, ProfileProofProtocol profileProofs) {
        super(PROTOCOL, PhotoContentRequestProto.parser(), PhotoContentResponseProto.parser(), service::respond,
                profileProofs);
    }
}
