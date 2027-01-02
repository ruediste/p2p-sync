package com.github.ruediste.p2psync.util;

/**
 * An error as parameter of a log message, if the stack trace would be too much. The message of an
 * exception often contains the path of a file, so it is omitted from the log file of the computer,
 * see {@link #withoutMessage()}.
 */
public record LoggedError(Throwable error) {
    private static final int MAX_CAUSES = 5;

    /** Including the message. */
    @Override
    public String toString() {
        return error.toString();
    }

    /** Only the types of the error and its causes, and where it was thrown. */
    public String withoutMessage() {
        var result = new StringBuilder(describe(error));
        var cause = error.getCause();
        for (int i = 0; cause != null && i < MAX_CAUSES; i++, cause = cause.getCause())
            result.append(", caused by ").append(describe(cause));
        return result.toString();
    }

    private static String describe(Throwable error) {
        var trace = error.getStackTrace();
        return error.getClass().getName() + (trace.length == 0 ? "" : " at " + trace[0]);
    }
}
