package com.github.ruediste.p2psync.photo.decoder;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import javax.imageio.ImageIO;

import com.github.ruediste.p2psync.photo.Images;
import com.github.ruediste.p2psync.photo.PhotoSource.Conversion;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;

/** Converts files whose format is not supported as full file, see {@code doc/photos.md}. */
final class FileConverter {
    private static final float JPEG_QUALITY = 0.95f;
    /** How the other containers of videos start. MP4 and QuickTime are recognized by their first box. */
    private static final Set<String> VIDEO_HEADERS = Set.of("\u001A\u0045\u00DF\u00A3", "FLV\u0001", "OggS",
            "\u0030\u0026\u00B2\u0075", "\u0000\u0000\u0001\u00BA", "\u0000\u0000\u0001\u00B3");
    private static final Set<String> QUICKTIME_BOXES = Set.of("ftyp", "moov", "mdat", "wide", "free", "skip");
    private static final int TRANSPORT_PACKET_BYTES = 188;

    private final Ffmpeg ffmpeg;

    FileConverter(Path directory) {
        ffmpeg = new Ffmpeg(directory);
    }

    Conversion convert(Path file, String name, boolean mayCompress, Path target)
            throws UnreadablePhotoException, IOException {
        String header;
        try (var in = Files.newInputStream(file)) {
            header = new String(in.readNBytes(1024), StandardCharsets.ISO_8859_1);
        }
        if (header.startsWith("GIF8") || isBitmap(header))
            return header.startsWith("GIF8") && isAnimated(file) ? ffmpeg.convert(file, target, true, mayCompress)
                    : writePng(ImageIO.read(file.toFile()), target);
        // the others with this signature are supported
        if (header.startsWith("\u0089PNG"))
            return ffmpeg.convert(file, target, true, mayCompress);
        if (header.startsWith("RIFF") && header.startsWith("WEBP", 8))
            return convertAnimatedWebp(file, target);
        if (header.startsWith("II*\0") || header.startsWith("MM\0*"))
            return convertTiff(file, target);
        if (isVideo(header)) {
            boolean animation = header.startsWith("ftyp", 4) && Set.of("avis", "msf1", "hevc", "hevx").contains(
                    header.substring(8, 12));
            var result = isCanonRaw(header) ? Conversion.UNSUPPORTED
                    : ffmpeg.convert(file, target, animation, mayCompress);
            if (result != Conversion.UNSUPPORTED)
                return result;
        }
        // the formats of the cameras have different headers
        return isRawName(name) ? convertRaw(file, target) : Conversion.UNSUPPORTED;
    }

    private static boolean isVideo(String header) {
        return header.length() >= 12 && (VIDEO_HEADERS.contains(header.substring(0, 4))
                || QUICKTIME_BOXES.contains(header.substring(4, 8))
                || header.startsWith("RIFF") && header.startsWith("AVI ", 8)
                || header.length() > 2 * TRANSPORT_PACKET_BYTES && header.charAt(0) == 'G'
                        && header.charAt(TRANSPORT_PACKET_BYTES) == 'G'
                        && header.charAt(2 * TRANSPORT_PACKET_BYTES) == 'G');
    }

    private static boolean isCanonRaw(String header) {
        return header.startsWith("ftypcrx ", 4);
    }

    private static boolean isRawName(String name) {
        String extension = name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
        return Set.of("cr3", "crw", "raf", "rw2", "orf", "x3f", "mrw", "raw", "iiq", "srw").contains(extension);
    }

    /** The signature is short, so the size of the header is checked as well. */
    private static boolean isBitmap(String header) {
        return header.length() > 26 && header.startsWith("BM") && Set.of(12, 40, 52, 56, 64, 108, 124).contains(
                header.charAt(14) | header.charAt(15) << 8 | header.charAt(16) << 16 | header.charAt(17) << 24);
    }

    private static boolean isAnimated(Path file) throws UnreadablePhotoException {
        var reader = ImageIO.getImageReadersByFormatName("gif").next();
        try (var input = ImageIO.createImageInputStream(file.toFile())) {
            reader.setInput(input);
            try {
                reader.getWidth(1);
                return true;
            } catch (IndexOutOfBoundsException e) {
                return false;
            }
        } catch (IOException | RuntimeException e) {
            throw new UnreadablePhotoException(e.toString(), e);
        } finally {
            reader.dispose();
        }
    }

    private static Conversion writePng(BufferedImage image, Path target) throws UnreadablePhotoException, IOException {
        if (image == null)
            throw new UnreadablePhotoException("The image is damaged", null);
        ImageIO.write(image, "png", target.toFile());
        return Conversion.DONE;
    }

    private Conversion convertAnimatedWebp(Path file, Path target) throws UnreadablePhotoException, IOException {
        var sequence = ffmpeg.new ImageSequence();
        try (var decoder = new WebpDecoder(file)) {
            decoder.decodeFrames(sequence::add);
            sequence.write(target);
            return Conversion.DONE;
        } finally {
            sequence.delete();
        }
    }

    /** Many RAW formats are based on TIFF. They also contain smaller images, which must not be used. */
    private static Conversion convertTiff(Path file, Path target) throws UnreadablePhotoException, IOException {
        var result = convertRaw(file, target);
        if (result != Conversion.UNSUPPORTED)
            return result;
        var image = ImageIO.read(file.toFile());
        if (image == null)
            return Conversion.UNSUPPORTED;
        if (image.getColorModel().hasAlpha())
            return writePng(image, target);
        int orientation;
        try (var channel = FileChannel.open(file)) {
            orientation = com.github.ruediste.p2psync.photo.ExifReader.read(channel.map(FileChannel.MapMode.READ_ONLY, 0,
                    Math.min(channel.size(), Integer.MAX_VALUE))).orientation();
        }
        writeJpeg(Images.transform(image, orientation, Integer.MAX_VALUE), file, target);
        return Conversion.DONE;
    }

    private static Conversion convertRaw(Path file, Path target) throws UnreadablePhotoException, IOException {
        var image = RawDecoder.decode(file);
        if (image == null)
            return Conversion.UNSUPPORTED;
        writeJpeg(image, file, target);
        return Conversion.DONE;
    }

    private static void writeJpeg(BufferedImage image, Path file, Path target) throws IOException {
        var jpeg = new ByteArrayOutputStream();
        Images.writeJpeg(image, JPEG_QUALITY, jpeg);
        ByteBuffer original;
        try (var channel = FileChannel.open(file)) {
            original = channel.map(FileChannel.MapMode.READ_ONLY, 0, Math.min(channel.size(), Integer.MAX_VALUE));
        }
        try (var out = Files.newOutputStream(target)) {
            ExifWriter.insert(jpeg.toByteArray(), original, out);
        }
    }
}
