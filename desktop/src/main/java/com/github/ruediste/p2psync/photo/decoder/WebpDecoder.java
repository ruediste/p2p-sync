package com.github.ruediste.p2psync.photo.decoder;

import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.INT;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.LONG;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.POINTER;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.call;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.callInt;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.callPointer;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;

import com.github.ruediste.p2psync.photo.ExifReader;
import com.github.ruediste.p2psync.photo.ExifReader.Exif;
import com.github.ruediste.p2psync.photo.Images;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;

/** Reads WebP files using libwebp. */
final class WebpDecoder implements AutoCloseable {
    private static final int DEMUX_ABI_VERSION = 0x0107;

    private final Arena arena = Arena.ofConfined();
    private final MemorySegment data;
    final int width;
    final int height;

    /** Reads the size, which also works for animations. */
    WebpDecoder(Path file) throws UnreadablePhotoException, IOException {
        try (var channel = FileChannel.open(file)) {
            data = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena);
        }
        try {
            var size = arena.allocate(INT, 2);
            if (callInt(library().function("WebPGetInfo", INT, POINTER, LONG, POINTER, POINTER), data, data.byteSize(),
                    size, size.asSlice(4)) == 0)
                throw new UnreadablePhotoException("libwebp: the file is damaged", null);
            width = size.get(INT, 0);
            height = size.get(INT, 4);
        } catch (UnreadablePhotoException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private static NativeLibrary library() throws UnreadablePhotoException {
        return NativeLibrary.load("libwebp (package libwebp7)", "libwebp.so.7");
    }

    /** The content of a chunk of the file, {@code null} if missing. */
    private ByteBuffer chunk(String type) {
        var file = data.asByteBuffer().order(ByteOrder.LITTLE_ENDIAN);
        long offset = 12;
        while (offset + 8 <= file.capacity()) {
            var name = new byte[4];
            file.get((int) offset, name);
            long length = Integer.toUnsignedLong(file.getInt((int) offset + 4));
            if (length > file.capacity() - offset - 8)
                return null;
            if (new String(name, java.nio.charset.StandardCharsets.ISO_8859_1).equals(type))
                return file.slice((int) offset + 8, (int) length);
            // padded to an even size
            offset += 8 + length + (length & 1);
        }
        return null;
    }

    Exif exif() {
        var chunk = chunk("EXIF");
        if (chunk == null || chunk.capacity() < 14)
            return Exif.NONE;
        // some programs also write the header used in JPEG files
        return ExifReader.read(chunk.get(0) == 'E' ? chunk.slice(6, chunk.capacity() - 6) : chunk);
    }

    DecodedImage decode(int maxPixels) throws UnreadablePhotoException {
        var library = library();
        var size = arena.allocate(INT, 2);
        var pixels = callPointer(library.function("WebPDecodeRGBA", POINTER, POINTER, LONG, POINTER, POINTER), data,
                data.byteSize(), size, size.asSlice(4));
        if (NativeLibrary.isNull(pixels))
            throw new UnreadablePhotoException("libwebp: the file is damaged", null);
        try {
            byte[] profile = null;
            var chunk = chunk("ICCP");
            if (chunk != null) {
                profile = new byte[chunk.capacity()];
                chunk.get(profile);
            }
            var image = DecodedImage.copy(pixels.reinterpret(4L * width * height), width, height, 4, 4L * width,
                    Images.step(width, height, maxPixels), false);
            return new DecodedImage(DecodedImage.toSrgb(image, profile), exif().orientation());
        } finally {
            call(library.function("WebPFree", null, POINTER), pixels);
        }
    }

    // ------------------------------------------------------------------
    // Animations
    // ------------------------------------------------------------------

    interface FrameConsumer {
        /** @param duration in milliseconds */
        void accept(BufferedImage image, int duration) throws IOException;
    }

    void decodeFrames(FrameConsumer consumer) throws UnreadablePhotoException, IOException {
        var library = NativeLibrary.load("libwebpdemux (package libwebpdemux2)", "libwebpdemux.so.2");
        var input = arena.allocate(16);
        input.set(ValueLayout.ADDRESS, 0, data);
        input.set(LONG, 8, data.byteSize());
        var decoder = callPointer(library.function("WebPAnimDecoderNewInternal", POINTER, POINTER, POINTER, INT), input,
                MemorySegment.NULL, DEMUX_ABI_VERSION);
        if (NativeLibrary.isNull(decoder))
            throw new UnreadablePhotoException("libwebp: the animation is damaged", null);
        try {
            // the size of the canvas is the first content
            var info = arena.allocate(INT, 9);
            callInt(library.function("WebPAnimDecoderGetInfo", INT, POINTER, POINTER), decoder, info);
            int canvasWidth = info.get(INT, 0);
            int canvasHeight = info.get(INT, 4);
            var hasMore = library.function("WebPAnimDecoderHasMoreFrames", INT, POINTER);
            var next = library.function("WebPAnimDecoderGetNext", INT, POINTER, POINTER, POINTER);
            var pixels = arena.allocate(POINTER);
            var end = arena.allocate(INT);
            int previous = 0;
            while (callInt(hasMore, decoder) != 0) {
                if (callInt(next, decoder, pixels, end) == 0)
                    throw new UnreadablePhotoException("libwebp: a frame is damaged", null);
                long size = 4L * canvasWidth * canvasHeight;
                consumer.accept(DecodedImage.copy(pixels.get(ValueLayout.ADDRESS, 0).reinterpret(size), canvasWidth,
                        canvasHeight, 4, 4L * canvasWidth, 1, false), end.get(INT, 0) - previous);
                previous = end.get(INT, 0);
            }
        } finally {
            call(library.function("WebPAnimDecoderDelete", null, POINTER), decoder);
        }
    }

    @Override
    public void close() {
        arena.close();
    }
}
