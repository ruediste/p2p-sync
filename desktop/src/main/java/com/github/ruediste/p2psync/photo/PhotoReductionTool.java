package com.github.ruediste.p2psync.photo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import com.github.ruediste.p2psync.photo.PhotoReducer.Parameters;

/**
 * Reduces photos from the command line, for the measurements in
 * <code>spikes/photo-reduction</code>. Prints a line of CSV for each photo.
 *
 * <pre>
 * PhotoReductionTool CODEC LIBRARY OUTPUT_DIRECTORY FILE...
 * </pre>
 *
 * The codec is one of jpeg420, jpegli420, jpegli444, avif420 and avif444. The
 * library is only used for the codecs which are not part of the JDK.
 */
public final class PhotoReductionTool {
    private PhotoReductionTool() {
    }

    public static void main(String[] args) throws Exception {
        var codec = codec(args[0], Path.of(args[1]).toAbsolutePath());
        var directory = Files.createDirectories(Path.of(args[2]));
        var reducer = new PhotoReducer(Parameters.DEFAULT);
        System.out.println("photo,format,width,height,original_bytes,outcome,quality,score,bytes,search_steps,verify_steps,"
                + "decode_ms,search_ms,verify_ms");
        for (var name : List.of(args).subList(3, args.length)) {
            var path = Path.of(name);
            try {
                byte[] file = Files.readAllBytes(path);
                long start = System.nanoTime();
                try (var photo = DesktopPhoto.read(file)) {
                    long decodeMillis = (System.nanoTime() - start) / 1_000_000;
                    var result = reducer.reduce(photo, JpegMetadata.read(file).orElse(null), file.length, codec);
                    if (result.data() != null)
                        Files.write(directory.resolve(path.getFileName() + "." + codec.name() + (args[0].startsWith("avif") ? ".avif" : ".jpg")),
                                result.data());
                    System.out.printf(Locale.ROOT, "%s,%s,%d,%d,%d,%s,%d,%.3f,%d,%d,%d,%d,%d,%d%n", path.getFileName(), codec.name(),
                            photo.width(), photo.height(), file.length, result.outcome(), result.quality(), result.score(), result.size(),
                            result.searchSteps(), result.verifySteps(), decodeMillis, result.searchMillis(), result.verifyMillis());
                }
            } catch (Exception e) {
                // continue with the next photo
                System.out.println(path.getFileName() + "," + codec.name() + ",,,,FAILED " + e.getMessage());
            }
        }
    }

    private static PhotoCodec codec(String name, Path library) {
        if (name.equals("jpeg420"))
            return new ImageIoJpegCodec();
        var format = name.startsWith("jpegli") ? NativePhotoCodec.Format.JPEGLI
                : name.startsWith("mozjpeg") ? NativePhotoCodec.Format.MOZJPEG : NativePhotoCodec.Format.AVIF;
        return new NativePhotoCodec(library, format, name.endsWith("444"), Runtime.getRuntime().availableProcessors());
    }
}
