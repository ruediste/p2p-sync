package com.github.ruediste.p2psync.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.github.ruediste.p2psync.photo.PhotoQuality;
import com.github.ruediste.p2psync.util.LoggedError;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.util.LogbackMDCAdapter;

/** Uses a separate logging context, so the log of the other tests is not changed. */
class LogFileTest {
    private static final String SECRET = "Anna's letter.jpg";

    @TempDir
    Path tempDir;

    private final LoggerContext context = new LoggerContext();
    private final Logger logger = context.getLogger("com.github.ruediste.p2psync.Test");
    private Path file;

    private void start(long maxBytes) {
        context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(LogFile.appender(context, file, maxBytes));
    }

    @BeforeEach
    void setUp() {
        // otherwise done by SLF4J
        context.setMDCAdapter(new LogbackMDCAdapter());
        file = LogFile.path(tempDir.resolve("device.db").toString());
    }

    @AfterEach
    void tearDown() {
        context.stop();
    }

    /**
     * Logs the name of a file in all possible ways: as text, as path, within a list, and in the messages of exceptions
     * with a cause and a suppressed exception. Verifies that it is not in the file, while the types, the place of the
     * error and the harmless parameters are.
     */
    @Test
    void namesAreOmitted() throws Exception {
        start(1_000_000);
        var error = new IllegalStateException("Could not open " + SECRET, new NoSuchFileException("/home/anna/" + SECRET));
        error.addSuppressed(new IOException(SECRET));
        logger.info("Text {}, path {}, list {}", SECRET, Path.of("/home/anna", SECRET), List.of(SECRET, 42));
        logger.info("Summary {}", new LoggedError(error));
        logger.warn("Trace of {}", SECRET, error);
        logger.info("Number {}, boolean {}, peer at {}, {}", 7, true, new InetSocketAddress("127.0.0.1", 80),
                PhotoQuality.BEST);
        context.getLogger("javax.jmdns").warn("Name conflict: " + SECRET);
        var text = Files.readString(file);
        assertFalse(text.toLowerCase().contains("anna"), text);
        assertFalse(text.contains("letter"), text);
        assertTrue(text.contains("list [(String), 42]"), text);
        assertTrue(text.contains("Summary java.lang.IllegalStateException at " + getClass().getName()), text);
        assertTrue(text.contains("Caused by: java.nio.file.NoSuchFileException"), text);
        assertTrue(text.contains("Suppressed: java.io.IOException"), text);
        assertTrue(text.contains("LogFileTest.namesAreOmitted(LogFileTest.java:"), text);
        assertTrue(text.contains("Number 7, boolean true, peer at 127.0.0.1:80, (PhotoQuality)"), text);
    }

    /** Logs much more than allowed. Verifies that there are only two files, which are not much larger than the limit. */
    @Test
    void sizeIsLimited() throws Exception {
        start(20_000);
        // the size is only checked from time to time
        for (int i = 0; i < 40; i++) {
            for (int j = 0; j < 50; j++)
                logger.info("Number {}", i);
            Thread.sleep(10);
        }
        try (var files = Files.list(tempDir)) {
            assertEquals(List.of("device.db.log", "device.db.log.1"),
                    files.map(path -> path.getFileName().toString()).sorted().toList());
        }
        assertTrue(Files.size(file) + Files.size(Path.of(file + ".1")) < 120_000);
    }
}
