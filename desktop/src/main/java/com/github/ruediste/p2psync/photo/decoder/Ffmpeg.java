package com.github.ruediste.p2psync.photo.decoder;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

import com.github.ruediste.p2psync.photo.FilePhotoData;
import com.github.ruediste.p2psync.photo.PhotoFormat;
import com.github.ruediste.p2psync.photo.PhotoFormats;
import com.github.ruediste.p2psync.photo.PhotoSource.Conversion;
import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;

/** Reads and converts videos and animated images, using the programs of FFmpeg. */
final class Ffmpeg {
    private static final Set<String> COPIED_VIDEO = Set.of("h264", "hevc", "vp9", "av1");
    private static final Set<String> COPIED_AUDIO = Set.of("aac", "opus");
    private static final Pattern MISSING_CODEC = Pattern.compile("(?i)(unknown (en|de)coder|(en|de)coder .*not found"
            + "|no decoder|decoding requested, but no decoder)");
    private static final int MAX_MESSAGE_LENGTH = 500;
    /** A lower number means a better quality. No difference is visible with 18. */
    private static final String H264_QUALITY = "18";

    private final Path directory;

    /** @param directory for temporary files */
    Ffmpeg(Path directory) {
        this.directory = directory;
    }

    // ------------------------------------------------------------------
    // Programs
    // ------------------------------------------------------------------

