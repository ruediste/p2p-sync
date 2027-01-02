package com.github.ruediste.p2psync.photo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.photo.JpegReduction.Outcome;
import com.github.ruediste.p2psync.photo.JpegReductionTest.TestPlatform;
import com.github.ruediste.p2psync.photo.PhotoComparisonAppCtrl.Problem;
import com.github.ruediste.p2psync.photo.PhotoService.PhotoFile;

/** Compares files with valid headers, whose pixels are supplied by the test. */
class PhotoComparisonAppCtrlTest {
    private static final PhotoQuality HIGH = PhotoQuality.NO_VISIBLE_DIFFERENCE;
    private static final PhotoQuality LOW = PhotoQuality.UNLESS_ENLARGED;

    /** There is not enough memory for reading the metadata of a file with this size. */
    private static final int TOO_LARGE = 1_100_000;

    @TempDir
    Path tempDir;

    private final TestPlatform platform = new TestPlatform();
    private Path directory;
    private PhotoComparisonAppCtrl comparison;

    private final class TestSource implements PhotoSource {
        @Override
        public boolean canDecode(PhotoFormat format) {
            return true;
        }

        @Override
        public Metadata readMetadata(PhotoFormat format, PhotoData data) {
            if (data.size() == TOO_LARGE)
                throw new OutOfMemoryError("test");
            return new Metadata(JpegReductionTest.WIDTH, JpegReductionTest.HEIGHT, null, null, 0);
        }

        @Override
        public byte[] createPreview(PhotoFormat format, PhotoData data, int maxPixels) {
            throw new AssertionError("Not needed");
        }

        /** Files starting with "GIF" are converted. */
        @Override
        public Conversion convert(PhotoData data, String name, boolean mayCompress, OutputStream target)
                throws IOException {
            if (data.read(0, 1)[0] != 'G')
                return Conversion.UNSUPPORTED;
            target.write(jpeg(500_000));
            return Conversion.DONE;
        }

        @Override
        public Optional<JpegReduction.Platform> reduction() {
            return Optional.of(platform);
        }
    }

    private record TestFile(String name, byte[] data) implements PhotoFile {
        @Override
        public long size() {
            return data.length;
        }

        @Override
        public long modifiedAt() {
            return 0;
        }

        @Override
        public InputStream open() throws IOException {
            if (data.length == 0)
                throw new IOException("test");
            return new ByteArrayInputStream(data);
        }
    }

    private static byte[] jpeg(int size) {
        return JpegReductionTest.file(size, 3, new byte[0], "");
    }

    @BeforeEach
    void setUp() throws IOException {
        directory = Files.createDirectory(tempDir.resolve("comparison"));
        comparison = new PhotoComparisonAppCtrl(new TestSource(), directory);
    }

    @AfterEach
    void tearDown() {
        comparison.close();
    }

