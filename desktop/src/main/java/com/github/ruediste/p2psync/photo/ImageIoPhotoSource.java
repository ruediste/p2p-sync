package com.github.ruediste.p2psync.photo;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.time.ZoneId;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageInputStreamImpl;

import com.github.ruediste.p2psync.photo.ExifReader.Exif;

/**
 * Decodes the formats supported by Java, which are JPEG and PNG. The others are decoded
 * by {@link DesktopPhotoSource}.
 */
public final class ImageIoPhotoSource implements PhotoSource {
    /** Reads from the storage as needed. */
    private static final class DataInput extends ImageInputStreamImpl {
        private static final int BUFFER_BYTES = 256 * 1024;
        private final PhotoData data;
        private byte[] buffer = {};
        private long bufferStart;

        DataInput(PhotoData data) {
            this.data = data;
        }

        @Override
        public int read() throws IOException {
            byte[] result = new byte[1];
            return read(result, 0, 1) < 0 ? -1 : result[0] & 0xFF;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            checkClosed();
            bitOffset = 0;
            if (length == 0)
                return 0;
            if (streamPos < bufferStart || streamPos >= bufferStart + buffer.length) {
                buffer = data.read(streamPos, BUFFER_BYTES);
                bufferStart = streamPos;
                if (buffer.length == 0)
                    return -1;
            }
            int start = (int) (streamPos - bufferStart);
            int count = Math.min(length, buffer.length - start);
            System.arraycopy(buffer, start, target, offset, count);
            streamPos += count;
            return count;
        }

        @Override
        public long length() {
            return data.size();
        }
    }

    private interface ReaderAction<T> {
        T apply(ImageReader reader) throws IOException;
    }

    @Override
    public boolean canDecode(PhotoFormat format) {
        return format == PhotoFormat.JPEG || format == PhotoFormat.PNG;
    }

    private static <T> T read(PhotoFormat format, PhotoData data, ReaderAction<T> action)
            throws UnreadablePhotoException {
        ImageReader reader = ImageIO.getImageReadersByFormatName(format.name()).next();
        try (ImageInputStream input = new DataInput(data)) {
            reader.setInput(input, false, true);
            return action.apply(reader);
        } catch (IOException | RuntimeException e) {
            // the readers throw various exceptions for damaged files
            throw new UnreadablePhotoException(e.toString(), e);
        } finally {
            reader.dispose();
        }
    }

    private static Exif exif(PhotoFormat format, PhotoData data) {
        return format == PhotoFormat.JPEG ? ExifReader.readJpeg(data) : new Exif(1, null, null);
    }

    @Override
    public Metadata readMetadata(PhotoFormat format, PhotoData data) throws UnreadablePhotoException {
        var exif = exif(format, data);
        // without a time zone, the photo is assumed to be taken where the computer is
        Long takenAt = exif.takenAt() == null ? null
                : exif.takenAt().atZone(exif.offset() == null ? ZoneId.systemDefault() : exif.offset()).toInstant()
                        .toEpochMilli();
        Integer offset = exif.takenAt() == null || exif.offset() == null ? null
                : Integer.valueOf(exif.offset().getTotalSeconds() / 60);
        return read(format, data, reader -> {
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            return new Metadata(exif.isTransposed() ? height : width, exif.isTransposed() ? width : height, takenAt,
                    offset, 0);
        });
    }

    @Override
    public byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels) throws UnreadablePhotoException {
        var exif = exif(format, data);
        BufferedImage image = read(format, data, reader -> {
            var parameters = reader.getDefaultReadParam();
            // decoding all pixels of a large photo requires hundreds of megabytes. Twice the
            // size is sufficient for a smooth result
            int step = Images.step(reader.getWidth(0), reader.getHeight(0), maxPixels);
            parameters.setSourceSubsampling(step, step, 0, 0);
            return reader.read(0, parameters);
        });
        try {
            return Images.preview(image, exif.orientation(), maxPixels);
        } catch (IOException e) {
            throw new UnreadablePhotoException(e.toString(), e);
        }
    }
}
