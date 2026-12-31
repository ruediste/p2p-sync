package com.github.ruediste.p2psync.photo.decoder;

import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.INT;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.LONG;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.POINTER;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.call;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.callInt;
import static com.github.ruediste.p2psync.photo.decoder.NativeLibrary.callPointer;

import java.lang.foreign.Arena;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SegmentAllocator;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;

import com.github.ruediste.p2psync.photo.ExifReader;
import com.github.ruediste.p2psync.photo.ExifReader.Exif;
import com.github.ruediste.p2psync.photo.Images;
import com.github.ruediste.p2psync.photo.PhotoFormat;
import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;

/** Reads HEIC and AVIF files using libheif. */
final class HeifDecoder implements AutoCloseable {
    private static final MemoryLayout ERROR = MemoryLayout.structLayout(INT, INT, POINTER);
    private static final int UNSUPPORTED_FEATURE = 4;
    private static final int UNSUPPORTED_CODEC = 3000;
    private static final int NO_CODEC_PLUGIN = 5;
    private static final int COLORSPACE_RGB = 1;
    private static final int CHROMA_RGB = 10;
    private static final int CHROMA_RGBA = 11;
    private static final int CHANNEL_INTERLEAVED = 10;
    private static final int MAX_METADATA_BYTES = 10_000_000;

    private final PhotoFormat format;
    private final NativeLibrary library;
    private final Arena arena = Arena.ofConfined();
    private final MemorySegment context;
    private MemorySegment handle = MemorySegment.NULL;

    HeifDecoder(PhotoFormat format, Path file) throws UnreadablePhotoException {
        this.format = format;
        library = NativeLibrary.load("libheif (package libheif1)", "libheif.so.1");
        context = callPointer(library.function("heif_context_alloc", POINTER));
        try {
            check(library.function("heif_context_read_from_file", ERROR, POINTER, POINTER, POINTER), context,
                    arena.allocateFrom(file.toString()), MemorySegment.NULL);
            var result = arena.allocate(POINTER);
            check(library.function("heif_context_get_primary_image_handle", ERROR, POINTER, POINTER), context, result);
            handle = result.get(ValueLayout.ADDRESS, 0);
        } catch (UnreadablePhotoException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private void check(java.lang.invoke.MethodHandle function, Object... arguments) throws UnreadablePhotoException {
        var all = new Object[arguments.length + 1];
        all[0] = (SegmentAllocator) arena;
        System.arraycopy(arguments, 0, all, 1, arguments.length);
        var error = (MemorySegment) call(function, all);
        int code = error.get(INT, 0);
        if (code == 0)
            return;
        int detail = error.get(INT, 4);
        // the codecs are separate packages, as not every distribution includes the one for HEIC
        if (code == UNSUPPORTED_FEATURE && detail == UNSUPPORTED_CODEC || code == NO_CODEC_PLUGIN)
            throw new MissingLibraryException(format == PhotoFormat.HEIC
                    ? "the decoder of libheif for HEIC (package libheif-plugin-libde265)"
                    : "the decoder of libheif for AVIF (package libheif-plugin-aomdec)");
        String message = error.get(ValueLayout.ADDRESS, 8).reinterpret(1000).getString(0);
        throw new UnreadablePhotoException("libheif: " + message + " (" + code + ", " + detail + ")", null);
    }

    int width() {
        return callInt(library.function("heif_image_handle_get_width", INT, POINTER), handle);
    }

    int height() {
        return callInt(library.function("heif_image_handle_get_height", INT, POINTER), handle);
    }

    /** The orientation has to be ignored, as libheif applies the one of the image. */
    Exif exif() {
        var type = arena.allocateFrom("Exif");
        var id = arena.allocate(INT);
        if (callInt(library.function("heif_image_handle_get_list_of_metadata_block_IDs", INT, POINTER, POINTER, POINTER,
                INT), handle, type, id, 1) < 1)
            return Exif.NONE;
        long size = (long) call(library.function("heif_image_handle_get_metadata_size", LONG, POINTER, INT), handle,
                id.get(INT, 0));
        if (size < 12 || size > MAX_METADATA_BYTES)
            return Exif.NONE;
        var data = arena.allocate(size);
        try {
            check(library.function("heif_image_handle_get_metadata", ERROR, POINTER, INT, POINTER), handle,
                    id.get(INT, 0), data);
        } catch (UnreadablePhotoException e) {
            return Exif.NONE;
        }
        // starts with the distance to the TIFF header
        long start = 4 + Integer.toUnsignedLong(data.get(INT.withOrder(java.nio.ByteOrder.BIG_ENDIAN), 0));
        return start >= size ? Exif.NONE : ExifReader.read(data.asSlice(start).asByteBuffer());
    }

    private byte[] iccProfile() throws UnreadablePhotoException {
        long size = (long) call(library.function("heif_image_handle_get_raw_color_profile_size", LONG, POINTER), handle);
        if (size <= 0 || size > MAX_METADATA_BYTES)
            return null;
        var data = arena.allocate(size);
        check(library.function("heif_image_handle_get_raw_color_profile", ERROR, POINTER, POINTER), handle, data);
        return data.toArray(ValueLayout.JAVA_BYTE);
    }

    DecodedImage decode(int maxPixels) throws UnreadablePhotoException {
        boolean alpha = callInt(library.function("heif_image_handle_has_alpha_channel", INT, POINTER), handle) != 0;
        var result = arena.allocate(POINTER);
        check(library.function("heif_decode_image", ERROR, POINTER, POINTER, INT, INT, POINTER), handle, result,
                COLORSPACE_RGB, alpha ? CHROMA_RGBA : CHROMA_RGB, MemorySegment.NULL);
        var image = result.get(ValueLayout.ADDRESS, 0);
        try {
            int width = callInt(library.function("heif_image_get_width", INT, POINTER, INT), image,
                    CHANNEL_INTERLEAVED);
            int height = callInt(library.function("heif_image_get_height", INT, POINTER, INT), image,
                    CHANNEL_INTERLEAVED);
            var strideTarget = arena.allocate(INT);
            var pixels = callPointer(library.function("heif_image_get_plane_readonly", POINTER, POINTER, INT, POINTER),
                    image, CHANNEL_INTERLEAVED, strideTarget);
            int stride = strideTarget.get(INT, 0);
            int channels = alpha ? 4 : 3;
            if (NativeLibrary.isNull(pixels) || width <= 0 || height <= 0 || stride < (long) width * channels)
                throw new UnreadablePhotoException("libheif: no pixels", null);
            var copy = DecodedImage.copy(pixels.reinterpret((long) stride * height), width, height, channels, stride,
                    Images.step(width, height, maxPixels), false);
            return new DecodedImage(DecodedImage.toSrgb(copy, iccProfile()), 1);
        } finally {
            call(library.function("heif_image_release", null, POINTER), image);
        }
    }

    @Override
    public void close() {
        if (!NativeLibrary.isNull(handle))
            call(library.function("heif_image_handle_release", null, POINTER), handle);
        call(library.function("heif_context_free", null, POINTER), context);
        arena.close();
    }
}