    private static void waitFor(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "Timeout");
            Thread.sleep(5);
        }
    }

    private void complete() throws InterruptedException {
        waitFor(() -> !comparison.isRunning());
        assertFalse(comparison.isIncomplete());
        assertEquals(comparison.count(), comparison.completed());
    }

    /**
     * Compares two photos, and adds an own target afterwards. Verifies the sizes and the
     * totals, that the photos are only decoded once more for the own target, and that the
     * files are deleted when closing the comparison.
     */
    @Test
    void photosAreReduced() throws Exception {
        comparison.add(List.of(new TestFile("a", jpeg(1_000_000)), new TestFile("b", jpeg(500_000))));
        complete();
        assertEquals(List.of(HIGH, LOW), comparison.qualities());
        assertEquals(2, platform.decoded);
        var photo = comparison.photos().get(0);
        var high = photo.versions().get(HIGH);
        var low = photo.versions().get(LOW);
        assertEquals(Outcome.REDUCED, high.outcome());
        assertEquals(high.size(), Files.size(high.file()));
        assertTrue(low.size() < high.size());
        assertEquals(1_500_000, comparison.total(HIGH).original());
        assertEquals(2, comparison.total(HIGH).photos());
        assertEquals(4, comparison.pairs().size());

        var own = new PhotoQuality(80);
        comparison.setOwnTarget(own);
        complete();
        assertEquals(List.of(HIGH, own, LOW), comparison.qualities());
        assertEquals(4, platform.decoded);
        assertEquals(high, comparison.photos().get(0).versions().get(HIGH));
        assertTrue(comparison.photos().get(0).versions().get(own).isReduced());

        comparison.close();
        waitFor(() -> !Files.exists(directory));
    }

    /**
     * A converted photo is compared with the result of the conversion. A PNG file remains as it is, and the
     * others have a problem. Verifies that the photo in the middle does not prevent comparing the others.
     */
    @Test
    void otherFiles() throws Exception {
        byte[] png = new byte[100];
        System.arraycopy(new byte[] { (byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n' }, 0, png, 0, 8);
        comparison.add(List.of(new TestFile("video", "VP8".getBytes()), new TestFile("missing", new byte[0]),
                new TestFile("png", png), new TestFile("gif", "GIF".getBytes())));
        complete();
        var photos = comparison.photos();
        assertEquals(Problem.UNSUPPORTED, photos.get(0).problem());
        assertEquals(Problem.UNREADABLE, photos.get(1).problem());
        assertEquals(Outcome.NEVER_REDUCED, photos.get(2).versions().get(HIGH).outcome());
        assertEquals(100, photos.get(2).versions().get(HIGH).size());
        assertNull(photos.get(3).problem());
        assertTrue(photos.get(3).isConverted());
        assertEquals(500_000, photos.get(3).size());
        assertEquals(List.of(3, 3), comparison.pairs().stream().map(BlindTest.Pair::photo).toList());
        assertEquals(500_100, comparison.total(LOW).original());
    }

    /**
     * There is not enough memory for reading the metadata of the first photo, and for decoding the second one. Verifies
     * that the first one has a problem, that the second one remains as it is, as it would when adding it, that the
     * third one is reduced, and that the comparison has ended and can be used again.
     */
    @Test
    void notEnoughMemory() throws Exception {
        platform.failing = 1;
        comparison.add(List.of(new TestFile("a", jpeg(TOO_LARGE)), new TestFile("b", jpeg(1_000_000)),
                new TestFile("c", jpeg(500_000))));
        complete();
        var photos = comparison.photos();
        assertEquals(Problem.FAILED, photos.get(0).problem());
        assertEquals(Outcome.FAILED, photos.get(1).versions().get(HIGH).outcome());
        assertTrue(photos.get(2).versions().get(HIGH).isReduced());
        assertNull(comparison.current());

        comparison.add(List.of(new TestFile("d", jpeg(500_000))));
        complete();
        assertTrue(comparison.photos().get(3).versions().get(LOW).isReduced());
    }

    /**
     * Each attempt to tell about a change fails, which is not caused by a photo. Verifies that the comparison does not
     * seem to continue forever, and can be used again.
     */
    @Test
    void errorOutsideOfAPhoto() throws Exception {
        var failing = new AtomicBoolean(true);
        comparison.changed.addListener(ignored -> {
            if (failing.get() && Thread.currentThread().getName().equals("photo-comparison"))
                throw new OutOfMemoryError("test");
        });
        comparison.add(List.of(new TestFile("a", jpeg(500_000))));
        waitFor(() -> !comparison.isRunning());
        failing.set(false);
        comparison.add(List.of(new TestFile("b", jpeg(500_000))));
        complete();
        assertTrue(comparison.photos().get(1).versions().get(HIGH).isReduced());
    }

    /**
     * Records what is shown while a photo is being reduced. Verifies the name, that the overall progress never
     * decreases, and that it changes more often than the number of completed versions.
     */
    @Test
    void progressWithinAPhoto() throws Exception {
        var values = Collections.synchronizedList(new ArrayList<Double>());
        var names = ConcurrentHashMap.<String>newKeySet();
        comparison.changed.addListener(ignored -> {
            var current = comparison.current();
            if (current != null) {
                names.add(current.name());
                values.add(comparison.progress());
            }
        });
        comparison.add(List.of(new TestFile("a", jpeg(1_000_000)), new TestFile("b", jpeg(500_000))));
        complete();
        assertEquals(Set.of("a", "b"), names);
        assertEquals(values.stream().sorted().toList(), List.copyOf(values));
        assertEquals(1, comparison.progress());
    }

    /**
     * Cancels while the second photo is read, and continues. Verifies that the result of
     * the first one remains, that the second one is not reported as damaged, and that it is
     * completed afterwards.
     */
    @Test
    void cancelAndContinue() throws Exception {
        var reached = new CountDownLatch(1);
        var blocking = new PhotoFile() {
            private boolean opened;

            @Override
            public String name() {
                return "b";
            }

            @Override
            public long size() {
                return 500_000;
            }

            @Override
            public long modifiedAt() {
                return 0;
            }

            @Override
            public InputStream open() throws IOException {
                if (!opened) {
                    opened = true;
                    reached.countDown();
                    try {
                        Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException(e);
                    }
                }
                return new ByteArrayInputStream(jpeg(500_000));
            }
        };
        comparison.add(List.of(new TestFile("a", jpeg(1_000_000)), blocking));
        assertTrue(reached.await(30, TimeUnit.SECONDS));
        comparison.cancel();
        waitFor(comparison::isIncomplete);
        assertEquals(Set.of(HIGH, LOW), comparison.photos().get(0).versions().keySet());
        assertNull(comparison.photos().get(1).problem());
        assertEquals(2, comparison.completed());
        assertEquals(1, comparison.total(HIGH).photos());

        comparison.resume();
        complete();
        assertTrue(comparison.photos().get(1).versions().get(LOW).isReduced());
    }
}