    private String run(String program, List<String> arguments) throws UnreadablePhotoException, IOException {
        var command = new ArrayList<String>();
        command.add(program);
        command.addAll(List.of("-v", "error", "-hide_banner"));
        command.addAll(arguments);
        var errors = directory.resolve("ffmpeg-errors");
        Process process;
        try {
            process = new ProcessBuilder(command).directory(directory.toFile()).redirectError(errors.toFile())
                    .redirectInput(ProcessBuilder.Redirect.from(Path.of("/dev/null").toFile())).start();
        } catch (IOException e) {
            throw new MissingLibraryException("FFmpeg (package ffmpeg)");
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int result;
        try {
            result = process.waitFor();
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        if (result == 0)
            return output;
        String message = new String(Files.readAllBytes(errors), StandardCharsets.UTF_8).strip();
        if (MISSING_CODEC.matcher(message).find())
            throw new MissingLibraryException("the complete version of FFmpeg, with the codecs of this file");
        throw new UnreadablePhotoException(program + ": "
                + message.substring(0, Math.min(message.length(), MAX_MESSAGE_LENGTH)), null);
    }

    // ------------------------------------------------------------------
    // Reading
    // ------------------------------------------------------------------

    /**
     * @param width    with the rotation applied
     * @param duration in milliseconds
     * @param takenAt  in milliseconds since 1970-01-01, {@code null} if not known
     * @param location as defined by ISO 6709, {@code null} if not known
     */
    record Video(int width, int height, long duration, Long takenAt, String videoCodec, String audioCodec,
            String location) {
    }

    /** @return {@code null} if the file does not contain a video */
    Video probe(Path file) throws UnreadablePhotoException, IOException {
        var values = new HashMap<String, String>();
        run("ffprobe", List.of("-protocol_whitelist", "file", "-show_format", "-show_streams", "-of", "flat",
                "-i", file.toString())).lines().forEach(line -> {
                    int separator = line.indexOf('=');
                    if (separator > 0)
                        values.put(line.substring(0, separator), unquote(line.substring(separator + 1)));
                });
        String video = null;
        String audio = null;
        for (int i = 0; values.containsKey("streams.stream." + i + ".index"); i++) {
            String stream = "streams.stream." + i + ".";
            String type = values.get(stream + "codec_type");
            // the cover of an audio file is not a video
            if ("video".equals(type) && video == null && !"1".equals(values.get(stream + "disposition.attached_pic")))
                video = stream;
            if ("audio".equals(type) && audio == null)
                audio = stream;
        }
        if (video == null)
            return null;
        int width = (int) number(values, video + "width");
        int height = (int) number(values, video + "height");
        if (width <= 0 || height <= 0)
            throw new UnreadablePhotoException("ffprobe: the size of the video is missing", null);
        double rotation = 0;
        for (int i = 0; i < 10; i++)
            rotation += number(values, video + "side_data_list.side_data." + i + ".rotation");
        boolean transposed = Math.abs(Math.round(rotation / 90)) % 2 == 1;
        double seconds = number(values, "format.duration");
        return new Video(transposed ? height : width, transposed ? width : height, Math.max(1, Math.round(seconds * 1000)),
                takenAt(values), values.get(video + "codec_name"), audio == null ? null
                        : values.getOrDefault(audio + "codec_name", "unknown"), location(values));
    }

    private static String unquote(String value) {
        return value.length() < 2 || !value.startsWith("\"") ? value
                : value.substring(1, value.length() - 1).replaceAll("\\\\(.)", "$1");
    }

    private static double number(Map<String, String> values, String name) {
        try {
            return Double.parseDouble(values.getOrDefault(name, "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Long takenAt(Map<String, String> values) {
        try {
            long result = Instant.parse(values.getOrDefault("format.tags.creation_time", "")).toEpochMilli();
            // cameras without a set clock write the start of an epoch
            return result > 0 ? result : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static String location(Map<String, String> values) {
        for (String name : List.of("location", "com_apple_quicktime_location_ISO6709")) {
            String value = values.get("format.tags." + name);
            if (value != null)
                return value;
        }
        return null;
    }

    /** The first image of a video, with the rotation applied. */
    BufferedImage stillImage(Path file) throws UnreadablePhotoException, IOException {
        var target = directory.resolve("still.png");
        try {
            run("ffmpeg", List.of("-protocol_whitelist", "file", "-i", file.toString(), "-map", "0:V:0", "-frames:v", "1",
                    "-f", "image2", "-c:v", "png", "-pix_fmt", "rgb24", "-y", target.toString()));
            var result = Files.exists(target) ? ImageIO.read(target.toFile()) : null;
            if (result == null)
                throw new UnreadablePhotoException("ffmpeg: the video does not contain an image", null);
            return result;
        } finally {
            Files.deleteIfExists(target);
        }
    }

    // ------------------------------------------------------------------
    // Converting
    // ------------------------------------------------------------------

    /**
     * Converts a video to MP4. The video and sound are copied if possible.
     *
     * @param animation whether it is an animated image, which has no sound and usually no
     *                  metadata
     */
    Conversion convert(Path file, Path target, boolean animation, boolean mayCompress)
            throws UnreadablePhotoException, IOException {
        var video = probe(file);
        if (video == null)
            return Conversion.UNSUPPORTED;
        if (!animation && COPIED_VIDEO.contains(video.videoCodec)) {
            try {
                write(file, target, video, true, false);
                if (PhotoFormats.detect(FilePhotoData.of(target)) == PhotoFormat.MP4)
                    return Conversion.DONE;
            } catch (MissingLibraryException e) {
                throw e;
            } catch (UnreadablePhotoException e) {
                // some containers do not have the timestamps needed for MP4
            }
        }
        // an animation is short
        if (!mayCompress && !animation)
            return Conversion.POSTPONED;
        write(file, target, video, false, animation);
        return PhotoFormats.detect(FilePhotoData.of(target)) == PhotoFormat.MP4 ? Conversion.DONE
                : Conversion.UNSUPPORTED;
    }

    private void write(Path file, Path target, Video video, boolean copy, boolean animation)
            throws UnreadablePhotoException, IOException {
        var arguments = new ArrayList<>(List.of("-protocol_whitelist", "file", "-i", file.toString(), "-map", "0:V:0",
                "-map", "0:a:0?", "-map_metadata", "0", "-map_chapters", "-1"));
        if (video.location != null)
            arguments.addAll(List.of("-metadata", "location=" + video.location));
        if (copy) {
            arguments.addAll(List.of("-c:v", "copy"));
            // otherwise, players of Apple do not recognize it
            if (video.videoCodec.equals("hevc"))
                arguments.addAll(List.of("-tag:v", "hvc1"));
        } else
            arguments.addAll(h264(animation));
        arguments.addAll(COPIED_AUDIO.contains(String.valueOf(video.audioCodec)) ? List.of("-c:a", "copy")
                : List.of("-c:a", "aac", "-b:a", "192k"));
        arguments.addAll(List.of("-movflags", "+faststart", "-f", "mp4", "-y", target.toString()));
        run("ffmpeg", arguments);
    }

    /** The size has to be even. */
    private static List<String> h264(boolean animation) {
        var result = new ArrayList<>(List.of("-c:v", "libx264", "-crf", H264_QUALITY, "-pix_fmt", "yuv420p", "-vf",
                "pad=ceil(iw/2)*2:ceil(ih/2)*2", "-fps_mode", "vfr"));
        // the images are shown for different times. Their durations are only correct in the order of display
        if (animation)
            result.addAll(List.of("-enc_time_base", "1:1000", "-bf", "0"));
        return result;
    }

    /** Creates a video from images which are shown for different durations. */
    final class ImageSequence {
        private final StringBuilder list = new StringBuilder("ffconcat version 1.0\n");
        private final List<Path> files = new ArrayList<>();

        void add(BufferedImage image, int duration) throws IOException {
            var file = directory.resolve("frame" + files.size() + ".png");
            files.add(file);
            ImageIO.write(image, "png", file.toFile());
            list.append("file '").append(file.getFileName()).append("'\nduration ").append(Math.max(10, duration))
                    .append("ms\n");
        }

        void write(Path target) throws UnreadablePhotoException, IOException {
            if (files.isEmpty())
                throw new UnreadablePhotoException("The animation is empty", null);
            // otherwise, the duration of the last one is ignored
            list.append("file '").append(files.get(files.size() - 1).getFileName()).append("'\n");
            var script = directory.resolve("frames");
            Files.writeString(script, list);
            var arguments = new ArrayList<>(List.of("-protocol_whitelist", "file", "-f", "concat", "-i",
                    script.toString()));
            arguments.addAll(h264(true));
            arguments.addAll(List.of("-movflags", "+faststart", "-f", "mp4", "-y", target.toString()));
            run("ffmpeg", arguments);
        }

        void delete() throws IOException {
            for (var file : files)
                Files.deleteIfExists(file);
        }
    }
}
