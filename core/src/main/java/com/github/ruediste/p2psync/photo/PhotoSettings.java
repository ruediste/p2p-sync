package com.github.ruediste.p2psync.photo;

import java.util.Set;
import java.util.TreeSet;

import com.github.ruediste.p2psync.proto.Photo.PhotoLocalSettingsProto;

/**
 * The settings of this device for a library. Not replicated, unlike
 * {@link PhotoKeep}.
 *
 * @param backup         whether the photos of the gallery are backed up
 * @param albums         the ids of the albums of the gallery which are backed up
 * @param oneOtherDevice whether passed on photos are removed as soon as a single
 *                       other device keeps them. They are not backed up then
 * @param previews       which display previews are downloaded in advance
 */
public record PhotoSettings(boolean backup, Set<String> albums, boolean oneOtherDevice, PhotoPreviews previews) {
    public static final PhotoSettings DEFAULT = new PhotoSettings(false, Set.of(), false, PhotoPreviews.OFF);

    public PhotoSettings {
        albums = Set.copyOf(albums);
    }

    public PhotoSettings withBackup(boolean backup, Set<String> albums) {
        return new PhotoSettings(backup, albums, oneOtherDevice, previews);
    }

    public PhotoSettings withOneOtherDevice(boolean oneOtherDevice) {
        return new PhotoSettings(backup, albums, oneOtherDevice, previews);
    }

    public PhotoSettings withPreviews(PhotoPreviews previews) {
        return new PhotoSettings(backup, albums, oneOtherDevice, previews);
    }

    PhotoLocalSettingsProto toProto() {
        return PhotoLocalSettingsProto.newBuilder().setBackup(backup).addAllAlbums(new TreeSet<>(albums))
                .setOneOtherDevice(oneOtherDevice).setPreviews(previews.toProto()).build();
    }

    static PhotoSettings fromProto(PhotoLocalSettingsProto proto) {
        return proto == null ? DEFAULT
                : new PhotoSettings(proto.getBackup(), Set.copyOf(proto.getAlbumsList()), proto.getOneOtherDevice(),
                        PhotoPreviews.fromProto(proto.getPreviews()));
    }
}
