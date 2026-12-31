package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;

import com.github.ruediste.p2psync.photo.decoder.PhotoHelper;

/**
 * Decodes all formats: JPEG and PNG by Java, the others by the libraries installed on the
 * computer. Whether a library is missing is only noticed when it is needed.
 */
public final class DesktopPhotoSource implements PhotoSource, AutoCloseable {
    private final ImageIoPhotoSource imageIo = new ImageIoPhotoSource();
    private final PhotoHelper decoder;
    /** Converting a video takes long. Others can be viewed meanwhile. */
    private final PhotoHelper converter;

    /** @param directory for temporary files */
    public DesktopPhotoSource(Path directory) {
        decoder = new PhotoHelper(directory);
        converter = new PhotoHelper(directory);
    }

    public static DesktopPhotoSource create() {
        return new DesktopPhotoSource(TemporaryDirectory.defaultParent());
    }

    /** The file being converted is reported as not readable. */
    public void cancelConversion() {
        converter.cancelConversion();
    }

    @Override
    public boolean canDecode(PhotoFormat format) {
        return true;
    }

    @Override
    public Metadata readMetadata(PhotoFormat format, PhotoData data) throws UnreadablePhotoException {
        return imageIo.canDecode(format) ? imageIo.readMetadata(format, data) : decoder.readMetadata(format, data);
    }

    @Override
    public byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels) throws UnreadablePhotoException {
        return imageIo.canDecode(format) ? imageIo.createPreview(format, data, maxPixels)
                : decoder.createPreview(format, data, maxPixels);
    }

    @Override
    public Conversion convert(PhotoData data, String name, boolean mayCompress, OutputStream target)
            throws UnreadablePhotoException, IOException {
        return converter.convert(data, name, mayCompress, target);
    }

    /** Not done by the helper process, as only photos which Java can read are reduced. */
    @Override
    public byte[] reduce(PhotoData jpeg, PhotoQuality quality) {
        return MozJpegCodec.instance().map(codec -> JpegReduction.reduce(jpeg, quality, new ReductionPlatform(codec)))
                .orElse(null);
    }

    private record ReductionPlatform(PhotoCodec codec) implements JpegReduction.Platform {
        private static final long MAX_PIXELS = 100_000_000;
        /** The original and the result, each as image of Java and as {@link DesktopPhoto}. */
        private static final int BYTES_PER_PIXEL = 12;

        /** At most half of the memory is used. */
        @Override
        public long maxPixels() {
            return Math.min(MAX_PIXELS, Runtime.getRuntime().maxMemory() / 2 / BYTES_PER_PIXEL);
        }

        @Override
        public PhotoImage decode(byte[] jpeg) throws IOException {
            return DesktopPhoto.read(jpeg);
        }
    }

    @Override
    public void close() {
        decoder.close();
        converter.close();
    }
}
