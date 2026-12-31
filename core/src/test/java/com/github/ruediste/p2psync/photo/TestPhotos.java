package com.github.ruediste.p2psync.photo;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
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
    }

    /** A file which looks like a JPEG file of this size, but cannot be decoded. */
    static byte[] jpeg(int width, int height, int size, long seed) {
        byte[] result = new byte[size];
        new Random(seed).nextBytes(result);
        ByteBuffer.wrap(result).put(new byte[] { (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xC0, 0, 17, 8 })
                .putShort((short) height).putShort((short) width);
        return result;
    }

    static byte[] photo(long seed) {
        return jpeg(4000, 3000, 5000, seed);
    }

    static PhotoHash hash(byte[] data) {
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

    static AddResult add(Device device, ProfileId profile, byte[] data, long time) {
        return device.photos.add(profile, List.of(file(data, time))).get(0);
    }

    static PhotoSyncUnit unit(Device device, ProfileId profile) {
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
        unit.participants().stream().sorted(java.util.Comparator.comparing(device -> device.id()))
                .forEach(device -> lines.add(device.id() + " " + unit.holdings.keep(device.id()) + " "
                + unit.holdings.hasNoSpace(device.id())));
        lines.add("smaller " + unit.photos.isSmallerFiles());
        return String.join("\n", lines);
    }

    private static <T extends Comparable<T>> List<T> sorted(java.util.Set<T> values) {
        var result = new ArrayList<>(values);
        Collections.sort(result);
        return result;
    }
}
