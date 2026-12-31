package com.github.ruediste.p2psync.photo.decoder;

import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.FLOAT;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.INT;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.POINTER;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.call;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.callInt;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.callPointer;

import java.awt.image.BufferedImage;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;

import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;

/** Develops RAW files of cameras using LibRaw. */
final class RawDecoder {
    private static final int FILE_UNSUPPORTED = -2;
    private static final int BITMAP = 2;
    /** Of the structure containing the result, before the pixels. */
    private static final int HEADER_BYTES = 16;

    private RawDecoder() {
    }

    /**
     * An image in full resolution, with the orientation applied.
     *
     * @return {@code null} if it is not a RAW file
     */
    static BufferedImage decode(Path file) throws UnreadablePhotoException {
        var library = NativeLibrary.load("LibRaw (package libraw)", "libraw.so.25", "libraw.so.24", "libraw.so.23",
                "libraw.so.22", "libraw.so.20", "libraw.so");
        var raw = callPointer(library.function("libraw_init", POINTER, INT), 0);
        try (var arena = Arena.ofConfined()) {
            int error = callInt(library.function("libraw_open_file", INT, POINTER, POINTER), raw,
                    arena.allocateFrom(file.toString()));
            if (error == FILE_UNSUPPORTED)
                return null;
            check(library, error);
            // the white balance chosen by the camera
            var getMultiplier = library.function("libraw_get_cam_mul", FLOAT, POINTER, INT);
            var setMultiplier = library.function("libraw_set_user_mul", null, POINTER, INT, FLOAT);
            if ((float) call(getMultiplier, raw, 0) > 0) {
                for (int i = 0; i < 4; i++)
                    call(setMultiplier, raw, i, call(getMultiplier, raw, i));
            }
            call(library.function("libraw_set_output_color", null, POINTER, INT), raw, 1); // sRGB
            call(library.function("libraw_set_output_bps", null, POINTER, INT), raw, 8);
            check(library, callInt(library.function("libraw_unpack", INT, POINTER), raw));
            check(library, callInt(library.function("libraw_dcraw_process", INT, POINTER), raw));
            var errorTarget = arena.allocate(INT);
            var image = callPointer(library.function("libraw_dcraw_make_mem_image", POINTER, POINTER, POINTER), raw,
                    errorTarget);
            if (NativeLibrary.isNull(image)) {
                check(library, errorTarget.get(INT, 0));
                throw new UnreadablePhotoException("LibRaw: no image", null);
            }
            try {
                return copy(image.reinterpret(HEADER_BYTES));
            } finally {
                call(library.function("libraw_dcraw_clear_mem", null, POINTER), image);
            }
        } finally {
            call(library.function("libraw_close", null, POINTER), raw);
        }
    }

    private static BufferedImage copy(MemorySegment header) throws UnreadablePhotoException {
        int height = Short.toUnsignedInt(header.get(ValueLayout.JAVA_SHORT, 4));
        int width = Short.toUnsignedInt(header.get(ValueLayout.JAVA_SHORT, 6));
        int colors = header.get(ValueLayout.JAVA_SHORT, 8);
        int bits = header.get(ValueLayout.JAVA_SHORT, 10);
        if (header.get(INT, 0) != BITMAP || bits != 8 || colors != 3 && colors != 1)
            throw new UnreadablePhotoException("LibRaw: unexpected result", null);
        long stride = (long) width * colors;
        var pixels = header.reinterpret(HEADER_BYTES + stride * height).asSlice(HEADER_BYTES);
        if (colors == 3)
            return DecodedImage.copy(pixels, width, height, 3, stride, 1, false);
        var result = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        result.getRaster().setDataElements(0, 0, width, height, pixels.toArray(ValueLayout.JAVA_BYTE));
        return result;
    }

    private static void check(NativeLibrary library, int error) throws UnreadablePhotoException {
        if (error != 0)
            throw new UnreadablePhotoException("LibRaw: " + callPointer(library.function("libraw_strerror", POINTER,
                    INT), error).reinterpret(1000).getString(0), null);
    }
}
