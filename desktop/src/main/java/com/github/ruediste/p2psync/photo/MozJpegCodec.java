package com.github.ruediste.p2psync.photo;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout.OfInt;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** JPEG by mozjpeg, using the library built from the directory {@code native}. */
final class MozJpegCodec implements PhotoCodec {
    private static final Logger LOG = LoggerFactory.getLogger(MozJpegCodec.class);
    private static final String LIBRARY = "libphotojpeg.so";
    private static final OfInt UNALIGNED = JAVA_INT.withByteAlignment(1);

    private static final class Holder {
        static final Optional<MozJpegCodec> INSTANCE = load();
    }

    private final MethodHandle encode;
    private final MethodHandle free;

    private MozJpegCodec(SymbolLookup symbols) {
        var linker = Linker.nativeLinker();
        encode = linker.downcallHandle(symbols.find("photo_jpeg_encode").orElseThrow(),
                FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
        free = linker.downcallHandle(symbols.find("photo_jpeg_free").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS));
    }

    /** Empty if there is no library for this computer. */
    static Optional<MozJpegCodec> instance() {
        return Holder.INSTANCE;
    }

    private static Optional<MozJpegCodec> load() {
        String system = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        String processor = System.getProperty("os.arch").equals("amd64") ? "x86_64" : System.getProperty("os.arch");
        try (var in = MozJpegCodec.class.getResourceAsStream("/native/" + system + "-" + processor + "/" + LIBRARY)) {
            if (in == null) {
                LOG.info("Photos are not reduced on this computer, as there is no encoder for {} {}", system, processor);
                return Optional.empty();
            }
            // only files can be loaded. It is not needed anymore afterwards
            Path directory = TemporaryDirectory.create(TemporaryDirectory.defaultParent());
            try {
                Path file = directory.resolve(LIBRARY);
                Files.copy(in, file);
                return Optional.of(new MozJpegCodec(SymbolLookup.libraryLookup(file, Arena.global())));
            } finally {
                TemporaryDirectory.delete(directory);
            }
        } catch (IOException | RuntimeException | LinkageError e) {
            LOG.warn("Photos are not reduced, as the encoder cannot be loaded", e);
            return Optional.empty();
        }
    }

    @Override
    public String name() {
        return "mozjpeg420";
    }

    @Override
    public int lowestQuality() {
        return 50;
    }

    @Override
    public int highestQuality() {
        return 98;
    }

    @Override
    public int typicalQuality() {
        return 91;
    }

    @Override
    public byte[] encode(PhotoImage image, int quality, JpegMetadata metadata) throws IOException {
        var photo = (DesktopPhoto) image;
        int width = photo.width(), height = photo.height();
        byte[] rgb = photo.rgb();
        try (var arena = Arena.ofConfined()) {
            var pixels = arena.allocate(4L * width * height);
            for (int i = 0, count = width * height; i < count; i++)
                pixels.set(UNALIGNED, 4L * i,
                        rgb[3 * i] & 0xff | (rgb[3 * i + 1] & 0xff) << 8 | (rgb[3 * i + 2] & 0xff) << 16);
            var out = arena.allocate(ADDRESS);
            long size = (long) encode.invokeExact(pixels, width, height, 4 * width, quality, out);
            if (size < 0)
                throw new IOException("The photo cannot be encoded");
            var data = out.get(ADDRESS, 0);
            byte[] result;
            try {
                result = data.reinterpret(size).toArray(JAVA_BYTE);
            } finally {
                free.invokeExact(data);
            }
            return metadata == null ? result : metadata.addTo(result);
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IOException(e);
        }
    }

    @Override
    public PhotoImage decode(byte[] data, PhotoImage source) throws IOException {
        return DesktopPhoto.read(data, ((DesktopPhoto) source).colorSpace());
    }

    @Override
    public PhotoImage create(PixelImage image) {
        return DesktopPhoto.of(image);
    }
}
