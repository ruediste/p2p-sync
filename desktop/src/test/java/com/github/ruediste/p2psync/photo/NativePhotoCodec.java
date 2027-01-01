package com.github.ruediste.p2psync.photo;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;

/**
 * JPEG by jpegli or mozjpeg, and AVIF by libaom. The library is built by
 * <code>spikes/photo-reduction/native/build_encoders.sh linux</code>, and not
 * part of the application.
 */
final class NativePhotoCodec implements PhotoCodec {
    enum Format {
        JPEGLI("jpegli", 50, 98, 91), MOZJPEG("mozjpeg", 50, 98, 91), AVIF("avif", 40, 98, 82);

        private final String name;
        private final int lowest;
        private final int highest;
        private final int typical;

        Format(String name, int lowest, int highest, int typical) {
            this.name = name;
            this.lowest = lowest;
            this.highest = highest;
            this.typical = typical;
        }
    }

    private static final int AVIF_SPEED = 6;

    private final Format format;
    private final boolean fullColor;
    private final int threads;
    private final MethodHandle encodeJpeg;
    private final MethodHandle encodeAvif;
    private final MethodHandle decodeAvif;
    private final MethodHandle free;

    /**
     * @param fullColor whether colors have the full resolution (4:4:4) instead of half
     *                  of it (4:2:0)
     */
    NativePhotoCodec(Path library, Format format, boolean fullColor, int threads) {
        this.format = format;
        this.fullColor = fullColor;
        this.threads = threads;
        var linker = Linker.nativeLinker();
        var symbols = SymbolLookup.libraryLookup(library, Arena.global());
        encodeJpeg = linker.downcallHandle(symbols.find(format == Format.MOZJPEG ? "encoders_mozjpeg" : "encoders_jpegli").orElseThrow(),
                FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, ADDRESS));
        encodeAvif = linker.downcallHandle(symbols.find("encoders_avif").orElseThrow(),
                FunctionDescriptor.of(JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT,
                        ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT, ADDRESS));
        decodeAvif = linker.downcallHandle(symbols.find("encoders_decode_avif").orElseThrow(),
                FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, JAVA_INT, JAVA_INT));
        free = linker.downcallHandle(symbols.find("encoders_free").orElseThrow(), FunctionDescriptor.ofVoid(ADDRESS));
    }

    @Override
    public String name() {
        return format.name + (fullColor ? "444" : "420");
    }

    /** Larger AVIF files are divided into cells, which requires an even size for 4:2:0. */
    @Override
    public boolean supports(int width, int height) {
        return format != Format.AVIF || fullColor || width % 2 == 0 && height % 2 == 0;
    }

    @Override
    public int lowestQuality() {
        return format.lowest;
    }

    @Override
    public int highestQuality() {
        return format.highest;
    }

    @Override
    public int typicalQuality() {
        return format.typical;
    }

    @Override
    public byte[] encode(PhotoImage image, int quality, JpegMetadata metadata) throws IOException {
        var photo = (DesktopPhoto) image;
        int width = photo.width(), height = photo.height(), stride = 4 * width, color = fullColor ? 1 : 0;
        byte[] rgb = photo.rgb();
        try (var arena = Arena.ofConfined()) {
            var pixels = arena.allocate((long) stride * height);
            for (int i = 0, count = width * height; i < count; i++)
                pixels.set(JAVA_INT.withByteAlignment(1), 4L * i,
                        rgb[3 * i] & 0xff | (rgb[3 * i + 1] & 0xff) << 8 | (rgb[3 * i + 2] & 0xff) << 16 | 0xff000000);
            var out = arena.allocate(ADDRESS);
            long size;
            if (format != Format.AVIF)
                size = (long) encodeJpeg.invokeExact(pixels, width, height, stride, quality, color, out);
            else {
                var exif = copy(arena, metadata == null ? null : metadata.exif());
                var xmp = copy(arena, metadata == null ? null : metadata.xmp());
                var profile = copy(arena, metadata == null ? null : metadata.colorProfile());
                size = (long) encodeAvif.invokeExact(pixels, width, height, stride, quality, color, AVIF_SPEED, threads, exif,
                        (int) exif.byteSize(), xmp, (int) xmp.byteSize(), profile, (int) profile.byteSize(), out);
            }
            if (size < 0)
                throw new IOException("The photo cannot be encoded by " + name());
            var data = out.get(ADDRESS, 0);
            byte[] result = data.reinterpret(size).toArray(JAVA_BYTE);
            free.invokeExact(data);
            return format != Format.AVIF && metadata != null ? metadata.addTo(result) : result;
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IOException(e);
        }
    }

    private static MemorySegment copy(Arena arena, byte[] data) {
        return data == null ? MemorySegment.NULL : arena.allocateFrom(JAVA_BYTE, data);
    }

    @Override
    public PhotoImage decode(byte[] data, PhotoImage source) throws IOException {
        if (format != Format.AVIF)
            return DesktopPhoto.read(data, ((DesktopPhoto) source).colorSpace());
        int width = source.width(), height = source.height();
        try (var arena = Arena.ofConfined()) {
            var pixels = arena.allocate(4L * width * height);
            if ((int) decodeAvif.invokeExact(arena.allocateFrom(JAVA_BYTE, data), (long) data.length, pixels, width, height) != 0)
                throw new IOException("The AVIF file cannot be decoded");
            var rgb = new byte[Math.multiplyExact(3, width * height)];
            for (int i = 0; i < width * height; i++) {
                int pixel = pixels.get(JAVA_INT.withByteAlignment(1), 4L * i);
                rgb[3 * i] = (byte) pixel;
                rgb[3 * i + 1] = (byte) (pixel >> 8);
                rgb[3 * i + 2] = (byte) (pixel >> 16);
            }
            return new DesktopPhoto(width, height, rgb, ((DesktopPhoto) source).colorSpace());
        } catch (IOException | RuntimeException | Error e) {
            throw e;
        } catch (Throwable e) {
            throw new IOException(e);
        }
    }

    @Override
    public PhotoImage create(PixelImage image) {
        return DesktopPhoto.of(image);
    }
}
