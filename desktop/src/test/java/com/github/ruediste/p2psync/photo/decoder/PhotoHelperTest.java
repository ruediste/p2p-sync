package com.github.ruediste.p2psync.photo.decoder;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.photo.DesktopPhotoSource;
import com.github.ruediste.p2psync.photo.PhotoData;
import com.github.ruediste.p2psync.photo.PhotoFormat;
import com.github.ruediste.p2psync.photo.PhotoFormats;
import com.github.ruediste.p2psync.photo.PhotoSource.Conversion;
import com.github.ruediste.p2psync.photo.PhotoSource.Metadata;
import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;

/**
 * Tests decoding and converting files by the helper process, using the libraries of this
 * computer. Tests are skipped if a library is not installed.
 */
@Tag("integration") // starts processes
class PhotoHelperTest {
    private static final long TIME = Instant.parse("2024-05-01T10:00:00Z").toEpochMilli();

    @TempDir
    Path directory;
    private PhotoHelper helper;

    @BeforeEach
    void setUp() {
        helper = new PhotoHelper(directory.resolve("work"));
    }

    @AfterEach
    void tearDown() throws IOException {
        helper.close();
        if (Files.exists(directory.resolve("work"))) {
            try (var files = Files.list(directory.resolve("work"))) {
                assertEquals(0, files.count());
            }
        }
    }

    private interface Action<T> {
        T run() throws Exception;
    }

    private static <T> T withLibrary(Action<T> action) throws Exception {
        try {
            return action.run();
        } catch (MissingLibraryException e) {
            assumeTrue(false, e.getMessage());
            throw e;
        }
    }

    private static byte[] resource(String name) throws IOException {
        try (var in = PhotoHelperTest.class.getResourceAsStream("/photo/" + name)) {
            return in.readAllBytes();
        }
    }

    private static void assertColor(Color expected, BufferedImage image, double x, double y) {
        var actual = new Color(image.getRGB((int) (x * image.getWidth()), (int) (y * image.getHeight())));
        assertTrue(Math.abs(actual.getRed() - expected.getRed()) < 60 && Math.abs(actual.getGreen() - expected.getGreen()) < 60
                && Math.abs(actual.getBlue() - expected.getBlue()) < 60, () -> actual + " instead of " + expected);
    }

