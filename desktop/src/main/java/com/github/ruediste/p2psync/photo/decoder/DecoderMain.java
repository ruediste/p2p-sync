package com.github.ruediste.p2psync.photo.decoder;

import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.concurrent.LinkedBlockingQueue;

import com.github.ruediste.p2psync.photo.ExifReader.Exif;
import com.github.ruediste.p2psync.photo.Images;
import com.github.ruediste.p2psync.photo.PhotoFormat;
import com.github.ruediste.p2psync.photo.PhotoSource.Metadata;
import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;

/**
 * The helper process, which decodes files using the libraries of the system. Started by
 * {@link SandboxMain}, so it can only access the files in its directory. Reads requests
 * from the standard input until it is closed. See {@link PhotoHelper} for the format.
 */
public final class DecoderMain {
    enum Command {
        METADATA, PREVIEW, CONVERT
    }

    enum Status {
        DONE, UNREADABLE, MISSING_LIBRARY
    }

    static final int READY = 0x50325053;
    static final String INPUT = "input";
    static final String OUTPUT = "output";

    private final Path directory;
    private final Path input;
    private final Path output;

    private DecoderMain(Path directory) {
        this.directory = directory;
        input = directory.resolve(INPUT);
        output = directory.resolve(OUTPUT);
    }

    /** @param args the directory */
    public static void main(String[] args) throws Exception {
        var requests = new LinkedBlockingQueue<byte[]>();
        // the application can have ended while a file is being processed
        Thread.ofPlatform().daemon().start(() -> {
            try {
                var in = new DataInputStream(System.in);
                while (true)
                    requests.add(in.readNBytes(in.readInt()));
            } catch (IOException e) {
                ProcessHandle.current().descendants().forEach(ProcessHandle::destroyForcibly);
                Runtime.getRuntime().halt(e instanceof EOFException ? 0 : 1);
            }
        });
        var out = new DataOutputStream(new BufferedOutputStream(System.out));
        // must not disturb the responses
        System.setOut(System.err);
        out.writeInt(READY);
        out.flush();
        var decoder = new DecoderMain(Path.of(args[0]));
        while (true) {
            var request = new DataInputStream(new java.io.ByteArrayInputStream(requests.take()));
            var response = new java.io.ByteArrayOutputStream();
            try {
                decoder.process(request, new DataOutputStream(response));
                out.writeByte(Status.DONE.ordinal());
                out.write(response.toByteArray());
            } catch (MissingLibraryException e) {
                out.writeByte(Status.MISSING_LIBRARY.ordinal());
                out.writeUTF(e.library);
            } catch (UnreadablePhotoException | IOException | RuntimeException | OutOfMemoryError e) {
                // Java throws various exceptions for damaged files
                String message = String.valueOf(e instanceof UnreadablePhotoException ? e.getMessage() : e);
                out.writeByte(Status.UNREADABLE.ordinal());
                out.writeUTF(message.substring(0, Math.min(message.length(), 1000)));
            }
            out.flush();
        }
    }

    private void process(DataInputStream request, DataOutputStream response)
            throws UnreadablePhotoException, IOException {
        Files.deleteIfExists(output);
        switch (Command.values()[request.readByte()]) {
            case METADATA -> {
                var metadata = readMetadata(PhotoFormat.valueOf(request.readUTF()));
                response.writeInt(metadata.width());
                response.writeInt(metadata.height());
                response.writeBoolean(metadata.takenAt() != null);
                response.writeLong(metadata.takenAt() == null ? 0 : metadata.takenAt());
                response.writeBoolean(metadata.utcOffsetMinutes() != null);
                response.writeInt(metadata.utcOffsetMinutes() == null ? 0 : metadata.utcOffsetMinutes());
                response.writeLong(metadata.duration());
            }
            case PREVIEW -> {
                var format = PhotoFormat.valueOf(request.readUTF());
                int maxPixels = request.readInt();
                var image = decode(format, maxPixels);
                Files.write(output, Images.preview(image.image(), image.orientation(), maxPixels));
            }
            case CONVERT -> {
                String name = request.readUTF();
                response.writeByte(new FileConverter(directory).convert(input, name, request.readBoolean(), output)
                        .ordinal());
            }
        }
    }

    private DecodedImage decode(PhotoFormat format, int maxPixels) throws UnreadablePhotoException, IOException {
        return switch (format) {
            case HEIC, AVIF -> {
                try (var decoder = new HeifDecoder(format, input)) {
                    yield decoder.decode(maxPixels);
                }
            }
            case WEBP -> {
                try (var decoder = new WebpDecoder(input)) {
                    yield decoder.decode(maxPixels);
                }
            }
            case MP4 -> new DecodedImage(new Ffmpeg(directory).stillImage(input), 1);
            case JPEG, PNG -> throw new IllegalArgumentException("Decoded by the application");
        };
    }

    private Metadata readMetadata(PhotoFormat format) throws UnreadablePhotoException, IOException {
        return switch (format) {
            case HEIC, AVIF -> {
                try (var decoder = new HeifDecoder(format, input)) {
                    yield metadata(decoder.width(), decoder.height(), decoder.exif(), false);
                }
            }
            case WEBP -> {
                try (var decoder = new WebpDecoder(input)) {
                    var exif = decoder.exif();
                    yield metadata(decoder.width, decoder.height, exif, exif.isTransposed());
                }
            }
            case MP4 -> {
                var video = new Ffmpeg(directory).probe(input);
                if (video == null)
                    throw new UnreadablePhotoException("The file does not contain a video", null);
                yield new Metadata(video.width(), video.height(), video.takenAt(), null, video.duration());
            }
            case JPEG, PNG -> throw new IllegalArgumentException("Decoded by the application");
        };
    }

    private static Metadata metadata(int width, int height, Exif exif, boolean transposed) {
        // as in ImageIoPhotoSource
        Long takenAt = exif.takenAt() == null ? null
                : exif.takenAt().atZone(exif.offset() == null ? ZoneId.systemDefault() : exif.offset()).toInstant()
                        .toEpochMilli();
        Integer offset = exif.takenAt() == null || exif.offset() == null ? null
                : Integer.valueOf(exif.offset().getTotalSeconds() / 60);
        return new Metadata(transposed ? height : width, transposed ? width : height, takenAt, offset, 0);
    }
}
