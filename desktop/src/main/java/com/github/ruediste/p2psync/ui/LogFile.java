package com.github.ruediste.p2psync.ui;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.Temporal;
import java.util.Collection;
import java.util.stream.Collectors;

import org.slf4j.LoggerFactory;
import org.slf4j.helpers.MessageFormatter;

import com.github.ruediste.p2psync.identity.FullGuid;
import com.github.ruediste.p2psync.identity.ProfileId;
import com.github.ruediste.p2psync.libp2p.core.PeerId;
import com.github.ruediste.p2psync.libp2p.core.multiaddr.Multiaddr;
import com.github.ruediste.p2psync.photo.PhotoHash;
import com.github.ruediste.p2psync.util.LoggedError;

import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.LayoutBase;
import ch.qos.logback.core.encoder.LayoutWrappingEncoder;
import ch.qos.logback.core.rolling.FixedWindowRollingPolicy;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeBasedTriggeringPolicy;
import ch.qos.logback.core.util.Duration;
import ch.qos.logback.core.util.FileSize;

/**
 * Keeps what was logged on this computer, to find out what happened after a crash. It is never
 * sent to anybody. The file is next to the database of the device, and its size is limited.
 * <p>
 * A user can show the file to others, so it contains neither names of files, people or folders
 * nor messages. Only the parameters of a log message which are known to be harmless are written:
 * texts and paths are replaced by their type, and the message of an exception is omitted. Use a
 * {@link LoggedError} for an exception without stack trace.
 */
public final class LogFile {
    private static final String APPLICATION = "com.github.ruediste.";
    private static final long MAX_BYTES = 1024 * 1024;

    private LogFile() {
    }

    /** The current file. The previous one has the additional extension {@code 1}. */
    public static Path path(String deviceDb) {
        return Path.of(deviceDb + ".log");
    }

    /** Writes to the file from now on. If this is not possible, the application works nevertheless. */
    public static void start(String deviceDb) {
        if (LoggerFactory.getILoggerFactory() instanceof LoggerContext context)
            context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).addAppender(appender(context, path(deviceDb), MAX_BYTES));
    }

    static RollingFileAppender<ILoggingEvent> appender(LoggerContext context, Path file, long maxBytes) {
        var layout = new PrivateLayout();
        layout.setContext(context);
        layout.start();
        var encoder = new LayoutWrappingEncoder<ILoggingEvent>();
        encoder.setContext(context);
        encoder.setCharset(StandardCharsets.UTF_8);
        encoder.setLayout(layout);
        encoder.start();

        var appender = new RollingFileAppender<ILoggingEvent>();
        appender.setContext(context);
        appender.setName("FILE");
        appender.setFile(file.toString());
        appender.setEncoder(encoder);
        var rolling = new FixedWindowRollingPolicy();
        rolling.setContext(context);
        rolling.setParent(appender);
        // the character % has a meaning
        rolling.setFileNamePattern(file.toString().replace("%", "\\%") + ".%i");
        rolling.setMinIndex(1);
        rolling.setMaxIndex(1);
        rolling.start();
        var size = new SizeBasedTriggeringPolicy<ILoggingEvent>();
        size.setContext(context);
        size.setMaxFileSize(new FileSize(maxBytes));
        size.setCheckIncrement(Duration.buildByMilliseconds(100));
        size.start();
        appender.setRollingPolicy(rolling);
        appender.setTriggeringPolicy(size);
        appender.start();
        return appender;
    }

    /** See {@link LogFile}. */
    static final class PrivateLayout extends LayoutBase<ILoggingEvent> {
        private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
                .withZone(ZoneId.systemDefault());
        private static final int MAX_CAUSES = 10;

        @Override
        public String doLayout(ILoggingEvent event) {
            var result = new StringBuilder(TIME.format(Instant.ofEpochMilli(event.getTimeStamp())));
            String logger = event.getLoggerName();
            result.append(' ').append(event.getLevel()).append(' ').append(logger).append(" - ");
            // the messages of libraries could contain anything, such as the name of the computer
            result.append(logger.startsWith(APPLICATION) ? message(event) : "(message of a library)");
            result.append('\n');
            append(result, event.getThrowableProxy(), "", MAX_CAUSES);
            return result.toString();
        }

        private static String message(ILoggingEvent event) {
            var arguments = event.getArgumentArray();
            if (arguments == null)
                return event.getMessage();
            var harmless = new Object[arguments.length];
            for (int i = 0; i < arguments.length; i++)
                harmless[i] = harmless(arguments[i]);
            return MessageFormatter.basicArrayFormat(event.getMessage(), harmless);
        }

        private static String harmless(Object value) {
            return switch (value) {
                case null -> "null";
                case Number number -> number.toString();
                case Boolean bool -> bool.toString();
                case Enum<?> constant -> constant.name();
                case Temporal time -> time.toString();
                case java.time.Duration duration -> duration.toString();
                case InetAddress address -> address.getHostAddress();
                case SocketAddress address -> withoutHostName(address);
                case PeerId id -> id.toString();
                case ProfileId id -> id.toString();
                case FullGuid id -> id.toString();
                case PhotoHash hash -> hash.toString();
                case Multiaddr address -> address.toString();
                case LoggedError error -> error.withoutMessage();
                case Collection<?> values -> values.stream().map(PrivateLayout::harmless).collect(Collectors.joining(", ", "[", "]"));
                default -> "(" + value.getClass().getSimpleName() + ")";
            };
        }

        private static String withoutHostName(SocketAddress address) {
            return address instanceof InetSocketAddress internet && internet.getAddress() != null
                    ? internet.getAddress().getHostAddress() + ":" + internet.getPort()
                    : "(" + address.getClass().getSimpleName() + ")";
        }

        private static void append(StringBuilder result, IThrowableProxy error, String prefix, int remaining) {
            if (error == null || remaining == 0)
                return;
            result.append(prefix).append(error.getClassName()).append('\n');
            var trace = error.getStackTraceElementProxyArray();
            for (int i = 0; i < trace.length - error.getCommonFrames(); i++)
                result.append("    ").append(trace[i].getSTEAsString()).append('\n');
            for (var suppressed : error.getSuppressed())
                append(result, suppressed, "  Suppressed: ", remaining - 1);
            append(result, error.getCause(), "Caused by: ", remaining - 1);
        }
    }
}
