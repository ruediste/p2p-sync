package com.github.ruediste.p2psync.device;

/**
 * How many units of the {@code device.db} have been converted to the format of the current
 * version of the application, see {@link Device#migrating}.
 */
public record MigrationProgress(int completed, int total) {
}
