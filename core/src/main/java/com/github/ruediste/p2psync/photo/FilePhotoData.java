package com.github.ruediste.p2psync.photo;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Reads a file. It is opened for each call. */
public record FilePhotoData(Path file, long size) implements PhotoData {
    public static PhotoData of(Path file) throws IOException {
        return new FilePhotoData(file, Files.size(file));
    }

    @Override
    public byte[] read(long offset, int length) {
        try (var input = new RandomAccessFile(file.toFile(), "r")) {
            input.seek(offset);
            byte[] result = new byte[(int) Math.max(0, Math.min(Math.min(length, 1024 * 1024), size - offset))];
            input.readFully(result);
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