    private static BufferedImage decode(byte[] file) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(file));
    }

    /**
     * Reads a photo of each format, with a red stripe on the left side of a blue image. Verifies
     * the size, the time, and the colors of the preview. The WebP file has to be rotated.
     */
    @Test
    void photosAreDecoded() throws Exception {
        for (var format : List.of(PhotoFormat.AVIF, PhotoFormat.WEBP, PhotoFormat.HEIC)) {
            var data = PhotoData.of(resource("sample." + format.extension));
            assertEquals(format, PhotoFormats.detect(data));
            boolean rotated = format == PhotoFormat.WEBP;
            assertEquals(rotated ? new Metadata(200, 400, TIME, 120, 0) : new Metadata(400, 200, TIME, 120, 0),
                    withLibrary(() -> helper.readMetadata(format, data)));
            var preview = decode(withLibrary(() -> helper.createPreview(format, data, 100)));
            assertEquals(rotated ? 50 : 100, preview.getWidth());
            assertEquals(rotated ? 100 : 50, preview.getHeight());
            assertColor(Color.RED, preview, rotated ? 0.9 : 0.1, 0.1);
            assertColor(Color.BLUE, preview, 0.5, 0.9);
        }
    }

    /** Verifies that damaged files are refused, and that the process continues with the next one. */
    @Test
    void damagedFiles() throws Exception {
        var random = new Random(1);
        for (var format : List.of(PhotoFormat.AVIF, PhotoFormat.WEBP, PhotoFormat.HEIC, PhotoFormat.MP4)) {
            byte[] file = format == PhotoFormat.MP4 ? new byte[1000] : resource("sample." + format.extension);
            byte[] damaged = java.util.Arrays.copyOf(file, file.length / 3);
            assertThrows(UnreadablePhotoException.class, () -> withLibrary(() -> helper.createPreview(format, PhotoData.of(
                    damaged), 100)));
            for (int i = 0; i < 20; i++) {
                byte[] changed = file.clone();
                for (int k = 0; k < 5; k++)
                    changed[random.nextInt(file.length)] = (byte) random.nextInt();
                try {
                    decode(helper.createPreview(format, PhotoData.of(changed), 100));
                } catch (UnreadablePhotoException e) {
                    // depends on what was changed
                }
            }
        }
        var data = PhotoData.of(resource("sample.webp"));
        assertNotNull(withLibrary(() -> helper.createPreview(PhotoFormat.WEBP, data, 100)));
    }

    /**
     * The process crashes while it is idle, and is stopped as a file takes too long. Verifies
     * that the latter only affects this file.
     */
    @Test
    void crashAndTimeout() throws Exception {
        var data = PhotoData.of(resource("sample.webp"));
        withLibrary(() -> helper.createPreview(PhotoFormat.WEBP, data, 100));
        helper.process().destroyForcibly().waitFor();
        assertNotNull(helper.createPreview(PhotoFormat.WEBP, data, 100));
        helper.setDecodeTimeout(Duration.ZERO);
        var process = helper.process();
        var error = assertThrows(UnreadablePhotoException.class,
                () -> helper.createPreview(PhotoFormat.WEBP, data, 100));
        assertFalse(error instanceof MissingLibraryException);
        assertTrue(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS));
        helper.setDecodeTimeout(Duration.ofMinutes(1));
        assertNotNull(helper.createPreview(PhotoFormat.WEBP, data, 100));
    }

    // ------------------------------------------------------------------
    // Converting
    // ------------------------------------------------------------------

    private byte[] convert(byte[] file, String name) throws Exception {
        var target = new ByteArrayOutputStream();
        assertEquals(Conversion.DONE, withLibrary(() -> helper.convert(PhotoData.of(file), name, true, target)));
        return target.toByteArray();
    }

    private byte[] ffmpeg(String extension, String... arguments) throws Exception {
        var file = directory.resolve("video." + extension);
        var command = new ArrayList<>(List.of("ffmpeg", "-v", "error", "-y"));
        command.addAll(List.of(arguments));
        command.add(file.toString());
        try {
            assertEquals(0, new ProcessBuilder(command).inheritIO().start().waitFor());
        } catch (IOException e) {
            assumeTrue(false, "FFmpeg is not installed");
        }
        return Files.readAllBytes(file);
    }

    private Metadata assertVideo(byte[] file, int width, int height, int duration) throws UnreadablePhotoException {
        var data = PhotoData.of(file);
        assertEquals(PhotoFormat.MP4, PhotoFormats.detect(data));
        var metadata = helper.readMetadata(PhotoFormat.MP4, data);
        assertEquals(width, metadata.width());
        assertEquals(height, metadata.height());
        assertEquals(duration, metadata.duration(), 150);
        return metadata;
    }

    /** Verifies that images without animation are converted without loss, and that other files are refused. */
    @Test
    void imagesAreConverted() throws Exception {
        var image = new BufferedImage(30, 20, BufferedImage.TYPE_INT_RGB);
        image.setRGB(3, 4, 0x123456);
        for (String format : List.of("gif", "bmp")) {
            var file = new ByteArrayOutputStream();
            ImageIO.write(image, format, file);
            byte[] converted = convert(file.toByteArray(), "x." + format);
            assertEquals(PhotoFormat.PNG, PhotoFormats.detect(PhotoData.of(converted)));
            assertEquals(0xFF123456, decode(converted).getRGB(3, 4));
        }
        for (String text : List.of("BMW is not an image", "This is only a text", "")) {
            var target = new ByteArrayOutputStream();
            assertEquals(Conversion.UNSUPPORTED, helper.convert(PhotoData.of(text.getBytes()), "x.txt", true, target));
            assertEquals(0, target.size());
        }
    }

    /** Verifies that animations become videos with the durations and colors of their images. */
    @Test
    void animationsAreConverted() throws Exception {
        for (String name : List.of("animated.webp", "animated.png")) {
            byte[] converted = convert(resource(name), name);
            assertVideo(converted, 100, 60, 1000);
            assertColor(Color.RED, decode(helper.createPreview(PhotoFormat.MP4, PhotoData.of(converted), 100)), 0.1, 0.5);
        }
        byte[] gif = ffmpeg("gif", "-f", "lavfi", "-i", "testsrc=size=101x61:rate=10:duration=1");
        // the size has to be even
        assertVideo(convert(gif, "x.gif"), 102, 62, 1000);
    }

    /**
     * Converts a small RAW file with a red stripe. Verifies that all pixels, the colors, the time and
     * the location are preserved.
     */
    @Test
    void rawIsDeveloped() throws Exception {
        byte[] converted = convert(resource("sample.dng"), "x.dng");
        var data = PhotoData.of(converted);
        assertEquals(PhotoFormat.JPEG, PhotoFormats.detect(data));
        var source = new DesktopPhotoSource(directory.resolve("unused"));
        assertEquals(new Metadata(160, 120, TIME, 120, 0), source.readMetadata(PhotoFormat.JPEG, data));
        var image = decode(converted);
        var left = new Color(image.getRGB(20, 60));
        var right = new Color(image.getRGB(120, 60));
        assertTrue(left.getRed() > left.getBlue() + 100 && right.getBlue() > right.getRed() + 100,
                () -> left + " " + right);
        String content = new String(converted, java.nio.charset.StandardCharsets.ISO_8859_1);
        assertTrue(content.contains("TestCamera"));
        // 47 degrees and 3 minutes north
        assertTrue(content.contains("\0\0\0\57\0\0\0\1\0\0\0\3\0\0\0\1"));
    }

    /**
     * Converts videos of other containers and codecs. Verifies that supported codecs are copied
     * without compressing them again, that others are only converted if this is allowed, and that
     * the time and the rotation are preserved.
     */
    @Test
    void videosAreConverted() throws Exception {
        String[] source = { "-f", "lavfi", "-i", "testsrc=size=320x180:rate=10:duration=2", "-f", "lavfi", "-i",
                "sine=duration=2" };
        for (String codec : List.of("libx264", "libvpx-vp9", "libx265")) {
            byte[] file = ffmpeg("mkv", concat(source, "-c:v", codec, "-pix_fmt", "yuv420p", "-c:a", "libopus",
                    "-metadata", "creation_time=2024-05-01T10:00:00Z"));
            var target = new ByteArrayOutputStream();
            assertEquals(Conversion.DONE, helper.convert(PhotoData.of(file), "x.mkv", false, target));
            assertEquals(TIME, assertVideo(target.toByteArray(), 320, 180, 2000).takenAt());
            assertEquals(frames(file), frames(target.toByteArray()));
        }
        byte[] vp8 = ffmpeg("webm", concat(source, "-c:v", "libvpx", "-c:a", "libvorbis"));
        assertEquals(Conversion.POSTPONED, helper.convert(PhotoData.of(vp8), "x.webm", false,
                new ByteArrayOutputStream()));
        assertNull(assertVideo(convert(vp8, "x.webm"), 320, 180, 2000).takenAt());

        ffmpeg("mov", concat(source, "-c:v", "libx264", "-pix_fmt", "yuv420p"));
        Files.move(directory.resolve("video.mov"), directory.resolve("source.mov"));
        byte[] rotated = ffmpeg("mov", "-display_rotation", "90", "-i", directory.resolve("source.mov").toString(), "-c",
                "copy", "-metadata", "location=+47.0500+008.3000/", "-movflags", "use_metadata_tags");
        assertNull(PhotoFormats.detect(PhotoData.of(rotated)));
        byte[] converted = convert(rotated, "x.mov");
        assertVideo(converted, 180, 320, 2000);
        var file = Files.write(directory.resolve("converted"), converted);
        var probe = new ProcessBuilder("ffprobe", "-v", "error", "-show_format", file.toString()).start();
        assertTrue(new String(probe.getInputStream().readAllBytes()).contains("location=+47.0500+008.3000"));
        var preview = decode(helper.createPreview(PhotoFormat.MP4, PhotoData.of(converted), 160));
        assertEquals(90, preview.getWidth());
    }

    /** Cancels compressing a video which would take long. Verifies that it ends soon. */
    @Test
    void conversionIsCancelled() throws Exception {
        byte[] file = ffmpeg("webm", "-f", "lavfi", "-i", "testsrc=size=1920x1080:rate=30:duration=20", "-c:v", "libvpx",
                "-deadline", "realtime", "-cpu-used", "16", "-b:v", "1M");
        var started = System.nanoTime();
        var cancel = Thread.ofVirtual().start(() -> {
            try {
                while (helper.process() == null || helper.process().descendants().findAny().isEmpty())
                    Thread.sleep(10);
            } catch (InterruptedException e) {
                return;
            }
            helper.cancelConversion();
        });
        var error = assertThrows(UnreadablePhotoException.class,
                () -> helper.convert(PhotoData.of(file), "x.webm", true, new ByteArrayOutputStream()));
        assertFalse(error instanceof MissingLibraryException);
        cancel.join();
        assertTrue(System.nanoTime() - started < Duration.ofSeconds(10).toNanos());
    }

    private static String[] concat(String[] first, String... second) {
        var result = new ArrayList<>(List.of(first));
        result.addAll(List.of(second));
        return result.toArray(String[]::new);
    }

    /** The hashes of the decoded images. */
    private List<String> frames(byte[] video) throws Exception {
        var file = Files.write(directory.resolve("frames.input"), video);
        var process = new ProcessBuilder("ffmpeg", "-v", "error", "-i", file.toString(), "-map", "0:v", "-f",
                "framemd5", "-").start();
        var lines = new String(process.getInputStream().readAllBytes()).lines().filter(line -> !line.startsWith("#"))
                .map(line -> line.substring(line.lastIndexOf(',') + 1).strip()).toList();
        assertEquals(20, lines.size());
        return lines;
    }

    // ------------------------------------------------------------------
    // Sandbox
    // ------------------------------------------------------------------

    /**
     * Runs a program in the sandbox, instead of the decoder. Verifies that it can neither read
     * nor change files outside of its directory, nor create a connection, and that it can do so
     * without the sandbox.
     */
    @Test
    void sandboxIsRestricted() throws Exception {
        var secret = Files.writeString(directory.resolve("device.db"), "secret");
        var work = Files.createDirectory(directory.resolve("sandbox"));
        String script = "cat " + secret + " > own; echo changed > " + secret + "; echo $? > written; "
                + "(exec 3<>/dev/tcp/127.0.0.1/1) 2> connection; true";
        var shell = List.of("/bin/bash", "-c", script);
        assertEquals(0, new ProcessBuilder(shell).directory(work.toFile()).start().waitFor());
        assertEquals("secret", Files.readString(work.resolve("own")));
        assertEquals("0", Files.readString(work.resolve("written")).strip());
        assertTrue(Files.readString(work.resolve("connection")).contains("refused"));

        Files.writeString(secret, "secret");
        var classes = Path.of(SandboxMain.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        var core = Path.of(PhotoFormat.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp", classes + java.io.File.pathSeparator + core,
                SandboxMain.class.getName(), work.toString(), "0"));
        command.addAll(shell);
        int result = new ProcessBuilder(command).directory(work.toFile()).start().waitFor();
        assumeTrue(result != SandboxMain.NOT_SUPPORTED, "Landlock is not supported");
        assertEquals(0, result);
        assertArrayEquals(new byte[0], Files.readAllBytes(work.resolve("own")));
        assertEquals("1", Files.readString(work.resolve("written")).strip());
        assertEquals("secret", Files.readString(secret));
        assertTrue(Files.readString(work.resolve("connection")).contains("Permission denied"));
    }
}
