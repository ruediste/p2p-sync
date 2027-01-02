package com.github.ruediste.p2psync.photo;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.Random;
import java.util.function.Function;
import java.util.stream.Collectors;

import com.github.ruediste.p2psync.device.Device;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.photo.PhotoService.AddResult;
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile;
import com.github.ruediste.p2psync.sync.DataPart;

/** Helpers for tests with photos. */
public final class TestPhotos {
    private TestPhotos() {
    }

    /** Accepts any content. The previews are JPEG files with a valid header only. */
    public static class TestSource implements PhotoSource {
        @Override
        public boolean canDecode(PhotoFormat format) {
            return format == PhotoFormat.JPEG;
        }

        @Override
        public Metadata readMetadata(PhotoFormat format, PhotoData data) {
            return new Metadata(4000, 3000, null, 60, 0);
        }

        @Override
        public byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels) {
            return jpeg(maxPixels, maxPixels / 2, 1000, Arrays.hashCode(data.read(0, 1000)));
        }

        /** Files starting with "GIF" are converted to JPEG, those starting with "VP8" are videos. */
        @Override
        public Conversion convert(PhotoData data, String name, boolean mayCompress, OutputStream target)
                throws IOException {
            String type = new String(data.read(0, 3), StandardCharsets.US_ASCII);
            if (type.equals("VP8") && !mayCompress)
                return Conversion.POSTPONED;
            if (!type.equals("GIF") && !type.equals("VP8"))
                return Conversion.UNSUPPORTED;
            target.write(converted(data.read(0, Integer.MAX_VALUE)));
            return Conversion.DONE;
        }

        /** Files of more than 4000 bytes get smaller. The result depends on the score. */
        @Override
        public byte[] reduce(PhotoData jpeg, PhotoQuality quality, PhotoReducer.Observer observer) {
            return jpeg.size() <= 4000 ? null : reduced(jpeg.read(0, Integer.MAX_VALUE), quality);
        }

        static byte[] reduced(byte[] file, PhotoQuality quality) {
            return jpeg(4000, 3000, 2000, Arrays.hashCode(file) + quality.targetScore());
        }

