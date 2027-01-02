package com.github.ruediste.p2psync.photo.decoder;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.github.ruediste.p2psync.photo.PhotoData;
import com.github.ruediste.p2psync.photo.PhotoFormat;
import com.github.ruediste.p2psync.photo.PhotoSource.Conversion;
import com.github.ruediste.p2psync.photo.PhotoSource.Metadata;
import com.github.ruediste.p2psync.photo.PhotoSource.MissingLibraryException;
import com.github.ruediste.p2psync.photo.PhotoSource.UnreadablePhotoException;
import com.github.ruediste.p2psync.photo.TemporaryDirectory;
import com.github.ruediste.p2psync.photo.decoder.DecoderMain.Command;
import com.github.ruediste.p2psync.photo.decoder.DecoderMain.Status;
import com.github.ruediste.p2psync.util.LoggedError;

/**
 * Decodes files in a process of its own, as damaged or manipulated files can cause the
 * libraries to crash or to do something else. The process is started when it is needed,
 * and ends after some time without requests. It cannot access anything except for a
 * directory with a copy of the current file. Requests are processed one after the other.
 */
public final class PhotoHelper implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(PhotoHelper.class);
    private static final int COPY_BYTES = 1024 * 1024;
    private static final long IDLE_SECONDS = 30;
    private static final Duration START_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration DECODE_TIMEOUT = Duration.ofMinutes(1);
    /** Of long videos. */
    private static final Duration CONVERT_TIMEOUT = Duration.ofHours(6);

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("photo-helper-timer").factory());

    private final Path parent;
    private Duration decodeTimeout = DECODE_TIMEOUT;
    /** The preview of an image with the maximum number of pixels is smaller. */
    private static final long MAX_PREVIEW_BYTES = 100_000_000;

    private volatile boolean closed;
    private volatile Running running;
    private volatile boolean converting;
    private ScheduledFuture<?> idle;

    /** @param parent for the temporary files. They can be as large as the videos */
    public PhotoHelper(Path parent) {
        this.parent = parent;
    }

    void setDecodeTimeout(Duration timeout) {
        decodeTimeout = timeout;
    }

    /** {@code null} if it is not running. */
    Process process() {
        var current = running;
        return current == null ? null : current.process;
    }

    private interface RequestWriter {
        void write(DataOutputStream target) throws IOException;
    }

    private interface ResponseReader<T> {
        T read(DataInputStream source, Path output) throws IOException;
    }

    public Metadata readMetadata(PhotoFormat format, PhotoData data) throws UnreadablePhotoException {
        return request(data, decodeTimeout, target -> {
            target.writeByte(Command.METADATA.ordinal());
            target.writeUTF(format.name());
        }, (source, output) -> {
            int width = source.readInt();
            int height = source.readInt();
            boolean hasTime = source.readBoolean();
            long time = source.readLong();
            boolean hasOffset = source.readBoolean();
            int offset = source.readInt();
            return new Metadata(width, height, hasTime ? time : null, hasOffset ? offset : null, source.readLong());
        });
    }

    /** See {@link com.github.ruediste.p2psync.photo.PhotoSource#createPreview}. */
    public byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels) throws UnreadablePhotoException {
        return request(data, decodeTimeout, target -> {
            target.writeByte(Command.PREVIEW.ordinal());
            target.writeUTF(format.name());
            target.writeInt(maxPixels);
        }, (source, output) -> {
            try (var in = openOutput(output)) {
                byte[] result = in.readNBytes((int) MAX_PREVIEW_BYTES);
                if (result.length == MAX_PREVIEW_BYTES)
                    throw new IOException("The preview is too large");
                return result;
            }
        });
    }

    /** See {@link com.github.ruediste.p2psync.photo.PhotoSource#convert}. */
    public Conversion convert(PhotoData data, String name, boolean mayCompress, OutputStream target)
            throws UnreadablePhotoException, IOException {
        try {
            converting = true;
            return request(data, CONVERT_TIMEOUT, request -> {
                request.writeByte(Command.CONVERT.ordinal());
                request.writeUTF(name.substring(Math.max(0, name.length() - 100)));
                request.writeBoolean(mayCompress);
            }, (source, output) -> {
                var result = Conversion.values()[source.readByte()];
                if (result == Conversion.DONE) {
                    var in = openOutput(output);
                    try (in) {
                        in.transferTo(target);
                    } catch (IOException e) {
                        // not a problem of the helper process
                        throw new UncheckedIOException(e);
                    }
                }
                return result;
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            converting = false;
        }
    }

    /** Lets the current conversion fail, if there is one. */
    public void cancelConversion() {
        var current = running;
        if (converting && current != null)
            current.kill();
    }

    /** A manipulated helper process could have replaced the file by a link to another one. */
    private static InputStream openOutput(Path output) throws IOException {
        if (!Files.isRegularFile(output, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("There is no result");
        return Files.newInputStream(output, LinkOption.NOFOLLOW_LINKS);
    }

    // ------------------------------------------------------------------
    // Process
    // ------------------------------------------------------------------

    private static final class Running {
        final Path directory;
        final Process process;
        final DataInputStream responses;
        /** The file which has been copied to the directory. */
        WeakReference<PhotoData> input = new WeakReference<>(null);

        Running(Path directory, Process process) {
            this.directory = directory;
            this.process = process;
            responses = new DataInputStream(new BufferedInputStream(process.getInputStream()));
        }

        void kill() {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }

        void stop() {
            kill();
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            TemporaryDirectory.delete(directory);
        }
    }

    private synchronized <T> T request(PhotoData data, Duration timeout, RequestWriter writer, ResponseReader<T> reader)
            throws UnreadablePhotoException {
        if (closed)
            throw new UnreadablePhotoException("The application is being closed", null);
        if (idle != null)
            idle.cancel(false);
        try {
            if (running != null && !running.process.isAlive())
                stop();
            if (running == null)
                start();
            var current = running;
            copyInput(current, data);
            var request = new ByteArrayOutputStream();
            writer.write(new DataOutputStream(request));
            return await(current, timeout, () -> {
                var target = new DataOutputStream(current.process.getOutputStream());
                target.writeInt(request.size());
                target.write(request.toByteArray());
                target.flush();
                switch (Status.values()[current.responses.readByte()]) {
                    case UNREADABLE -> throw new UnreadablePhotoException(current.responses.readUTF(), null);
                    case MISSING_LIBRARY -> throw new MissingLibraryException(current.responses.readUTF());
                    case DONE -> {
                        return reader.read(current.responses, current.directory.resolve(DecoderMain.OUTPUT));
                    }
                }
                throw new IllegalStateException();
            });
        } catch (IOException | IndexOutOfBoundsException e) {
            // it has crashed, or was stopped because of the time limit
            LOG.info("The helper process for photos failed: {} {}", new LoggedError(e), errors());
            stop();
            throw new UnreadablePhotoException("The file could not be decoded", e);
        } finally {
            idle = TIMER.schedule(this::stopIdle, IDLE_SECONDS, TimeUnit.SECONDS);
        }
    }

    private interface Action<T> {
        T run() throws IOException, UnreadablePhotoException;
    }

    /** Stops the process if it takes too long, which causes reading the response to fail. */
    private static <T> T await(Running current, Duration timeout, Action<T> action)
            throws IOException, UnreadablePhotoException {
        var watchdog = TIMER.schedule(current::kill, timeout.toMillis(), TimeUnit.MILLISECONDS);
        try {
            return action.run();
        } finally {
            watchdog.cancel(false);
        }
    }

    private static void copyInput(Running current, PhotoData data) throws IOException {
        if (current.input.get() == data)
            return;
        current.input.clear();
        var file = current.directory.resolve(DecoderMain.INPUT);
        // the process could have replaced it by a link
        Files.deleteIfExists(file);
        try (var out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            for (long offset = 0; offset < data.size();) {
                byte[] part = data.read(offset, COPY_BYTES);
                if (part.length == 0)
                    throw new IOException("The content is not complete");
                out.write(part);
                offset += part.length;
            }
        }
        current.input = new WeakReference<>(data);
    }

    private void start() throws IOException, UnreadablePhotoException {
        if (!System.getProperty("os.name").equals("Linux"))
            throw new MissingLibraryException("a computer with Linux");
        var directory = TemporaryDirectory.create(parent);
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var classPath = classPath();
        var readable = new ArrayList<>(classPath);
        readable.add(System.getProperty("java.home"));
        var options = List.of("-XX:-UsePerfData", "-Xshare:auto", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=4",
                "-Djava.awt.headless=true", "-Djava.io.tmpdir=" + directory, "--enable-native-access=ALL-UNNAMED", "-cp",
                String.join(File.pathSeparator, classPath));
        var command = new ArrayList<String>();
        command.add(java);
        command.add("-Xmx64m");
        command.addAll(options);
        command.add(SandboxMain.class.getName());
        command.add(directory.toString());
        command.add(String.valueOf(readable.size()));
        command.addAll(readable);
        command.add(java);
        command.add("-Xmx1g");
        command.addAll(options);
        command.add(DecoderMain.class.getName());
        command.add(directory.toString());
        var builder = new ProcessBuilder(command).directory(directory.toFile())
                .redirectError(directory.resolve("errors").toFile());
        // it does not have to know anything else
        String path = System.getenv().getOrDefault("PATH", "/usr/local/bin:/usr/bin:/bin");
        builder.environment().clear();
        builder.environment().put("PATH", path);
        builder.environment().put("HOME", directory.toString());
        builder.environment().put("LC_ALL", "C.UTF-8");
        builder.environment().put("TZ", ZoneId.systemDefault().getId());
        try {
            running = new Running(directory, builder.start());
        } catch (IOException e) {
            TemporaryDirectory.delete(directory);
            throw e;
        }
        if (closed)
            throw new IOException("The application is being closed");
        var current = running;
        try {
            int ready = await(current, START_TIMEOUT, current.responses::readInt);
            if (ready != DecoderMain.READY)
                throw new IOException("Unexpected response");
        } catch (IOException e) {
            boolean notSupported = false;
            try {
                notSupported = current.process.waitFor(5, TimeUnit.SECONDS)
                        && current.process.exitValue() == SandboxMain.NOT_SUPPORTED;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (!notSupported)
                throw e;
            stop();
            throw new MissingLibraryException("a Linux kernel with Landlock, which protects you against manipulated files");
        }
    }

    /** Where the classes needed by the process are. */
    private static List<String> classPath() {
        var result = new LinkedHashSet<String>();
        for (var type : List.of(DecoderMain.class, PhotoFormat.class, com.google.protobuf.ByteString.class)) {
            try {
                result.add(Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString());
            } catch (URISyntaxException e) {
                throw new IllegalStateException(e);
            }
        }
        return List.copyOf(result);
    }

    private String errors() {
        if (running == null)
            return "";
        var file = running.directory.resolve("errors");
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            return new String(in.readNBytes(10_000), StandardCharsets.UTF_8).lines().limit(20)
                    .reduce("", (a, b) -> a + "\n" + b);
        } catch (IOException e) {
            return "";
        }
    }

    private void stop() {
        if (running != null)
            running.stop();
        running = null;
    }

    private synchronized void stopIdle() {
        // a request could have been waiting for this
        if (idle != null && idle.isDone() || idle == null || idle.getDelay(TimeUnit.MILLISECONDS) <= 0)
            stop();
    }

    /** Ends a running request, which fails. */
    @Override
    public void close() {
        var current = running;
        closed = true;
        if (current != null)
            current.kill();
        synchronized (this) {
            stop();
        }
    }
}
