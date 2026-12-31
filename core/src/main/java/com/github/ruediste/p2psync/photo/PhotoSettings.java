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
 * @param originals      what happens to the files of the gallery
 */
public record PhotoSettings(boolean backup, Set<String> albums, boolean oneOtherDevice, PhotoPreviews previews,
        Originals originals) {
    /** Stands for the photos marked as favorite in {@link Originals#keepAlbums}. */
    public static final String FAVORITES = "favorites";

    /**
     * What happens to the files of the gallery once the photos are stored elsewhere.
     *
     * @param remove         whether the user is asked to remove them regularly
     * @param keepRecentDays the photos taken or added during the last days remain
     * @param keepAlbums     the albums of the gallery from which nothing is removed
     */
    public record Originals(boolean remove, int keepRecentDays, Set<String> keepAlbums) {
        public static final Originals DEFAULT = new Originals(false, 30, Set.of());

        public Originals {
            keepAlbums = Set.copyOf(keepAlbums);
        }
    }

    public static final PhotoSettings DEFAULT = new PhotoSettings(false, Set.of(), false, PhotoPreviews.OFF,
            Originals.DEFAULT);

    public PhotoSettings {
        albums = Set.copyOf(albums);
    }

    public PhotoSettings withBackup(boolean backup, Set<String> albums) {
        return new PhotoSettings(backup, albums, oneOtherDevice, previews, originals);
    }

    public PhotoSettings withOneOtherDevice(boolean oneOtherDevice) {
        return new PhotoSettings(backup, albums, oneOtherDevice, previews, originals);
    }

    public PhotoSettings withPreviews(PhotoPreviews previews) {
        return new PhotoSettings(backup, albums, oneOtherDevice, previews, originals);
    }

    public PhotoSettings withOriginals(Originals originals) {
        return new PhotoSettings(backup, albums, oneOtherDevice, previews, originals);
    }

    PhotoLocalSettingsProto toProto() {
        return PhotoLocalSettingsProto.newBuilder().setBackup(backup).addAllAlbums(new TreeSet<>(albums))
                .setOneOtherDevice(oneOtherDevice).setPreviews(previews.toProto())
                .setRemoveOriginals(originals.remove).setKeepRecentDays(originals.keepRecentDays)
                .addAllKeepAlbums(new TreeSet<>(originals.keepAlbums)).build();
    }

    static PhotoSettings fromProto(PhotoLocalSettingsProto proto) {
        return proto == null ? DEFAULT
                : new PhotoSettings(proto.getBackup(), Set.copyOf(proto.getAlbumsList()), proto.getOneOtherDevice(),
                        PhotoPreviews.fromProto(proto.getPreviews()),
                        new Originals(proto.getRemoveOriginals(), proto.hasKeepRecentDays() ? proto.getKeepRecentDays()
                                : Originals.DEFAULT.keepRecentDays, Set.copyOf(proto.getKeepAlbumsList())));
    }
}