        static byte[] converted(byte[] file) {
            return jpeg(100, 100, 3000, Arrays.hashCode(file));
        }
    }

    /** A file which looks like a JPEG file of this size, but cannot be decoded. */
    static byte[] jpeg(int width, int height, int size, long seed) {
        byte[] result = new byte[size];
        new Random(seed).nextBytes(result);
        ByteBuffer.wrap(result).put(new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xC0, 0, 17, 8 })
                .putShort((short) height).putShort((short) width);
        return result;
    }

    public static byte[] photo(long seed) {
        return jpeg(4000, 3000, 5000, seed);
    }

    public static PhotoHash hash(byte[] data) {
        return PhotoHash.fromProto(DataPart.sha256(data));
    }

    static PhotoFile file(byte[] data, long time) {
        return new PhotoFile() {
            @Override
            public String name() {
                return "photo.jpg";
            }

            @Override
            public long size() {
                return data.length;
            }

            @Override
            public long modifiedAt() {
                return time;
            }

            @Override
            public InputStream open() {
                return new ByteArrayInputStream(data);
            }
        };
    }

    public static AddResult add(Device device, ProfileId profile, byte[] data, long time) {
        return device.photos.add(profile, List.of(file(data, time))).get(0);
    }

    public static PhotoSyncUnit unit(Device device, ProfileId profile) {
        return device.findAnyLibrary(profile);
    }

    static boolean isStored(Device device, PhotoHash fullHash) {
        return device.photoContents.fullFile(fullHash) != null;
    }

    /** The state of a library, except for the participants. Has to be the same on all devices. */
    static String describe(PhotoSyncUnit unit) {
        var lines = new ArrayList<String>();
        for (boolean bin : new boolean[] { false, true }) {
            Function<PhotoStore.Position, String> describe = position -> {
                var entry = unit.photos.entry(position.original());
                return (bin ? "bin " : "") + position + " " + entry + " "
                        + Arrays.hashCode(unit.photos.thumbnail(position.original())) + PhotoStore.fullHashes(entry)
                                .stream().map(hash -> "\n  " + hash + sorted(unit.holdings.holders(hash, false))
                                        + sorted(unit.holdings.holders(hash, true)))
                                .collect(Collectors.joining());
            };
            var positions = bin ? unit.photos.bin(null, 1000) : unit.photos.timeline(null, 1000);
            positions.forEach(position -> lines.add(describe.apply(position)));
        }
        unit.participants().stream().sorted(Comparator.comparing(device -> device.id()))
                .forEach(device -> lines.add(device.id() + " " + unit.holdings.keep(device.id()) + " "
                + unit.holdings.hasNoSpace(device.id())));
        lines.add(unit.photos.quality().toString());
        return String.join("\n", lines);
    }

    private static <T extends Comparable<T>> List<T> sorted(Set<T> values) {
        var result = new ArrayList<>(values);
        Collections.sort(result);
        return result;
    }

    /** A gallery in memory. Files are named by their id. */
    static final class TestGallery implements PhotoGallery {
        private record Entry(String album, byte[] data, long generation, boolean duplicateRaw) {
        }

        private final Map<Long, Entry> entries = new TreeMap<>(Comparator.reverseOrder());
        private long lastId;
        private long generation;
        /** The files opened so far. */
        final List<Long> opened = new ArrayList<>();
        /** How many files have been returned by the last call. */
        int listed;
        Runnable beforeOpen = () -> {
        };
        boolean permitted = true;
        String version = "1";
        String platform = "1";
        /** When all files have been added. */
        long addedAt;
        final Set<Long> favorites = new java.util.HashSet<>();

        synchronized long add(String album, byte[] data) {
            put(++lastId, album, data, false);
            return lastId;
        }

        synchronized void put(long id, String album, byte[] data, boolean duplicateRaw) {
            lastId = Math.max(lastId, id);
            entries.put(id, new Entry(album, data, ++generation, duplicateRaw));
        }

        synchronized void remove(long id) {
            entries.remove(id);
        }

        synchronized void clear() {
            entries.clear();
        }

        /** Assigns other ids to all files. */
        synchronized void rebuild() {
            var previous = new ArrayList<>(entries.values());
            entries.clear();
            version += "+";
            previous.forEach(entry -> add(entry.album, entry.data));
        }

        @Override
        public boolean isPermitted() {
            return permitted;
        }

        @Override
        public String version() {
            return version;
        }

        @Override
        public synchronized long generation() {
            return generation;
        }

        @Override
        public String platform() {
            return platform;
        }

        @Override
        public synchronized List<GalleryFile> files(Set<String> albums, long afterGeneration) {
            var result = entries.entrySet().stream().filter(entry -> albums.contains(entry.getValue().album)
                    && entry.getValue().generation > afterGeneration).map(entry -> new GalleryFile(entry.getKey(),
                            entry.getValue().generation, file(entry.getKey(), entry.getValue()),
                            entry.getValue().duplicateRaw, entry.getValue().album, addedAt, favorites.contains(entry.getKey())))
                    .toList();
            listed = result.size();
            return result;
        }

        private PhotoFile file(long id, Entry entry) {
            var file = TestPhotos.file(entry.data, id);
            return new PhotoFile() {
                @Override
                public String name() {
                    return String.valueOf(id);
                }

                @Override
                public long size() {
                    return file.size();
                }

                @Override
                public long modifiedAt() {
                    return id;
                }

                @Override
                public InputStream open() throws IOException {
                    beforeOpen.run();
                    synchronized (TestGallery.this) {
                        opened.add(id);
                        var current = entries.get(id);
                        if (current == null)
                            throw new IOException("The file has been deleted");
                        return new ByteArrayInputStream(current.data);
                    }
                }
            };
        }
    }
}
